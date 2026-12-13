package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.LiveGenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AudioTranscriptionConfig
import com.google.firebase.ai.type.ContextWindowCompressionConfig
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.FunctionDeclaration
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.InlineData
import com.google.firebase.ai.type.LiveServerContent
import com.google.firebase.ai.type.LiveServerGoAway
import com.google.firebase.ai.type.LiveServerMessage
import com.google.firebase.ai.type.LiveServerSetupComplete
import com.google.firebase.ai.type.LiveServerToolCall
import com.google.firebase.ai.type.LiveServerToolCallCancellation
import com.google.firebase.ai.type.LiveSession
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.SlidingWindow
import com.google.firebase.ai.type.TextPart
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.liveGenerationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream

/**
 * Persistent Single-Connect Gemini Live Bidirectional WebSocket Engine (`LiveSession`).
 *
 * Implements [LiveAgentPipe] with full end-to-end autonomy:
 * - Connects ONCE per task to `gemini-3.1-flash-live-preview` (Free-Tier Live) via Firebase AI Logic + App Check (ZERO API key!).
 * - Supports `execute_actions`, `request_upfront_inputs`, `finish_task`, `pause_for_user`, `chat_reply`.
 * - Streams annotated Vision frames over the same open WebSocket via `sendVideoRealtime`.
 * - Auto-reconnects transparently on `LiveServerGoAway` or transient drops so tasks NEVER stop early.
 */
