package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Dedicated Persistent **Gemini 4 Live** WebSocket Engine (`BidiGenerateContent`) for **Task Mode ONLY**.
 *
 * Key Guarantees:
 * - Hardcoded strictly to `models/gemini-4-live` over persistent WebSocket ONLY in Task Mode.
 * - Uses ONLY the separate Gemini API Key Vault (`AiProviderConfig.geminiTaskProfile`) with multi-key failover.
 * - **STRICT SILENT TOOL-ONLY MODE**:
 *   * Instructs Gemini 4 Live to emit ZERO spoken audio and ZERO typed chat replies — screen task tools ONLY.
 *   * Returns the exact millisecond `toolCall` arrives (never waits for audio frames or `turnComplete`).
 *   * Ignores/drops any incoming audio `inlineData` bytes with zero decoding or playback.
 *   * Strips `spokenHindi` / `summaryHindi` so Task Mode never speaks or narrates steps/completion.
 * - **Parallel Mid-Turn Skill Execution**:
 *   * Supports parallel tool calls (`check_installed_apps`, `inspect_screen_vision`, `inspect_app`, `web_search_live`)
 *     executed concurrently and returned together in one `toolResponse`.
 * - **Protocol-Safe Persistent Session**:
 *   * Tracks pending `toolCall` IDs and delivers step outcomes via native `toolResponse` so the single WebSocket
 *     stays open across all steps and across consecutive tasks without `1007/1008` protocol resets.
 */