@OptIn(PublicPreviewAPI::class)
class GeminiLiveWebSocketEngine(
    preferredModel: String = ""
) : LiveAgentPipe {
    private val modelName: String = preferredModel.trim().ifBlank { PRIMARY_LIVE_MODEL }
    private var ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionMutex = Mutex()

    @Volatile
    var onLiveSearchStatus: ((String) -> Unit)? = null

    val connectedModel: String
        get() = activeConnectedModel

    @Volatile
    private var liveSession: LiveSession? = null

    @Volatile
    private var receiverJob: Job? = null

    @Volatile
    private var incomingChannel: Channel<LiveServerMessage>? = null

    @Volatile
    private var lastReceiveError: Throwable? = null

    @Volatile
    private var goAwayReceived: Boolean = false

    @Volatile
    private var setupCompleteReceived: Boolean = false

    @Volatile
    private var pendingToolCalls: List<FunctionCallPart> = emptyList()

    override val pipeLabel: String = "Gemini Live WS ⚡"

    @Volatile
    override var connectLatencyMs: Long = 0L
        private set

    @Volatile
    override var totalLiveTurns: Int = 0
        private set

    @Volatile
    override var isConnected: Boolean = false
        private set

    override val supportsLiveVideoStream: Boolean
        get() = isConnected &&
            liveSession?.let { !it.isClosed() } == true &&
            lastReceiveError == null &&
            !goAwayReceived

    override suspend fun pushLiveVideoFrame(jpegBytes: ByteArray) {
        if (jpegBytes.isEmpty()) return
        val session = liveSession ?: return
        if (!isConnected || session.isClosed() || goAwayReceived) return
        runCatching {
            session.sendVideoRealtime(InlineData(jpegBytes, "image/jpeg"))
        }
    }

    @Volatile
    private var activeConnectedModel: String = modelName

    @Volatile
    private var activeModality: ResponseModality = ResponseModality.TEXT

    @Volatile
    private var activeGoogleSearchEnabled: Boolean = true

    private fun buildLiveModel(
        targetModel: String,
        modality: ResponseModality
    ): LiveGenerativeModel {
        val config = liveGenerationConfig {
            responseModality = modality
            if (modality == ResponseModality.AUDIO) {
                outputAudioTranscription = AudioTranscriptionConfig()
            }
            contextWindowCompression = ContextWindowCompressionConfig(
                triggerTokens = 64_000,
                slidingWindow = SlidingWindow(targetTokens = 32_000)
            )
        }
        return Firebase.ai(backend = GenerativeBackend.googleAI()).liveModel(
            modelName = targetModel,
            generationConfig = config,
            tools = listOf(Tool.functionDeclarations(buildLiveAgentTools())),
            systemInstruction = content("system") {
                text(LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT)
            }
        )
    }

    override suspend fun connect(): Long = sessionMutex.withLock {
        val existing = liveSession
        if (existing != null && !existing.isClosed() && !goAwayReceived && lastReceiveError == null) {
            return@withLock connectLatencyMs
        }
        closeLocked()
        if (!ioScope.coroutineContext[Job]!!.isActive) {
            ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }

        if (!TapMindDirectAiFallback.isFirebaseReady()) {
            throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
        }
        val startMs = System.currentTimeMillis()
        val preferredFree = modelName.takeIf {
            GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) &&
                GeminiDirectKeyLiveEngine.isBidiOnlyModel(it)
        }
        val candidates = buildList {
            if (preferredFree != null) add(preferredFree)
            add(PRIMARY_LIVE_MODEL)
            add(FALLBACK_LIVE_MODEL)
            add(SECONDARY_FALLBACK_LIVE_MODEL)
            add(TERTIARY_FALLBACK_LIVE_MODEL)
        }.filter { GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }.distinct()
        val modalitiesToTry = listOf(ResponseModality.TEXT, ResponseModality.AUDIO)
        var lastError: Throwable? = null

        for (candidate in candidates) {
            for (modality in modalitiesToTry) {
                try {
                    val model = buildLiveModel(candidate, modality)
                    val session = withTimeout(CONNECT_TIMEOUT_MS) {
                        model.connect()
                    }
                    val channel = Channel<LiveServerMessage>(Channel.UNLIMITED)
                    liveSession = session
                    incomingChannel = channel
                    lastReceiveError = null
                    goAwayReceived = false
                    setupCompleteReceived = false
                    pendingToolCalls = emptyList()
                    isConnected = true
                    activeConnectedModel = candidate
                    activeModality = modality
                    activeGoogleSearchEnabled = true
                    connectLatencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

                    receiverJob = ioScope.launch {
                        try {
                            session.receive().collect { msg ->
                                if (msg is LiveServerSetupComplete) {
                                    setupCompleteReceived = true
                                }
                                if (msg is LiveServerGoAway) {
                                    goAwayReceived = true
                                }
                                channel.trySend(msg)
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            lastReceiveError = t
                            Log.w(TAG, "Live WebSocket receive stream ended: ${t.message}")
                        } finally {
                            isConnected = false
                            channel.close(lastReceiveError)
                        }
                    }

                    // Brief handshake verification so native-audio-only models immediately fall back cleanly
                    if (modality == ResponseModality.TEXT) {
                        val deadlineMs = System.currentTimeMillis() + 650L
                        while (System.currentTimeMillis() < deadlineMs &&
                            !setupCompleteReceived &&
                            isConnected &&
                            lastReceiveError == null &&
                            !session.isClosed()
                        ) {
                            kotlinx.coroutines.delay(50L)
                        }
                        if (!isConnected || lastReceiveError != null || session.isClosed()) {
                            val err = lastReceiveError ?: IllegalStateException("TEXT modality closed during setup")
                            Log.w(TAG, "Gemini Live '$candidate' rejected TEXT modality (${err.message}); falling back to AUDIO")
                            closeLocked()
                            lastError = err
                            continue
                        }
                    }

                    Log.i(TAG, "Gemini Live WebSocket CONNECTED ($candidate | modality=$modality | web_search_live tool active) in ${connectLatencyMs}ms")
                    return@withLock connectLatencyMs
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    closeLocked()
                    lastError = t
                    Log.w(TAG, "Failed to connect Gemini Live '$candidate' ($modality): ${t.message}")
                }
            }
        }
        throw IllegalStateException(
            "Gemini Live WebSocket connect failed: ${lastError?.message ?: "Check internet or App Check"}",
            lastError
        )
    }

    override suspend fun sendInitialGoalAndAwaitAction(
        goal: String,
        installedAppsSummary: String,
        currentPackage: String,
        screenUiCompact: String,
        savedFieldsSummary: String,
        liveOtpsAndNotifs: String,
        recentChatContext: String,
        isPlayStoreInstalled: Boolean,
        screenshotBitmap: Bitmap?
    ): LiveTurnDecision = sessionMutex.withLock {
        ensureLiveConnectedLocked(resumeSummary = null)
        val session = liveSession ?: throw IllegalStateException("Live WebSocket not connected")
        val channel = incomingChannel ?: throw IllegalStateException("Live channel missing")

        val t0 = System.currentTimeMillis()
        // If reusing the SAME persistent Live WebSocket across multiple tasks, cleanly close out any prior task's
        // pending tool call via FunctionResponse before sending the brand-new task goal!
        val stalePending = pendingToolCalls
        if (stalePending.isNotEmpty()) {
            val ackResponses = stalePending.map { call ->
                FunctionResponsePart(
                    name = call.name,
                    response = JsonObject(
                        mapOf(
                            "status" to JsonPrimitive("previous_task_closed"),
                            "note" to JsonPrimitive("Previous task ended. Ready for the new USER_COMMAND on the same persistent Live session.")
                        )
                    ),
                    id = call.id
                )
            }
            pendingToolCalls = emptyList()
            runCatching {
                withTimeout(SEND_TIMEOUT_MS) {
                    session.sendFunctionResponse(ackResponses)
                }
            }
        }
        // Drain any trailing leftover server frames from a prior task so this turn reads fresh messages only
        while (channel.tryReceive().isSuccess) { /* drain */ }

        pushOptionalVisionFrameLocked(session, screenshotBitmap)

        val initialTurnText = buildString {
            append("NEW_TASK_ON_PERSISTENT_LIVE_SESSION\n")
            append("USER_COMMAND: \"$goal\"\n")
            append("CURRENT_APP: $currentPackage | PLAY_STORE: $isPlayStoreInstalled\n")
            if (recentChatContext.isNotBlank()) append("RECENT_CHAT:\n$recentChatContext\n")
            if (savedFieldsSummary.isNotBlank()) append("SAVED_USER_FIELDS:\n$savedFieldsSummary\n")
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP:\n$liveOtpsAndNotifs\n")
            if (installedAppsSummary.isNotBlank()) append("INSTALLED_APPS:\n$installedAppsSummary\n")
            append("CURRENT_SCREEN_UI:\n$screenUiCompact\n")
            append("INSTRUCTION: First check if this task requires any document/photo/PDF or personal detail NOT already in USER_COMMAND or SAVED_USER_FIELDS/SAVED_DOCUMENTS_VAULT -> if genuinely needed, call `request_upfront_inputs` ONCE (use fieldType='DOCUMENT' for files/photos/PDFs, 'TEXT' for text). For normal tasks needing no documents, NEVER ask! If you need up-to-date web steps, URLs, or facts -> call `web_search_live(query)` FIRST! If ONLY casual chat -> `chat_reply`. Otherwise decide complete ordered `milestones` (2-12 steps) + exact `successCriteria` and call `execute_actions` for Step 1! For OTPs/verification codes, NEVER ask user — auto-read from NOTIFS_OTP or wait_and_watch/PEEK_NOTIFICATIONS!")
        }

        withTimeout(SEND_TIMEOUT_MS) {
            session.send(content("user") { text(initialTurnText) }, turnComplete = true)
        }
        return@withLock awaitToolDecisionFromChannelLocked(
            session = session,
            channel = channel,
            turnStartMs = t0,
            goal = goal,
            stepNumber = 1
        )
    }

    override suspend fun sendStepOutcomeAndAwaitNextAction(
        goal: String,
        stepNumber: Int,
        lastActionOutcome: String,
        lastStepSucceeded: Boolean,
        currentPackage: String,
        screenUiCompact: String,
        checklistProgress: String,
        failedElementsBlacklist: Set<String>,
        loopWarning: String,
        liveOtpsAndNotifs: String,
        installedAppsSummaryIfNeeded: String,
        screenshotBitmap: Bitmap?
    ): LiveTurnDecision = sessionMutex.withLock {
        val hadPendingBeforeReconnect = pendingToolCalls.isNotEmpty()
        val reconnected = ensureLiveConnectedLocked(
            resumeSummary = buildString {
                append("RESUMED_LIVE_SESSION | ORIGINAL_USER_GOAL: \"$goal\" | STEP #$stepNumber\n")
                if (checklistProgress.isNotBlank()) append("CHECKLIST:\n$checklistProgress\n")
                append("LAST_OUTCOME(ok=$lastStepSucceeded): $lastActionOutcome")
            }
        )
        val session = liveSession ?: throw IllegalStateException("Live WebSocket not connected")
        val channel = incomingChannel ?: throw IllegalStateException("Live channel missing")

        val t0 = System.currentTimeMillis()
        pushOptionalVisionFrameLocked(session, screenshotBitmap)

        val compactStepUpdate = buildString {
            append("ORIGINAL_USER_GOAL: \"$goal\"\n")
            append("STEP #$stepNumber | APP: $currentPackage | MECH_OK: $lastStepSucceeded\n")
            append("GROUND_TRUTH_DIFF: $lastActionOutcome\n")
            if (checklistProgress.isNotBlank()) append("LIVE_PLAN_CHECKLIST:\n$checklistProgress\n")
            if (loopWarning.isNotBlank()) append("STUCK_ALERT: $loopWarning\n")
            if (failedElementsBlacklist.isNotEmpty()) {
                append("AVOID_FAILED: ${failedElementsBlacklist.toList().takeLast(6).joinToString(", ")}\n")
            }
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP: $liveOtpsAndNotifs\n")
            if (installedAppsSummaryIfNeeded.isNotBlank()) append("APPS:\n$installedAppsSummaryIfNeeded\n")
            append("LIVE_SCREEN_UI:\n$screenUiCompact\n")
            append("VERIFY FIRST: Check GROUND_TRUTH_DIFF + LIVE_SCREEN_UI. Set lastStepVerified & verificationNote. Only mark completedMilestoneIndex if visibly done on screen. Freely addMilestones or removeMilestoneIndices if plan needs adjustment. Only call finish_task with exact visible verificationEvidence.")
        }

        val pending = pendingToolCalls
        if (!reconnected && hadPendingBeforeReconnect && pending.isNotEmpty()) {
            val responses = pending.mapIndexed { idx, call ->
                val payload = if (idx == 0) {
                    JsonObject(
                        mapOf(
                            "status" to JsonPrimitive(if (lastStepSucceeded) "ok" else "failed"),
                            "step" to JsonPrimitive(stepNumber),
                            "currentPackage" to JsonPrimitive(currentPackage),
                            "observation" to JsonPrimitive(compactStepUpdate)
                        )
                    )
                } else {
                    JsonObject(mapOf("status" to JsonPrimitive("acknowledged")))
                }
                FunctionResponsePart(
                    name = call.name,
                    response = payload,
                    id = call.id
                )
            }
            pendingToolCalls = emptyList()
            withTimeout(SEND_TIMEOUT_MS) {
                session.sendFunctionResponse(responses)
            }
        } else {
            pendingToolCalls = emptyList()
            val fullPrompt = if (reconnected) {
                "GOAL: \"$goal\"\n$compactStepUpdate\nContinue autonomously RIGHT NOW by calling `execute_actions` or `finish_task`."
            } else {
                compactStepUpdate
            }
            withTimeout(SEND_TIMEOUT_MS) {
                session.send(content("user") { text(fullPrompt) }, turnComplete = true)
            }
        }

        return@withLock awaitToolDecisionFromChannelLocked(
            session = session,
            channel = channel,
            turnStartMs = t0,
            goal = goal,
            stepNumber = stepNumber
        )
    }

    private suspend fun ensureLiveConnectedLocked(resumeSummary: String?): Boolean {
        val current = liveSession
        if (current != null && !current.isClosed() && !goAwayReceived && lastReceiveError == null) {
            return false
        }
        Log.i(TAG, "Auto-reconnecting Gemini Live WebSocket (closed=${current?.isClosed()}, goAway=$goAwayReceived)")
        closeLocked()
        val startMs = System.currentTimeMillis()
        val model = buildLiveModel(activeConnectedModel, activeModality)
        val session = withTimeout(CONNECT_TIMEOUT_MS) { model.connect() }
        val channel = Channel<LiveServerMessage>(Channel.UNLIMITED)
        liveSession = session
        incomingChannel = channel
        lastReceiveError = null
        goAwayReceived = false
        setupCompleteReceived = false
        pendingToolCalls = emptyList()
        isConnected = true
        connectLatencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

        receiverJob = ioScope.launch {
            try {
                session.receive().collect { msg ->
                    if (msg is LiveServerSetupComplete) {
                        setupCompleteReceived = true
                    }
                    if (msg is LiveServerGoAway) {
                        goAwayReceived = true
                    }
                    channel.trySend(msg)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastReceiveError = t
            } finally {
                isConnected = false
                channel.close(lastReceiveError)
            }
        }
        if (!resumeSummary.isNullOrBlank()) {
            session.send(content("user") { text(resumeSummary) }, turnComplete = false)
        }
        return true
    }

    private suspend fun pushOptionalVisionFrameLocked(session: LiveSession, bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        val jpegBytes = withContext(Dispatchers.Default) {
            runCatching {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
                    out.toByteArray()
                }
            }.getOrNull()
        } ?: return
        if (jpegBytes.isNotEmpty()) {
            runCatching {
                session.sendVideoRealtime(InlineData(jpegBytes, "image/jpeg"))
            }.onFailure { err ->
                Log.w(TAG, "sendVideoRealtime failed (continuing text-only): ${err.message}")
            }
        }
    }

    private suspend fun awaitToolDecisionFromChannelLocked(
        session: LiveSession,
        channel: Channel<LiveServerMessage>,
        turnStartMs: Long,
        goal: String,
        stepNumber: Int
    ): LiveTurnDecision {
        var nudgedForTool = false
        val transcriptBuffer = StringBuilder()

        return withTimeout(TURN_TIMEOUT_MS) {
            while (true) {
                val receiveResult = channel.receiveCatching()
                if (receiveResult.isClosed) {
                    val cause = receiveResult.exceptionOrNull() ?: lastReceiveError
                    throw IllegalStateException(
                        "Gemini Live WebSocket closed: ${cause?.message ?: "connection closed"}",
                        cause
                    )
                }
                val msg = receiveResult.getOrNull() ?: continue

                when (msg) {
                    is LiveServerSetupComplete -> {
                        // Handshake ack
                    }
                    is LiveServerToolCall -> {
                        val calls = msg.functionCalls
                        if (calls.isNotEmpty()) {
                            val hasWebSearch = calls.any {
                                it.name == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                    it.name == "google_search"
                            }
                            if (hasWebSearch) {
                                // Fulfill real-time Live Google/Web Search right inside the open WebSocket and continue awaiting the task action!
                                val searchResponses = mutableListOf<FunctionResponsePart>()
                                for (c in calls) {
                                    if (c.name == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                        c.name == "google_search"
                                    ) {
                                        val query = c.args["query"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                                        val displayQuery = query.ifBlank { goal }
                                        Log.i(TAG, "Task Live WS invoked ${c.name}('$displayQuery')")
                                        onLiveSearchStatus?.invoke("🌐 Task Live Search: $displayQuery...")
                                        val searchRes = TapMindLiveGoogleSearchEngine.searchLiveGoogle(displayQuery)
                                        onLiveSearchStatus?.invoke("")
                                        searchResponses.add(
                                            FunctionResponsePart(
                                                name = c.name,
                                                response = JsonObject(
                                                    mapOf(
                                                        "status" to JsonPrimitive(if (searchRes.succeeded) "ok" else "error"),
                                                        "query" to JsonPrimitive(displayQuery),
                                                        "results" to JsonPrimitive(searchRes.toToolPayloadText())
                                                    )
                                                ),
                                                id = c.id
                                            )
                                        )
                                    } else {
                                        searchResponses.add(
                                            FunctionResponsePart(
                                                name = c.name,
                                                response = JsonObject(mapOf("status" to JsonPrimitive("deferred_after_search"))),
                                                id = c.id
                                            )
                                        )
                                    }
                                }
                                withTimeout(SEND_TIMEOUT_MS) {
                                    session.sendFunctionResponse(searchResponses)
                                }
                                continue
                            }

                            pendingToolCalls = calls
                            totalLiveTurns++
                            val rtt = (System.currentTimeMillis() - turnStartMs).coerceAtLeast(1L)
                            val call = calls.first()
                            return@withTimeout LivePipeProtocol.parseToolCallToLiveTurn(
                                toolName = call.name,
                                args = call.args,
                                roundTripMs = rtt,
                                stepNumber = stepNumber,
                                modelTag = "$activeConnectedModel (Live WS • ${rtt}ms)",
                                batchPrefix = "LiveWS"
                            )
                        }
                    }
                    is LiveServerToolCallCancellation -> {
                        pendingToolCalls = emptyList()
                    }
                    is LiveServerContent -> {
                        msg.outputTranscription?.text?.let { t ->
                            if (t.isNotBlank()) transcriptBuffer.append(t)
                        }
                        msg.content?.parts?.forEach { part ->
                            if (part is TextPart && part.text.isNotBlank()) {
                                transcriptBuffer.append(part.text)
                            }
                        }
                        if (msg.turnComplete) {
                            val spokenText = transcriptBuffer.toString().trim()
                            if (stepNumber == 1 &&
                                spokenText.isNotBlank() &&
                                nudgedForTool &&
                                LivePipeProtocol.isLikelyPureConversationalGoal(goal)
                            ) {
                                totalLiveTurns++
                                val rtt = (System.currentTimeMillis() - turnStartMs).coerceAtLeast(1L)
                                return@withTimeout LiveTurnDecision(
                                    decision = AgentActionDecision(
                                        thought = "Live chat response",
                                        action = AgentActionType.DONE,
                                        isGoalComplete = true,
                                        spokenHindi = spokenText,
                                        modelUsed = "$activeConnectedModel (Live WS • ${rtt}ms)"
                                    ),
                                    roundTripMs = rtt,
                                    isConversationalChatOnly = true,
                                    chatReplyHindi = spokenText,
                                    modelUsed = "$activeConnectedModel (Live WS • ${rtt}ms)"
                                )
                            }
                            if (!nudgedForTool) {
                                nudgedForTool = true
                                transcriptBuffer.clear()
                                session.send(
                                    content("user") {
                                        text("Do NOT just speak! IMMEDIATELY call `execute_actions`, `wait_and_watch`, `request_upfront_inputs`, `finish_task`, or `chat_reply` NOW.")
                                    },
                                    turnComplete = true
                                )
                            } else {
                                totalLiveTurns++
                                val rtt = (System.currentTimeMillis() - turnStartMs).coerceAtLeast(1L)
                                return@withTimeout LiveTurnDecision(
                                    decision = AgentActionDecision(
                                        thought = "Re-observing live screen",
                                        action = AgentActionType.WAIT,
                                        spokenHindi = spokenText,
                                        modelUsed = "$activeConnectedModel (Live WS • ${rtt}ms)"
                                    ),
                                    roundTripMs = rtt,
                                    modelUsed = "$activeConnectedModel (Live WS • ${rtt}ms)"
                                )
                            }
                        }
                    }
                    is LiveServerGoAway -> {
                        goAwayReceived = true
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }
    }

    /**
     * Explicitly disconnects the Live WebSocket when requested by the user while keeping this engine reusable
     * for future reconnects.
     */
    suspend fun disconnect() {
        sessionMutex.withLock {
            closeLocked()
        }
    }

    override suspend fun close() {
        sessionMutex.withLock {
            closeLocked()
        }
        ioScope.cancel()
    }

    private suspend fun closeLocked() {
        isConnected = false
        setupCompleteReceived = false
        pendingToolCalls = emptyList()
        onLiveSearchStatus?.invoke("")
        runCatching { receiverJob?.cancel() }
        receiverJob = null
        runCatching { incomingChannel?.close() }
        incomingChannel = null
        val s = liveSession
        liveSession = null
        if (s != null) {
            runCatching { s.stopReceiving() }
            runCatching { s.close() }
        }
    }

    companion object {
        private const val TAG = "GeminiLiveWS"
        const val PRIMARY_LIVE_MODEL = "gemini-4-live"
        const val FALLBACK_LIVE_MODEL = "gemini-3.1-flash-live-preview"
        const val SECONDARY_FALLBACK_LIVE_MODEL = "gemini-2.5-flash-native-audio-preview-12-2025"
        const val TERTIARY_FALLBACK_LIVE_MODEL = "gemini-live-2.5-flash-preview"
        private const val CONNECT_TIMEOUT_MS = 18_000L
        private const val SEND_TIMEOUT_MS = 12_000L
        private const val TURN_TIMEOUT_MS = 45_000L

        internal fun buildLiveAgentTools(): List<FunctionDeclaration> {
            val singleActionSchema = Schema.obj(
                properties = mapOf(
                    "action" to Schema.enumeration(
                        values = listOf(
                            "CLICK",
                            "LONG_CLICK",
                            "TYPE",
                            "SCROLL",
                            "TAP_XY",
                            "OPEN_APP",
                            "OPEN_URL",
                            "OPEN_ACTIVITY",
                            "PEEK_NOTIFICATIONS",
                            "BACK",
                            "HOME",
                            "WAIT"
                        ),
                        description = "Exact Android action type"
                    ),
                    "elementId" to Schema.integer(description = "Exact integer #ID from LIVE_SCREEN_UI for CLICK, LONG_CLICK, or TYPE"),
                    "text" to Schema.string(description = "Text to type for TYPE action"),
                    "pressEnter" to Schema.boolean(description = "Set true to submit/search immediately after TYPE"),
                    "direction" to Schema.enumeration(values = listOf("DOWN", "UP", "LEFT", "RIGHT"), description = "Scroll direction"),
                    "scrollSteps" to Schema.integer(description = "Number of scroll swipes (1-5) chosen freely by AI"),
                    "x" to Schema.integer(description = "Normalized X coordinate (0-1000) for TAP_XY on unlabeled/canvas elements"),
                    "y" to Schema.integer(description = "Normalized Y coordinate (0-1000) for TAP_XY on unlabeled/canvas elements"),
                    "waitSeconds" to Schema.integer(description = "Wait duration in seconds (1-600) for WAIT action"),
                    "waitUntilText" to Schema.string(description = "Optional comma-separated text to watch for early wake during WAIT"),
                    "appNameOrPackage" to Schema.string(description = "Exact app name or package from INSTALLED_APPS"),
                    "url" to Schema.string(description = "Full https:// URL for OPEN_URL"),
                    "targetLabel" to Schema.string(description = "Exact visible label text of target button/field for zero-wrong-touch verification"),
                    "targetViewIdName" to Schema.string(description = "Android resource view ID name if shown in LIVE_SCREEN_UI"),
                    "activityName" to Schema.string(description = "Full Android activity class name for OPEN_ACTIVITY")
                ),
                optionalProperties = listOf(
                    "elementId",
                    "text",
                    "pressEnter",
                    "direction",
                    "scrollSteps",
                    "x",
                    "y",
                    "waitSeconds",
                    "waitUntilText",
                    "appNameOrPackage",
                    "url",
                    "targetLabel",
                    "targetViewIdName",
                    "activityName"
                )
            )

            val executeActionsTool = FunctionDeclaration(
                name = "execute_actions",
                description = "Execute 1 to 8 sequential Android UI actions immediately over the live pipe. On Turn 1 MUST include complete `milestones` (2-12 steps) + `successCriteria`. On Step 2+ MUST verify previous step (`lastStepVerified`, `verificationNote`) before taking the next step. Can dynamically add (`addMilestones`) or remove (`removeMilestoneIndices`) steps mid-task.",
                parameters = mapOf(
                    "thought" to Schema.string(description = "Clear goal-aligned reasoning for this step"),
                    "lastStepVerified" to Schema.boolean(description = "Step 2+: true ONLY if previous action visibly achieved its expected result on LIVE_SCREEN_UI; false if it failed/missed/opened wrong screen"),
                    "verificationNote" to Schema.string(description = "Concise check of what actually happened on screen after the previous step AND confirmation this next step strictly serves ORIGINAL_USER_GOAL"),
                    "spokenHindi" to Schema.string(description = "Natural friendly Devanagari Hindi status update with no artificial word limit"),
                    "actions" to Schema.array(
                        items = singleActionSchema,
                        description = "Ordered list of 1 to 8 actions to run back-to-back."
                    ),
                    "milestones" to Schema.array(
                        items = Schema.string(),
                        description = "REQUIRED on Turn 1: Ordered end-to-end step breakdown (2-12 concrete phases from start to verified completion)"
                    ),
                    "addMilestones" to Schema.array(
                        items = Schema.string(),
                        description = "Optional mid-task steps to ADD/INSERT right after current step when unexpected dialogs/flows appear"
                    ),
                    "removeMilestoneIndices" to Schema.array(
                        items = Schema.integer(),
                        description = "Optional 0-based indices of planned milestones to REMOVE if no longer necessary"
                    ),
                    "planChangeReason" to Schema.string(
                        description = "Brief reason when adding, removing, or replacing milestones"
                    ),
                    "updatedMilestones" to Schema.array(
                        items = Schema.string(),
                        description = "Optional replacement list for remaining uncompleted milestones if the remaining route changed"
                    ),
                    "successCriteria" to Schema.string(
                        description = "REQUIRED on Turn 1: Exact visible proof on screen required before calling finish_task"
                    ),
                    "completedMilestoneIndex" to Schema.integer(
                        description = "0-based index of a milestone that is ALREADY VISIBLY VERIFIED DONE on the current live screen (never mark future steps)"
                    )
                ),
                optionalParameters = listOf(
                    "lastStepVerified",
                    "verificationNote",
                    "spokenHindi",
                    "milestones",
                    "addMilestones",
                    "removeMilestoneIndices",
                    "planChangeReason",
                    "updatedMilestones",
                    "successCriteria",
                    "completedMilestoneIndex"
                )
            )

            val waitAndWatchTool = FunctionDeclaration(
                name = "wait_and_watch",
                description = "Smart dynamic wait (1 to 600 seconds / up to 10 min) while downloading, installing, rendering, or loading. Makes ZERO extra AI calls, keeps this Live WebSocket & full memory 100% alive, watches screen locally, and auto-wakes early when waitUntilText appears!",
                parameters = mapOf(
                    "waitSeconds" to Schema.integer(description = "Expected seconds to wait (1 to 600) chosen freely by AI"),
                    "waitUntilText" to Schema.string(description = "Optional comma-separated text words (e.g. 'Open,Installed,Done') that trigger immediate early wake"),
                    "reasonHindi" to Schema.string(description = "Friendly Devanagari Hindi message explaining what we are waiting for"),
                    "thought" to Schema.string(description = "Brief reason for waiting"),
                    "completedMilestoneIndex" to Schema.integer(description = "Optional 0-based index of already verified milestone"),
                    "addMilestones" to Schema.array(items = Schema.string(), description = "Optional steps to add mid-task"),
                    "removeMilestoneIndices" to Schema.array(items = Schema.integer(), description = "Optional 0-based milestone indices to remove"),
                    "planChangeReason" to Schema.string(description = "Brief reason for plan edit")
                ),
                optionalParameters = listOf(
                    "waitUntilText",
                    "thought",
                    "completedMilestoneIndex",
                    "addMilestones",
                    "removeMilestoneIndices",
                    "planChangeReason"
                )
            )

            val upfrontFieldSchema = Schema.obj(
                properties = mapOf(
                    "key" to Schema.string(description = "Short snake_case key e.g. aadhaar_pdf, passport_photo, resume_pdf, phone_number"),
                    "labelHindi" to Schema.string(description = "Clear Devanagari Hindi label asking for this document or value"),
                    "placeholder" to Schema.string(description = "Short example placeholder"),
                    "fieldType" to Schema.string(description = "'DOCUMENT' if user must attach a file/photo/PDF/ID/resume, or 'TEXT' for typed text info")
                ),
                optionalProperties = listOf("placeholder", "fieldType")
            )

            val requestUpfrontInputsTool = FunctionDeclaration(
                name = "request_upfront_inputs",
                description = "Turn 1 ONLY: ask user ONCE before starting for any required document/photo/PDF (fieldType='DOCUMENT') or personal detail (fieldType='TEXT') NOT already in command or SAVED_USER_FIELDS/SAVED_DOCUMENTS_VAULT. Saved permanently so never asked twice! NEVER use for OTPs, permissions, or normal tasks needing no documents.",
                parameters = mapOf(
                    "reasonHindi" to Schema.string(description = "Friendly Devanagari Hindi explanation of why this document or info is needed before starting"),
                    "fields" to Schema.array(
                        items = upfrontFieldSchema,
                        description = "List of missing required documents or user fields"
                    )
                ),
                optionalParameters = emptyList()
            )

            val finishTaskTool = FunctionDeclaration(
                name = "finish_task",
                description = "Call ONLY when LIVE_SCREEN_UI visibly proves your successCriteria and ALL milestones are 100% finished with zero missing parts.",
                parameters = mapOf(
                    "thought" to Schema.string(description = "Final verification summary"),
                    "verificationEvidence" to Schema.string(description = "REQUIRED: Quote exact visible text/UI labels from LIVE_SCREEN_UI proving the exact ORIGINAL_USER_GOAL succeeded"),
                    "completedGoalCheck" to Schema.string(description = "Confirm how every requirement of ORIGINAL_USER_GOAL matches what is visibly on screen now"),
                    "completedMilestoneIndex" to Schema.integer(description = "Optional 0-based index of the final verified milestone"),
                    "summaryHindi" to Schema.string(description = "Friendly Devanagari Hindi completion summary")
                ),
                optionalParameters = listOf("completedGoalCheck", "completedMilestoneIndex")
            )

            val pauseForUserTool = FunctionDeclaration(
                name = "pause_for_user",
                description = "ONLY for biometric lock, visual CAPTCHA, or final UPI PIN payment. NEVER for permissions, popups, or form typing.",
                parameters = mapOf(
                    "thought" to Schema.string(description = "Reason automation must pause"),
                    "pauseReasonHindi" to Schema.string(description = "Clear Devanagari Hindi instruction for the user")
                ),
                optionalParameters = emptyList()
            )

            val chatReplyTool = FunctionDeclaration(
                name = "chat_reply",
                description = "Turn 1 ONLY: friendly Devanagari Hindi reply when NO phone automation is requested.",
                parameters = mapOf(
                    "replyHindi" to Schema.string(description = "Friendly Devanagari Hindi conversational reply")
                ),
                optionalParameters = emptyList()
            )

            return listOf(
                TapMindLiveGoogleSearchEngine.buildWebSearchToolDeclaration(),
                executeActionsTool,
                waitAndWatchTool,
                requestUpfrontInputsTool,
                finishTaskTool,
                pauseForUserTool,
                chatReplyTool
            )
        }

        internal fun parseLiveActionsJsonArray(actionsArray: JsonArray?): List<ChainedSubAction> =
            LivePipeProtocol.parseLiveActionsJsonArray(actionsArray, prefix = "LiveWS")
    }
}