class GeminiTaskLiveWebSocketEngine(
    apiKeys: List<String>,
    selectedKeyIndex: Int = 0,
    private val onActiveKeyRotated: (Int) -> Unit = {}
) : LiveAgentPipe {

    private val cleanKeys: List<String> = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
    private val mutex = Mutex()
    private val deadKeyIndices = mutableSetOf<Int>()

    @Volatile
    private var activeKeyIndex: Int = if (cleanKeys.isEmpty()) 0 else selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var setupDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var activeTurnDeferred: CompletableDeferred<TurnSignal>? = null

    @Volatile
    private var lastNonToolActivityAtMs: Long = 0L

    @Volatile
    private var receivedNonToolAudioOrTextThisTurn: Boolean = false

    @Volatile
    private var pendingActionFunctionCalls: List<Pair<String, String>> = emptyList()

    @Volatile
    var onLiveSearchStatus: ((String) -> Unit)? = null

    @Volatile
    var onSkillStatus: ((skillBadge: String, statusDetail: String) -> Unit)? = null

    @Volatile
    var onCheckInstalledApps: (suspend (query: String) -> String)? = null

    @Volatile
    var onInspectScreenVision: (suspend (reason: String) -> Pair<Bitmap?, String>)? = null

    @Volatile
    var onInspectAppDeepXRay: (suspend (appNameOrPackage: String) -> String)? = null

    val connectedModel: String = AiProviderConfig.GEMINI_TASK_LIVE_MODEL

    override val pipeLabel: String
        get() = "Gemini 4 Live ⚡ (WS)"

    @Volatile
    override var connectLatencyMs: Long = 0L
        private set

    @Volatile
    override var totalLiveTurns: Int = 0
        private set

    @Volatile
    override var isConnected: Boolean = false
        private set

    @Volatile
    private var latestResumableHandle: String? = null

    @Volatile
    private var serverGoAwayRequested: Boolean = false

    @Volatile
    private var socketOpenedAtMs: Long = 0L

    @Volatile
    private var currentSocketTurns: Int = 0

    @Volatile
    private var useExtendedLiveSetup: Boolean = true

    @Volatile
    private var lastConnectUsedResumptionHandle: Boolean = false

    @Volatile
    private var _needsContextRehydrate: Boolean = false

    override val needsContextRehydrate: Boolean
        get() = _needsContextRehydrate

    override fun markContextRehydrated() {
        _needsContextRehydrate = false
    }

    // In Demo Max Vision Streaming mode, continuous annotated JPEG frames stream over WebSocket;
    // otherwise vision stays strictly ON-DEMAND via `inspect_screen_vision`.
    override val supportsLiveVideoStream: Boolean
        get() = com.example.agent.AgentRuntimeState.state.value.isDemoMaxStreamingEnabled

    override suspend fun pushLiveVideoFrame(jpegBytes: ByteArray) {
        if (!supportsLiveVideoStream || !isConnected || jpegBytes.isEmpty()) return
        val ws = webSocket ?: return
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        )
        runCatching { ws.send(payload.toString()) }
    }

    private data class IncomingFunctionCall(
        val id: String,
        val name: String,
        val args: JsonObject
    )

    private sealed class TurnSignal {
        data class ToolCalls(val calls: List<IncomingFunctionCall>) : TurnSignal()
        data class TurnEndedWithoutTool(val transcript: String) : TurnSignal()
        data class SocketError(val message: String) : TurnSignal()
    }

    override suspend fun connect(): Long = mutex.withLock {
        if (isConnected && webSocket != null) {
            return@withLock connectLatencyMs.coerceAtLeast(1L)
        }
        return@withLock connectLocked()
    }

    private suspend fun connectLocked(): Long {
        if (cleanKeys.isEmpty()) {
            throw IllegalStateException(missingGeminiTaskKeyGuidanceHindi())
        }
        closeSocketOnlyLocked()

        val orderedKeyIndices = buildOrderedKeyIndices()
        val candidateKeys = orderedKeyIndices
            .filterNot { deadKeyIndices.contains(it) }
            .ifEmpty { orderedKeyIndices }

        var lastError: Throwable? = null
        val endpoints = listOf(
            AiProviderConfig.GEMINI_LIVE_WS_V1BETA,
            AiProviderConfig.GEMINI_LIVE_WS_V1ALPHA
        )

        for (keyIdx in candidateKeys) {
            val apiKey = cleanKeys[keyIdx]
            for (wsBase in endpoints) {
                val t0 = System.currentTimeMillis()
                try {
                    val attemptedResumeHandle = !latestResumableHandle.isNullOrBlank() && useExtendedLiveSetup
                    openAndSetupSingleSocketLocked(wsBase = wsBase, apiKey = apiKey)
                    val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    connectLatencyMs = latency
                    socketOpenedAtMs = System.currentTimeMillis()
                    currentSocketTurns = 0
                    serverGoAwayRequested = false
                    lastConnectUsedResumptionHandle = attemptedResumeHandle
                    _needsContextRehydrate = !attemptedResumeHandle && totalLiveTurns > 0
                    isConnected = true
                    if (keyIdx != activeKeyIndex) {
                        activeKeyIndex = keyIdx
                        onActiveKeyRotated(keyIdx)
                    }
                    Log.i(TAG, "Connected $connectedModel WebSocket via Key#${keyIdx + 1} in ${latency}ms (resumed=$attemptedResumeHandle)")
                    return latency
                } catch (ce: CancellationException) {
                    closeSocketOnlyLocked()
                    throw ce
                } catch (err: Throwable) {
                    lastError = err
                    closeSocketOnlyLocked()
                    val msg = err.message.orEmpty()
                    Log.w(TAG, "Gemini 4 Live connect failed (Key#${keyIdx + 1}, ${wsBase.substringAfterLast('/')}): $msg")
                    // If server rejected stale resumption handle or extended setup fields, retry cleanly once on plain setup
                    if (!latestResumableHandle.isNullOrBlank() &&
                        (msg.contains("handle", ignoreCase = true) ||
                            msg.contains("resump", ignoreCase = true) ||
                            msg.contains("1007") ||
                            msg.contains("not found", ignoreCase = true))
                    ) {
                        latestResumableHandle = null
                        runCatching {
                            openAndSetupSingleSocketLocked(wsBase = wsBase, apiKey = apiKey)
                            val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            connectLatencyMs = latency
                            socketOpenedAtMs = System.currentTimeMillis()
                            currentSocketTurns = 0
                            serverGoAwayRequested = false
                            lastConnectUsedResumptionHandle = false
                            _needsContextRehydrate = totalLiveTurns > 0
                            isConnected = true
                            if (keyIdx != activeKeyIndex) {
                                activeKeyIndex = keyIdx
                                onActiveKeyRotated(keyIdx)
                            }
                            return latency
                        }.onFailure { retryErr ->
                            lastError = retryErr
                            closeSocketOnlyLocked()
                        }
                    }
                    if (useExtendedLiveSetup &&
                        (msg.contains("contextWindowCompression", ignoreCase = true) ||
                            msg.contains("sessionResumption", ignoreCase = true) ||
                            msg.contains("Unknown name", ignoreCase = true) ||
                            msg.contains("1007"))
                    ) {
                        useExtendedLiveSetup = false
                        latestResumableHandle = null
                        runCatching {
                            openAndSetupSingleSocketLocked(wsBase = wsBase, apiKey = apiKey)
                            val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            connectLatencyMs = latency
                            socketOpenedAtMs = System.currentTimeMillis()
                            currentSocketTurns = 0
                            serverGoAwayRequested = false
                            lastConnectUsedResumptionHandle = false
                            _needsContextRehydrate = totalLiveTurns > 0
                            isConnected = true
                            if (keyIdx != activeKeyIndex) {
                                activeKeyIndex = keyIdx
                                onActiveKeyRotated(keyIdx)
                            }
                            return latency
                        }.onFailure { fallbackErr ->
                            lastError = fallbackErr
                            closeSocketOnlyLocked()
                        }
                    }
                    if (msg.contains("401") || msg.contains("403") || msg.contains("API_KEY_INVALID", ignoreCase = true)) {
                        deadKeyIndices.add(keyIdx)
                        break // No point trying v1alpha with an invalid key
                    }
                }
            }
            delay(150L)
        }

        isConnected = false
        throw IllegalStateException(
            "Gemini 4 Live WebSocket failed across ${cleanKeys.size} Gemini key(s): ${lastError?.message ?: "Connection failed"}",
            lastError
        )
    }

    private suspend fun openAndSetupSingleSocketLocked(wsBase: String, apiKey: String) {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val fullUrl = "$wsBase?key=$encodedKey"
        val readyDeferred = CompletableDeferred<Unit>()
        setupDeferred = readyDeferred
        pendingActionFunctionCalls = emptyList()

        val request = Request.Builder()
            .url(fullUrl)
            .build()

        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val setupPayload = buildSetupPayloadJson()
                val sent = ws.send(setupPayload)
                if (!sent && !readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException("Failed to send Gemini Live setup frame"))
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleIncomingServerFrame(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleIncomingServerFrame(bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                val msg = "WebSocket closing ($code): $reason"
                isConnected = false
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException(msg))
                }
                activeTurnDeferred?.complete(TurnSignal.SocketError(msg))
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                val msg = "WebSocket closed ($code): $reason"
                isConnected = false
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException(msg))
                }
                activeTurnDeferred?.complete(TurnSignal.SocketError(msg))
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code
                val msg = buildString {
                    if (httpCode != null) append("HTTP $httpCode: ")
                    append(t.message ?: t.javaClass.simpleName)
                }
                isConnected = false
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException(msg, t))
                }
                activeTurnDeferred?.complete(TurnSignal.SocketError(msg))
            }
        }

        val ws = wsHttpClient.newWebSocket(request, listener)
        webSocket = ws

        val completed = withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            readyDeferred.await()
            true
        }
        if (completed != true) {
            closeSocketOnlyLocked()
            throw IllegalStateException("Gemini 4 Live setup timed out after ${SETUP_TIMEOUT_MS}ms")
        }
    }

    private fun handleIncomingServerFrame(rawFrame: String) {
        if (rawFrame.isBlank()) return
        val root = runCatching { jsonParser.parseToJsonElement(rawFrame).jsonObject }.getOrNull() ?: return

        // 1. Setup acknowledgement
        if (root["setupComplete"] != null) {
            setupDeferred?.complete(Unit)
            return
        }

        // 1b. Session Resumption token update (allows seamless multi-hour WebSocket handoff)
        val resumptionUpdate = root["sessionResumptionUpdate"] as? JsonObject
        if (resumptionUpdate != null) {
            val isResumable = (resumptionUpdate["resumable"] as? JsonPrimitive)?.contentOrNull
                ?.equals("true", ignoreCase = true) == true
            val newHandle = (resumptionUpdate["newHandle"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (isResumable && newHandle.isNotBlank()) {
                latestResumableHandle = newHandle
            }
        }

        // 1c. Server GoAway warning (server will close this socket soon — trigger clean rotation before next turn)
        val goAwayObj = root["goAway"] as? JsonObject
        if (goAwayObj != null) {
            val timeLeft = (goAwayObj["timeLeft"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            serverGoAwayRequested = true
            Log.i(TAG, "Gemini 4 Live server goAway received (timeLeft=$timeLeft); will rotate cleanly before next turn")
        }

        // 2. Server-side error payload
        val errorObj = root["error"] as? JsonObject
        if (errorObj != null) {
            val errMsg = (errorObj["message"] as? JsonPrimitive)?.contentOrNull ?: rawFrame.take(220)
            setupDeferred?.completeExceptionally(IllegalStateException(errMsg))
            activeTurnDeferred?.complete(TurnSignal.SocketError(errMsg))
            return
        }

        // 3. INSTANT `toolCall` detection — returns IMMEDIATELY without waiting for audio or turnComplete!
        val toolCallObj = root["toolCall"] as? JsonObject
        val functionCallsArr = toolCallObj?.get("functionCalls") as? JsonArray
        if (functionCallsArr != null && functionCallsArr.isNotEmpty()) {
            val parsedCalls = mutableListOf<IncomingFunctionCall>()
            for (el in functionCallsArr) {
                val fc = el as? JsonObject ?: continue
                val callName = (fc["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (callName.isBlank()) continue
                val callId = (fc["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    .ifBlank { "call_${System.currentTimeMillis()}_${parsedCalls.size}" }
                val argsObj = (fc["args"] as? JsonObject) ?: JsonObject(emptyMap())
                parsedCalls.add(IncomingFunctionCall(id = callId, name = callName, args = argsObj))
            }
            if (parsedCalls.isNotEmpty()) {
                activeTurnDeferred?.complete(TurnSignal.ToolCalls(parsedCalls))
                return
            }
        }

        // 4. Ignore audio chunks completely (ZERO decoding, ZERO playback), track non-tool turnComplete
        val serverContent = root["serverContent"] as? JsonObject ?: return
        val modelTurn = serverContent["modelTurn"] as? JsonObject
        val parts = modelTurn?.get("parts") as? JsonArray
        if (parts != null && parts.isNotEmpty()) {
            receivedNonToolAudioOrTextThisTurn = true
            lastNonToolActivityAtMs = System.currentTimeMillis()
        }
        val outTranscript = ((serverContent["outputTranscription"] as? JsonObject)
            ?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (outTranscript.isNotBlank()) {
            receivedNonToolAudioOrTextThisTurn = true
            lastNonToolActivityAtMs = System.currentTimeMillis()
        }

        val turnComplete = (serverContent["turnComplete"] as? JsonPrimitive)?.contentOrNull
            ?.equals("true", ignoreCase = true) == true
        if (turnComplete) {
            activeTurnDeferred?.complete(TurnSignal.TurnEndedWithoutTool(outTranscript))
        }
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
    ): LiveTurnDecision = mutex.withLock {
        val compactApps = installedAppsSummary.take(MAX_APPS_CHARS)
        val compactUi = screenUiCompact.take(MAX_SCREEN_CHARS)
        val initialText = buildString {
            append("NEW_TASK_GOAL: \"$goal\"\n")
            append("CURRENT_APP: $currentPackage | PLAY_STORE: $isPlayStoreInstalled\n")
            if (savedFieldsSummary.isNotBlank()) append("SAVED_USER_FIELDS:\n${savedFieldsSummary.take(6000)}\n")
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP:\n${liveOtpsAndNotifs.take(3000)}\n")
            if (compactApps.isNotBlank()) append("INSTALLED_APPS:\n$compactApps\n")
            append("CURRENT_SCREEN_UI:\n$compactUi\n")
            if (supportsLiveVideoStream) {
                append("DEMO_MAX_LIVE_VISION: ACTIVE — You are receiving continuous live annotated screenshots. Immediately form accurate `milestones` and adjust them anytime via `addMilestones`/`removeMilestoneIndices`, and use `mark_on_screen` whenever you want to visually highlight an item for the user.\n")
            }
            append("SILENT TOOL-ONLY INSTRUCTION: Emit ZERO speech and ZERO text. Inspect CURRENT_SCREEN_UI and call tool(s) NOW (`execute_actions`, `mark_on_screen`, `check_installed_apps`, `inspect_screen_vision`, `inspect_app`, `web_search_live`, `request_upfront_inputs`, `place_call`, `send_sms_message`, `device_clipboard`, `wait_and_watch`, `pause_for_user`, or `finish_task`). Leave spokenHindi and summaryHindi EMPTY.")
        }

        return@withLock executeTurnLocked(
            goal = goal,
            stepNumber = 1,
            turnPromptText = initialText,
            screenshotBitmap = screenshotBitmap,
            isNewTaskGoal = true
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
    ): LiveTurnDecision = mutex.withLock {
        val updateText = buildString {
            append("ORIGINAL_USER_GOAL: \"$goal\"\n")
            append("STEP #$stepNumber | APP: $currentPackage | MECH_OK: $lastStepSucceeded\n")
            append("GROUND_TRUTH_DIFF: ${lastActionOutcome.take(3500)}\n")
            if (checklistProgress.isNotBlank()) append("LIVE_PLAN_CHECKLIST:\n${checklistProgress.take(4500)}\n")
            if (loopWarning.isNotBlank()) append("STUCK_ALERT: ${loopWarning.take(1200)}\n")
            if (failedElementsBlacklist.isNotEmpty()) {
                append("AVOID_FAILED: ${failedElementsBlacklist.joinToString(", ")}\n")
            }
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP: ${liveOtpsAndNotifs.take(3000)}\n")
            if (installedAppsSummaryIfNeeded.isNotBlank()) {
                append("INSTALLED_APPS:\n${installedAppsSummaryIfNeeded.take(MAX_APPS_CHARS)}\n")
            }
            append("LIVE_SCREEN_UI:\n${screenUiCompact.take(MAX_SCREEN_CHARS)}\n")
            if (supportsLiveVideoStream) {
                append("DEMO_MAX_LIVE_VISION: ACTIVE — Use the streamed live frames + annotated snapshot to adapt `addMilestones`/`removeMilestoneIndices` immediately as the screen updates, or call `mark_on_screen` to highlight anything for the user.\n")
            }
            append("SILENT TOOL-ONLY: Verify GROUND_TRUTH_DIFF + LIVE_SCREEN_UI, then emit tool call(s) IMMEDIATELY with ZERO speech and EMPTY spokenHindi/summaryHindi.")
        }

        return@withLock executeTurnLocked(
            goal = goal,
            stepNumber = stepNumber,
            turnPromptText = updateText,
            screenshotBitmap = screenshotBitmap,
            isNewTaskGoal = false
        )
    }

    private suspend fun executeTurnLocked(
        goal: String,
        stepNumber: Int,
        turnPromptText: String,
        screenshotBitmap: Bitmap?,
        isNewTaskGoal: Boolean
    ): LiveTurnDecision = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        var lastError: Throwable? = null

        for (attempt in 1..2) {
            try {
                // Prevent quadratic token bloat & server ~10-15m lifetime drops across 2-4 hour tasks:
                // 1) Between goals after MAX_TURNS_BEFORE_FRESH_SESSION, OR
                // 2) Mid-task proactively on server `goAway`, every MID_TASK_ROTATE_TURNS, or after PROACTIVE_SOCKET_REFRESH_MS
                val socketAgeMs = if (socketOpenedAtMs > 0L) System.currentTimeMillis() - socketOpenedAtMs else 0L
                val shouldRotateBetweenGoals = isNewTaskGoal && isConnected && totalLiveTurns >= MAX_TURNS_BEFORE_FRESH_SESSION
                val shouldRotateMidTask = !isNewTaskGoal && isConnected && (
                    serverGoAwayRequested ||
                        currentSocketTurns >= MID_TASK_ROTATE_TURNS ||
                        socketAgeMs >= PROACTIVE_SOCKET_REFRESH_MS
                    )
                if (shouldRotateBetweenGoals || shouldRotateMidTask) {
                    Log.i(
                        TAG,
                        "Rotating Gemini 4 Live socket cleanly (betweenGoals=$shouldRotateBetweenGoals, goAway=$serverGoAwayRequested, socketTurns=$currentSocketTurns, ageSec=${socketAgeMs / 1000L})"
                    )
                    if (isNewTaskGoal) {
                        totalLiveTurns = 0
                        latestResumableHandle = null
                    }
                    closeSocketOnlyLocked()
                    pendingActionFunctionCalls = emptyList()
                    serverGoAwayRequested = false
                    currentSocketTurns = 0
                }
                if (!isConnected || webSocket == null) {
                    connectLocked()
                }
                val ws = webSocket ?: throw IllegalStateException("Gemini 4 Live WebSocket unavailable")

                // If previous task ended with a pending `finish_task` toolCall ID, cleanly close that toolResponse before starting new goal
                if (isNewTaskGoal && pendingActionFunctionCalls.isNotEmpty()) {
                    val flushResponses = JSONArray()
                    for ((callId, callName) in pendingActionFunctionCalls) {
                        flushResponses.put(
                            JSONObject()
                                .put("id", callId)
                                .put("name", callName)
                                .put("response", JSONObject().put("result", "Previous task paused cleanly. Ready for new task goal."))
                        )
                    }
                    ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", flushResponses)).toString())
                    pendingActionFunctionCalls = emptyList()
                }

                // Optional screenshot attachment if explicitly supplied
                if (screenshotBitmap != null) {
                    sendRealtimeJpegChunk(ws, screenshotBitmap)
                }

                // Send step outcome as native `toolResponse` if replying to prior action `toolCall`, else `clientContent`
                if (!isNewTaskGoal && pendingActionFunctionCalls.isNotEmpty()) {
                    val responsesArr = JSONArray()
                    for ((callId, callName) in pendingActionFunctionCalls) {
                        responsesArr.put(
                            JSONObject()
                                .put("id", callId)
                                .put("name", callName)
                                .put("response", JSONObject().put("screen_observation", turnPromptText))
                        )
                    }
                    pendingActionFunctionCalls = emptyList()
                    val ok = ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responsesArr)).toString())
                    if (!ok) throw IllegalStateException("Failed to transmit toolResponse on Gemini 4 Live WebSocket")
                } else {
                    val ok = sendClientContentText(ws, turnPromptText)
                    if (!ok) throw IllegalStateException("Failed to transmit clientContent on Gemini 4 Live WebSocket")
                }

                // Notify live HUD that frame is sent and Gemini 4 Live is thinking
                onSkillStatus?.invoke("THINKING • Step $stepNumber", "Analyzing screen & tools...")

                // Execute up to 5 mid-turn parallel skill rounds before receiving the action tool call
                return@withContext awaitAndResolveToolCallsLocked(
                    ws = ws,
                    stepNumber = stepNumber,
                    t0 = t0
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                lastError = err
                Log.w(TAG, "Gemini 4 Live turn attempt $attempt failed (step $stepNumber): ${err.message}")
                closeSocketOnlyLocked()
                pendingActionFunctionCalls = emptyList()
                if (attempt < 2) {
                    delay(250L)
                }
            }
        }

        throw IllegalStateException(
            "Gemini 4 Live Task turn failed: ${lastError?.message ?: "Connection interrupted"}",
            lastError
        )
    }

    private suspend fun awaitAndResolveToolCallsLocked(
        ws: WebSocket,
        stepNumber: Int,
        t0: Long
    ): LiveTurnDecision {
        var nudgedOnce = false
        var usedVisionToolThisTurn = false

        for (round in 0..5) {
            val signal = awaitNextTurnSignal()
            when (signal) {
                is TurnSignal.SocketError -> {
                    throw IllegalStateException(signal.message)
                }

                is TurnSignal.TurnEndedWithoutTool -> {
                    if (!nudgedOnce) {
                        nudgedOnce = true
                        sendClientContentText(
                            ws,
                            "SILENT TOOL CALL ONLY — do NOT speak or reply with text. Immediately emit `execute_actions`, `inspect_screen_vision`, `wait_and_watch`, `pause_for_user`, or `finish_task` for the live screen."
                        )
                        continue
                    }
                    throw IllegalStateException("Gemini 4 Live returned without emitting a tool call")
                }

                is TurnSignal.ToolCalls -> {
                    val calls = signal.calls
                    val skillCalls = calls.filter { it.name.lowercase() in MID_TURN_SKILL_NAMES }
                    val actionCalls = calls.filterNot { it.name.lowercase() in MID_TURN_SKILL_NAMES }

                    // Execute all mid-turn skill calls in PARALLEL (`check_installed_apps`, `inspect_screen_vision`, `inspect_app`, `web_search_live`)
                    if (skillCalls.isNotEmpty() && actionCalls.isEmpty()) {
                        val visionBitmaps = mutableListOf<Bitmap>()
                        val skillResults = coroutineScope {
                            skillCalls.map { call ->
                                async(Dispatchers.IO) {
                                    executeMidTurnSkill(call)
                                }
                            }.awaitAll()
                        }
                        val responsesArr = JSONArray()
                        for ((call, resultPair) in skillCalls.zip(skillResults)) {
                            val (resultText, maybeBmp) = resultPair
                            if (maybeBmp != null) {
                                visionBitmaps.add(maybeBmp)
                                if (call.name.equals("inspect_screen_vision", ignoreCase = true)) {
                                    usedVisionToolThisTurn = true
                                }
                            }
                            responsesArr.put(
                                JSONObject()
                                    .put("id", call.id)
                                    .put("name", call.name)
                                    .put("response", JSONObject().put("result", resultText))
                            )
                        }
                        for (bmp in visionBitmaps) {
                            sendRealtimeJpegChunk(ws, bmp)
                            runCatching { bmp.recycle() }
                        }
                        val sent = ws.send(
                            JSONObject()
                                .put("toolResponse", JSONObject().put("functionResponses", responsesArr))
                                .toString()
                        )
                        if (!sent) throw IllegalStateException("Failed to send parallel skill toolResponse")
                        onSkillStatus?.invoke("THINKING • Step $stepNumber", "Evaluating skill output...")
                        continue
                    }

                    // If Gemini emitted BOTH mid-turn skill calls AND an action call in the same parallel batch,
                    // forward any requested vision bitmap and respond cleanly before executing the action call!
                    if (skillCalls.isNotEmpty() && actionCalls.isNotEmpty()) {
                        val skillResults = coroutineScope {
                            skillCalls.map { call ->
                                async(Dispatchers.IO) { executeMidTurnSkill(call) }
                            }.awaitAll()
                        }
                        val visionBitmaps = mutableListOf<Bitmap>()
                        val skillRespArr = JSONArray()
                        for ((call, resultPair) in skillCalls.zip(skillResults)) {
                            resultPair.second?.let { bmp ->
                                visionBitmaps.add(bmp)
                                if (call.name.equals("inspect_screen_vision", ignoreCase = true)) {
                                    usedVisionToolThisTurn = true
                                }
                            }
                            skillRespArr.put(
                                JSONObject()
                                    .put("id", call.id)
                                    .put("name", call.name)
                                    .put("response", JSONObject().put("result", resultPair.first))
                            )
                        }
                        for (bmp in visionBitmaps) {
                            sendRealtimeJpegChunk(ws, bmp)
                            runCatching { bmp.recycle() }
                        }
                        ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", skillRespArr)).toString())
                    }

                    // Pick the primary action call and save all action call IDs so next turn delivers native `toolResponse`
                    val primaryAction = actionCalls.first()
                    pendingActionFunctionCalls = actionCalls.map { it.id to it.name }

                    val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    totalLiveTurns++
                    currentSocketTurns++
                    val modelTag = "Gemini 4 Live ⚡ (Key#${activeKeyIndex + 1} • ${rtt}ms)"

                    val parsed = LivePipeProtocol.parseToolCallToLiveTurn(
                        toolName = primaryAction.name,
                        args = primaryAction.args,
                        roundTripMs = rtt,
                        stepNumber = stepNumber,
                        modelTag = modelTag,
                        batchPrefix = "Gemini4Live"
                    ).copy(usedVisionTool = usedVisionToolThisTurn)
                    return stripTaskSpeechFromDecision(parsed)
                }
            }
        }

        throw IllegalStateException("Exceeded mid-turn skill rounds without an action tool call")
    }

    private suspend fun awaitNextTurnSignal(): TurnSignal {
        val deferred = CompletableDeferred<TurnSignal>()
        activeTurnDeferred = deferred
        receivedNonToolAudioOrTextThisTurn = false
        lastNonToolActivityAtMs = 0L

        val startMs = System.currentTimeMillis()
        try {
            while (!deferred.isCompleted) {
                val now = System.currentTimeMillis()
                if (now - startMs >= TURN_TIMEOUT_MS) {
                    return TurnSignal.SocketError("Gemini 4 Live turn timed out (${TURN_TIMEOUT_MS / 1000}s)")
                }
                // Anti-audio-drift guard: if model accidentally started streaming audio without toolCall for >5s, cut it short cleanly
                if (receivedNonToolAudioOrTextThisTurn &&
                    lastNonToolActivityAtMs > 0L &&
                    now - startMs >= AUDIO_DRIFT_CUTOFF_MS
                ) {
                    return TurnSignal.TurnEndedWithoutTool("")
                }
                val res = withTimeoutOrNull(250L) { deferred.await() }
                if (res != null) return res
            }
            return deferred.await()
        } finally {
            if (activeTurnDeferred === deferred) {
                activeTurnDeferred = null
            }
        }
    }

    private suspend fun executeMidTurnSkill(call: IncomingFunctionCall): Pair<String, Bitmap?> {
        return when (call.name.lowercase()) {
            "check_installed_apps" -> {
                val query = (call.args["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("SKILL • APPS", "Checking: ${query.ifBlank { "installed apps" }}")
                val res = runCatching { onCheckInstalledApps?.invoke(query) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "No matching installed app found for '$query'."
                res.take(5000) to null
            }

            "inspect_app" -> {
                val target = (call.args["appNameOrPackage"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("SKILL • X-RAY", "Scanning: $target")
                val res = runCatching { onInspectAppDeepXRay?.invoke(target) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Deep X-Ray unavailable for '$target'."
                res.take(5000) to null
            }

            "inspect_screen_vision" -> {
                val reason = (call.args["reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("SKILL • VISION", reason.ifBlank { "Inspecting live screen..." })
                val pair = runCatching { onInspectScreenVision?.invoke(reason) }.getOrNull()
                val bmp = pair?.first
                val summary = pair?.second.orEmpty().ifBlank { "Live screenshot captured and attached." }
                summary.take(4000) to bmp
            }

            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH -> {
                val query = (call.args["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("SKILL • SEARCH", query)
                onLiveSearchStatus?.invoke("Searching live web: $query")
                val searchRes = runCatching {
                    TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                }.getOrNull()
                onLiveSearchStatus?.invoke("")
                val digest = searchRes?.toToolPayloadText().orEmpty().ifBlank {
                    "No live web results found for '$query'."
                }
                digest.take(4500) to null
            }

            else -> "Tool '${call.name}' executed." to null
        }
    }

    /**
     * Enforces strictly silent Task Mode execution: zero spoken announcements on steps or completion.
     */
    private fun stripTaskSpeechFromDecision(turn: LiveTurnDecision): LiveTurnDecision {
        return turn.copy(
            isConversationalChatOnly = false,
            chatReplyHindi = "",
            decision = turn.decision.copy(
                spokenHindi = "",
                chainedActions = turn.decision.chainedActions.map { sub ->
                    sub.copy(spokenHindiNote = "")
                }
            )
        )
    }

    private fun sendClientContentText(ws: WebSocket, text: String): Boolean {
        val payload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", text))
                            )
                    )
                )
                .put("turnComplete", true)
        )
        return ws.send(payload.toString())
    }

    private fun sendRealtimeJpegChunk(ws: WebSocket, bitmap: Bitmap): Boolean {
        val b64 = encodeBitmapJpeg(bitmap) ?: return false
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        )
        return ws.send(payload.toString())
    }

    private fun buildSetupPayloadJson(): String {
        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(
                JSONObject().put(
                    "text",
                    SILENT_TOOL_ONLY_HEADER + "\n\n" + LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT
                )
            )
        )

        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("temperature", 0.15)

        val tools = JSONArray().put(
            JSONObject().put("functionDeclarations", buildGeminiTaskFunctionDeclarations())
        )

        val setupObj = JSONObject()
            .put("model", "models/${AiProviderConfig.GEMINI_TASK_LIVE_MODEL}")
            .put("generationConfig", generationConfig)
            .put("systemInstruction", systemInstruction)
            .put("tools", tools)

        if (useExtendedLiveSetup) {
            setupObj.put(
                "contextWindowCompression",
                JSONObject()
                    .put("triggerTokens", 24000)
                    .put(
                        "slidingWindow",
                        JSONObject().put("targetTokens", 12000)
                    )
            )
            val resumptionObj = JSONObject()
            val handle = latestResumableHandle?.trim().orEmpty()
            if (handle.isNotBlank()) {
                resumptionObj.put("handle", handle)
            }
            setupObj.put("sessionResumption", resumptionObj)
        }

        return JSONObject().put("setup", setupObj).toString()
    }

    private fun buildOrderedKeyIndices(): List<Int> {
        if (cleanKeys.isEmpty()) return emptyList()
        val safeIdx = activeKeyIndex.coerceIn(0, cleanKeys.lastIndex)
        return buildList {
            add(safeIdx)
            for (i in cleanKeys.indices) {
                if (i != safeIdx) add(i)
            }
        }
    }

    private fun encodeBitmapJpeg(bitmap: Bitmap?): String? {
        if (bitmap == null || bitmap.isRecycled) return null
        return runCatching {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 58, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun closeSocketOnlyLocked() {
        val ws = webSocket
        webSocket = null
        isConnected = false
        setupDeferred?.cancel()
        setupDeferred = null
        activeTurnDeferred?.cancel()
        activeTurnDeferred = null
        if (ws != null) {
            runCatching { ws.close(1000, "TapMind closed") }
        }
    }

    override suspend fun close() = mutex.withLock {
        pendingActionFunctionCalls = emptyList()
        latestResumableHandle = null
        serverGoAwayRequested = false
        currentSocketTurns = 0
        _needsContextRehydrate = false
        closeSocketOnlyLocked()
    }

    companion object {
        private const val TAG = "Gemini4LiveTaskWS"
        private const val SETUP_TIMEOUT_MS = 8_000L
        private const val TURN_TIMEOUT_MS = 32_000L
        private const val AUDIO_DRIFT_CUTOFF_MS = 4_500L
        private const val MAX_TURNS_BEFORE_FRESH_SESSION = 16
        private const val MID_TASK_ROTATE_TURNS = 24
        private const val PROACTIVE_SOCKET_REFRESH_MS = 11 * 60 * 1000L
        private const val MAX_SCREEN_CHARS = 12_000
        private const val MAX_APPS_CHARS = 8_000

        private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

        private val wsHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        private val MID_TURN_SKILL_NAMES = setOf(
            "check_installed_apps",
            "inspect_screen_vision",
            "inspect_app",
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH
        )

        val GEMINI_TASK_TOOL_NAMES: List<String> = listOf(
            "execute_actions",
            "mark_on_screen",
            "wait_and_watch",
            "request_upfront_inputs",
            "finish_task",
            "pause_for_user",
            "place_call",
            "send_sms_message",
            "device_clipboard",
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
            "check_installed_apps",
            "inspect_screen_vision",
            "inspect_app"
        )

        const val SILENT_TOOL_ONLY_HEADER = """
STRICT SILENT TOOL-ONLY EXECUTION LOCK (MANDATORY — NEVER VIOLATE):
1. ZERO SPEECH & ZERO TEXT REPLIES: You MUST NEVER speak a single word, NEVER generate audio commentary, and NEVER type conversational chat replies!
2. SCREEN-TASK ONLY: Inspect CURRENT_SCREEN_UI / LIVE_SCREEN_UI (and call `inspect_screen_vision` whenever visual clarity or visual state verification is needed, strictly only when text UI is insufficient) and execute Android UI tasks completely via tool calls.
3. INSTANT TOOL CALLS WITH ZERO PREAMBLE: Emit your `toolCall` IMMEDIATELY as your very first output on every turn.
4. PARALLEL TOOLS SUPPORTED: You may invoke multiple independent skill tools in parallel in one `toolCall` (e.g., `check_installed_apps` + `web_search_live` or `inspect_screen_vision`).
5. SILENT COMPLETION (ZERO PREMATURE FINISH): NEVER call `finish_task` while any planned step or goal requirement remains undone! Only when 100% of ORIGINAL_USER_GOAL is genuinely verified complete on screen, call `finish_task` with concrete `verificationEvidence`, EMPTY `summaryHindi: ""`, and EMPTY `spokenHindi: ""`.
6. Leave `spokenHindi`, `summaryHindi`, and `reasonHindi` EMPTY `""` on every single tool call!
        """

        fun missingGeminiTaskKeyGuidanceHindi(): String =
            "🔑 Task Mode (Gemini 4 Live) के लिए Gemini API Key नहीं मिली! ऊपर Settings (⚙️) में जाकर 'Task Mode: Gemini 4 Live Key Vault' में अपनी Gemini API Key डालें या 'Preload Key' दबाएँ।"

        private fun fnDecl(name: String, description: String, parameters: JSONObject): JSONObject {
            return JSONObject()
                .put("name", name)
                .put("description", description)
                .put("parameters", parameters)
        }

        internal fun buildGeminiTaskFunctionDeclarations(): JSONArray {
            val arr = JSONArray()

            // 1. execute_actions
            arr.put(
                fnDecl(
                    name = "execute_actions",
                    description = "Execute 1 or more ordered Android UI/device actions to advance the active task milestone silently.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("spokenHindi", JSONObject().put("type", "STRING").put("description", "Always leave empty string."))
                                .put("lastStepVerified", JSONObject().put("type", "BOOLEAN"))
                                .put("verificationNote", JSONObject().put("type", "STRING"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "INTEGER"))
                                .put("milestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("updatedMilestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("addMilestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("removeMilestoneIndices", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "INTEGER")))
                                .put("planChangeReason", JSONObject().put("type", "STRING"))
                                .put("successCriteria", JSONObject().put("type", "STRING"))
                                .put(
                                    "actions",
                                    JSONObject()
                                        .put("type", "ARRAY")
                                        .put(
                                            "items",
                                            JSONObject()
                                                .put("type", "OBJECT")
                                                .put(
                                                    "properties",
                                                    JSONObject()
                                                        .put("action", JSONObject().put("type", "STRING"))
                                                        .put("elementId", JSONObject().put("type", "INTEGER"))
                                                        .put("targetLabel", JSONObject().put("type", "STRING"))
                                                        .put("targetViewIdName", JSONObject().put("type", "STRING"))
                                                        .put("text", JSONObject().put("type", "STRING"))
                                                        .put("phoneNumber", JSONObject().put("type", "STRING"))
                                                        .put("appNameOrPackage", JSONObject().put("type", "STRING"))
                                                        .put("activityName", JSONObject().put("type", "STRING"))
                                                        .put("intentAction", JSONObject().put("type", "STRING"))
                                                        .put("url", JSONObject().put("type", "STRING"))
                                                        .put("direction", JSONObject().put("type", "STRING"))
                                                        .put("scrollSteps", JSONObject().put("type", "INTEGER"))
                                                        .put("x", JSONObject().put("type", "INTEGER"))
                                                        .put("y", JSONObject().put("type", "INTEGER"))
                                                        .put("x2", JSONObject().put("type", "INTEGER"))
                                                        .put("y2", JSONObject().put("type", "INTEGER"))
                                                        .put("durationMs", JSONObject().put("type", "INTEGER"))
                                                        .put("pressEnter", JSONObject().put("type", "BOOLEAN"))
                                                        .put("waitSeconds", JSONObject().put("type", "INTEGER"))
                                                        .put("waitUntilText", JSONObject().put("type", "STRING"))
                                                )
                                                .put("required", JSONArray().put("action"))
                                        )
                                )
                        )
                        .put("required", JSONArray(listOf("thought", "actions")))
                )
            )

            // 2. wait_and_watch
            arr.put(
                fnDecl(
                    name = "wait_and_watch",
                    description = "Wait dynamically for screen loading, download, OTP arrival, or rendering.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("waitSeconds", JSONObject().put("type", "INTEGER"))
                                .put("waitUntilText", JSONObject().put("type", "STRING"))
                                .put("reasonHindi", JSONObject().put("type", "STRING"))
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "INTEGER"))
                                .put("addMilestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("removeMilestoneIndices", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "INTEGER")))
                                .put("planChangeReason", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("waitSeconds"))
                )
            )

            // 3. request_upfront_inputs
            arr.put(
                fnDecl(
                    name = "request_upfront_inputs",
                    description = "Ask user ONCE upfront for genuinely required missing personal details or documents.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("reasonHindi", JSONObject().put("type", "STRING"))
                                .put(
                                    "fields",
                                    JSONObject()
                                        .put("type", "ARRAY")
                                        .put(
                                            "items",
                                            JSONObject()
                                                .put("type", "OBJECT")
                                                .put(
                                                    "properties",
                                                    JSONObject()
                                                        .put("key", JSONObject().put("type", "STRING"))
                                                        .put("labelHindi", JSONObject().put("type", "STRING"))
                                                        .put("placeholder", JSONObject().put("type", "STRING"))
                                                        .put("fieldType", JSONObject().put("type", "STRING"))
                                                )
                                                .put("required", JSONArray(listOf("key", "labelHindi")))
                                        )
                                )
                        )
                        .put("required", JSONArray(listOf("reasonHindi", "fields")))
                )
            )

            // 4. finish_task (silent auto-pause on verified completion)
            arr.put(
                fnDecl(
                    name = "finish_task",
                    description = "Call silently ONLY AFTER 100% of the entire user goal and every planned step are genuinely verified complete on screen — NEVER call prematurely on partial steps.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("summaryHindi", JSONObject().put("type", "STRING").put("description", "Leave empty string."))
                                .put("verificationEvidence", JSONObject().put("type", "STRING"))
                                .put("completedGoalCheck", JSONObject().put("type", "STRING"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "INTEGER"))
                        )
                        .put("required", JSONArray(listOf("verificationEvidence")))
                )
            )

            // 5. pause_for_user
            arr.put(
                fnDecl(
                    name = "pause_for_user",
                    description = "Pause strictly for biometric lock, visual CAPTCHA, or final UPI PIN payment.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("pauseReasonHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("pauseReasonHindi"))
                )
            )

            // 6. place_call
            arr.put(
                fnDecl(
                    name = "place_call",
                    description = "Open Phone Dialer pre-filled with a phone number or search contact name.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("phoneNumberOrName", JSONObject().put("type", "STRING"))
                                .put("thought", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("phoneNumberOrName"))
                )
            )

            // 7. send_sms_message
            arr.put(
                fnDecl(
                    name = "send_sms_message",
                    description = "Open Android Messages composer pre-filled with recipient number(s) and message text.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("phoneNumber", JSONObject().put("type", "STRING"))
                                .put("messageText", JSONObject().put("type", "STRING"))
                                .put("thought", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray(listOf("phoneNumber", "messageText")))
                )
            )

            // 8. device_clipboard
            arr.put(
                fnDecl(
                    name = "device_clipboard",
                    description = "Read (GET) or write (SET) the Android clipboard.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("mode", JSONObject().put("type", "STRING"))
                                .put("text", JSONObject().put("type", "STRING"))
                                .put("thought", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("mode"))
                )
            )

            // 9. web_search_live (parallel on-demand skill)
            arr.put(
                fnDecl(
                    name = TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
                    description = "Search live Google News & Web for up-to-date UI paths, URLs, menus, prices, or facts.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("query"))
                )
            )

            // 10. check_installed_apps (parallel on-demand skill)
            arr.put(
                fnDecl(
                    name = "check_installed_apps",
                    description = "Check if a specific app is installed on this phone and get its exact Android package name.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("query"))
                )
            )

            // 11. inspect_screen_vision (parallel on-demand skill)
            arr.put(
                fnDecl(
                    name = "inspect_screen_vision",
                    description = "Capture and visually inspect a live screenshot ONLY when UI text tree is insufficient.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject().put("reason", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("reason"))
                )
            )

            // 12. inspect_app (parallel on-demand skill)
            arr.put(
                fnDecl(
                    name = "inspect_app",
                    description = "On-demand Deep App X-Ray scanner for an installed app's exported activities & internal screens.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject().put("appNameOrPackage", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("appNameOrPackage"))
                )
            )

            // 13. mark_on_screen (visual screen highlight & spotlight overlay)
            arr.put(
                fnDecl(
                    name = "mark_on_screen",
                    description = "Visually highlight, box, or spotlight a UI element or screen area directly over any app to show the user.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("label", JSONObject().put("type", "STRING"))
                                .put("elementId", JSONObject().put("type", "INTEGER"))
                                .put("targetLabel", JSONObject().put("type", "STRING"))
                                .put("targetViewIdName", JSONObject().put("type", "STRING"))
                                .put("x", JSONObject().put("type", "INTEGER"))
                                .put("y", JSONObject().put("type", "INTEGER"))
                                .put("width", JSONObject().put("type", "INTEGER"))
                                .put("height", JSONObject().put("type", "INTEGER"))
                                .put("shape", JSONObject().put("type", "STRING"))
                                .put("spotlight", JSONObject().put("type", "BOOLEAN"))
                                .put("durationMs", JSONObject().put("type", "INTEGER"))
                                .put("thought", JSONObject().put("type", "STRING"))
                                .put("completedMilestoneIndex", JSONObject().put("type", "INTEGER"))
                                .put("addMilestones", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                .put("removeMilestoneIndices", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "INTEGER")))
                                .put("planChangeReason", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("label"))
                )
            )

            return arr
        }
    }
}
