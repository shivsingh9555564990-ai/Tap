package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.agent.TaskSubMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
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
    private var stagedWebSocket: WebSocket? = null

    @Volatile
    private var stagedSetupDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var isHandingOffSocket: Boolean = false

    @Volatile
    private var isBackgroundHandoffInProgress: Boolean = false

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

    @Volatile
    var onMusicControl: (suspend (action: String, query: String) -> String)? = null

    @Volatile
    var onMusicControlDetailed: (suspend (action: String, paramsJson: String) -> String)? = null

    @Volatile
    var onGenerateTopicNotesPdf: (suspend (topic: String) -> String)? = null

    @Volatile
    var onAppControl: (suspend (category: String, action: String, paramsJson: String) -> String)? = null

    @Volatile
    var onVirtualBrowserOpen: (suspend (url: String) -> String)? = null

    @Volatile
    var onVirtualBrowserInspect: (suspend () -> String)? = null

    @Volatile
    var onVirtualBrowserAction: (suspend (action: String, elementIndex: Int?, cssSelector: String?, text: String?, pressEnter: Boolean, direction: String, scrollPixels: Int) -> String)? = null

    @Volatile
    var onVirtualBrowserScreenshot: (suspend () -> Pair<Bitmap?, String>)? = null

    @Volatile
    var onVirtualBrowserClose: (suspend () -> String)? = null

    // Full-duplex Option A Live Audio callbacks (Task Mode live conversation + tool calling)
    @Volatile
    var isLiveAudioDuplexEnabled: Boolean = false
        private set

    @Volatile
    var fullHistoryProvider: (suspend () -> String)? = null

    @Volatile
    var fullSessionHistoryProvider: (suspend () -> Pair<Long, String>)? = null

    @Volatile
    var onToolResponseDispatched: (() -> Unit)? = null

    @Volatile
    private var activeBoundSessionId: Long = -1L

    @Volatile
    var onServerAudioPcmChunk: ((pcmBytes: ByteArray, sampleRate: Int) -> Unit)? = null

    @Volatile
    var onServerAudioTurnComplete: ((userTranscript: String, aiText: String) -> Unit)? = null

    @Volatile
    var onServerAudioInterrupted: (() -> Unit)? = null

    @Volatile
    var onServerLivePartialText: ((userTranscript: String, aiPartialText: String) -> Unit)? = null

    @Volatile
    var onIdleVoiceTriggeredToolCalls: ((userTranscript: String, decision: LiveTurnDecision, pendingCalls: List<Pair<String, String>>) -> Unit)? = null

    @Volatile
    var onIdleSkillResultReady: ((skillName: String, resultSummary: String) -> Unit)? = null

    @Volatile
    var onSocketUnexpectedlyClosed: ((reason: String) -> Unit)? = null

    @Volatile
    var taskContinuityStateProvider: (suspend () -> String)? = null

    private val duplexBgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idleToolDispatchMutex = Mutex()
    private val midTaskLiveGuidanceQueue = ConcurrentLinkedQueue<String>()

    val connectedModel: String = AiProviderConfig.GEMINI_TASK_LIVE_MODEL

    override val pipeLabel: String
        get() = if (isLiveAudioDuplexEnabled) "Gemini 4 Live 🎙️⚡ (Duplex)" else "Gemini 4 Live ⚡ (WS)"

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
    private var useLiveSpeechConfig: Boolean = true

    @Volatile
    private var useLiveInputTranscription: Boolean = true

    @Volatile
    private var useRealtimeAudioField: Boolean = true

    @Volatile
    private var preferTextOnlyModality: Boolean = true

    @Volatile
    private var wsServerRejectedTextModality: Boolean = false

    @Volatile
    private var historySeededOnCurrentSocket: Boolean = false

    @Volatile
    private var isToolResponseInFlight: Boolean = false

    @Volatile
    private var toolResponseInFlightSinceMs: Long = 0L

    @Volatile
    var serverAudioBytesReceivedLastTurn: Long = 0L
        private set

    @Volatile
    private var serverAudioBytesThisTurn: Long = 0L

    @Volatile
    private var cachedPureTextRestModels: List<String> = emptyList()

    private val planRestHistory = mutableListOf<JSONObject>()

    val isTextOnlyModalityActive: Boolean
        get() = !isLiveAudioDuplexEnabled && preferTextOnlyModality && !wsServerRejectedTextModality

    @Volatile
    private var lastConnectUsedResumptionHandle: Boolean = false

    @Volatile
    private var _needsContextRehydrate: Boolean = false

    @Volatile
    private var activeTaskSubMode: TaskSubMode = TaskSubMode.EXECUTE_MODE

    private val turnTextLock = Any()
    private val turnAccumulatedText = StringBuilder()
    private val turnAccumulatedTranscript = StringBuilder()
    private val idleInputTranscript = StringBuilder()
    private val idleOutputText = StringBuilder()
    private val idleOutputTranscript = StringBuilder()

    override val needsContextRehydrate: Boolean
        get() = _needsContextRehydrate

    override fun markContextRehydrated() {
        _needsContextRehydrate = false
    }

    override fun setTaskSubMode(subMode: TaskSubMode) {
        activeTaskSubMode = subMode
    }

    suspend fun setLiveAudioDuplexMode(enabled: Boolean) = mutex.withLock {
        val changed = isLiveAudioDuplexEnabled != enabled
        isLiveAudioDuplexEnabled = enabled
        preferTextOnlyModality = !enabled
        if (changed && isConnected) {
            // Re-open cleanly on next connect() in the requested modality while preserving active chat isolation
            closeSocketOnlyLocked()
            pendingActionFunctionCalls = emptyList()
            isToolResponseInFlight = false
            latestResumableHandle = null
            historySeededOnCurrentSocket = false
        }
    }

    /**
     * Rotates/resets the persistent WebSocket context immediately when the user starts a New Chat
     * or switches to a different Task chat session, ensuring zero cross-chat history leaks.
     */
    suspend fun notifyActiveTaskSessionChanged(newSessionId: Long): Boolean = mutex.withLock {
        if (activeBoundSessionId == newSessionId) return@withLock false
        activeBoundSessionId = newSessionId
        latestResumableHandle = null
        historySeededOnCurrentSocket = false
        pendingActionFunctionCalls = emptyList()
        isToolResponseInFlight = false
        serverGoAwayRequested = false
        currentSocketTurns = 0
        _needsContextRehydrate = false
        midTaskLiveGuidanceQueue.clear()
        synchronized(turnTextLock) {
            idleInputTranscript.clear()
            idleOutputText.clear()
            idleOutputTranscript.clear()
            turnAccumulatedText.clear()
            turnAccumulatedTranscript.clear()
        }
        val wasConnected = isConnected && webSocket != null
        if (wasConnected) {
            closeSocketOnlyLocked()
        }
        return@withLock wasConnected
    }

    fun canSendRealtimeAudioNow(): Boolean {
        if (isToolResponseInFlight) {
            val staleNoPending = pendingActionFunctionCalls.isEmpty()
            val stuckMs = if (toolResponseInFlightSinceMs > 0L) {
                System.currentTimeMillis() - toolResponseInFlightSinceMs
            } else 0L
            if (staleNoPending || stuckMs > TOOL_RESPONSE_STUCK_AUTO_UNLOCK_MS) {
                Log.w(TAG, "Auto-clearing stuck isToolResponseInFlight (noPending=$staleNoPending, stuckMs=$stuckMs) so phone mic keeps streaming")
                isToolResponseInFlight = false
                toolResponseInFlightSinceMs = 0L
            }
        }
        return isConnected &&
            webSocket != null &&
            isLiveAudioDuplexEnabled &&
            !isToolResponseInFlight &&
            activeTaskSubMode == TaskSubMode.EXECUTE_MODE
    }

    internal fun buildRealtimeAudioPayloadJson(
        base64Pcm: String,
        useAudioField: Boolean = useRealtimeAudioField
    ): String {
        val pcmChunk = JSONObject()
            .put("mimeType", "audio/pcm;rate=16000")
            .put("data", base64Pcm)
        val realtimeObj = if (useAudioField) {
            JSONObject().put("audio", pcmChunk)
        } else {
            JSONObject().put("mediaChunks", JSONArray().put(pcmChunk))
        }
        return JSONObject().put("realtimeInput", realtimeObj).toString()
    }

    internal fun isRealtimeAudioFieldRejected(code: Int, reason: String): Boolean {
        if (reason.isBlank()) return false
        val lower = reason.lowercase(java.util.Locale.ROOT)
        // Never misclassify output/input transcription errors as realtimeInput.audio field rejection.
        val mentionsTranscriptionOnly = (
            lower.contains("audiotranscription") ||
                lower.contains("input_audio_transcription") ||
                lower.contains("output_audio_transcription")
            ) && !lower.contains("realtimeinput") && !lower.contains("realtime_input")
        if (mentionsTranscriptionOnly) return false

        val isFieldError = lower.contains("unknown name") ||
            lower.contains("cannot find field") ||
            lower.contains("no such field") ||
            lower.contains("invalid") ||
            code == 1007
        if (!isFieldError) return false

        val explicitlyTargetsRealtimeAudio = lower.contains("realtimeinput.audio") ||
            lower.contains("realtime_input.audio") ||
            Regex("""["'`]audio["'`]""").containsMatchIn(lower) ||
            ((lower.contains("realtimeinput") || lower.contains("realtime_input")) &&
                lower.contains("audio"))
        return explicitlyTargetsRealtimeAudio
    }

    internal fun shouldInvokeUnexpectedClose(wasReadyBeforeClose: Boolean, closeCode: Int? = null): Boolean {
        return wasReadyBeforeClose && (closeCode == null || closeCode != 1000)
    }

    fun sendRealtimeAudioChunk(pcmBytes: ByteArray): Boolean {
        if (!canSendRealtimeAudioNow() || pcmBytes.isEmpty()) return false
        val ws = webSocket ?: return false
        val b64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
        val payloadStr = buildRealtimeAudioPayloadJson(base64Pcm = b64, useAudioField = useRealtimeAudioField)
        return runCatching { ws.send(payloadStr) }.getOrDefault(false)
    }

    internal fun buildRealtimeAudioStreamEndJson(): String {
        return JSONObject()
            .put("realtimeInput", JSONObject().put("audioStreamEnd", true))
            .toString()
    }

    fun sendRealtimeAudioStreamEnd(): Boolean {
        if (!isConnected) return false
        val ws = webSocket ?: return false
        val payload = buildRealtimeAudioStreamEndJson()
        return runCatching { ws.send(payload) }.getOrDefault(false)
    }

    fun enqueueMidTaskLiveMessage(text: String) {
        val clean = text.trim()
        if (clean.isNotBlank()) {
            midTaskLiveGuidanceQueue.offer(clean)
        }
    }

    fun drainMidTaskLiveMessages(): String {
        if (midTaskLiveGuidanceQueue.isEmpty()) return ""
        val items = mutableListOf<String>()
        while (true) {
            val next = midTaskLiveGuidanceQueue.poll() ?: break
            items.add(next)
        }
        return items.joinToString("\n")
    }

    internal fun peekMidTaskLiveMessages(): String {
        if (midTaskLiveGuidanceQueue.isEmpty()) return ""
        return midTaskLiveGuidanceQueue.toList().filter { it.isNotBlank() }.joinToString("\n")
    }

    internal fun shouldProactivelyRotateSocket(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isConnected || webSocket == null) return false
        if (serverGoAwayRequested) return true
        val openedAt = socketOpenedAtMs
        return openedAt > 0L && (nowMs - openedAt) >= SOCKET_PROACTIVE_HANDOFF_AGE_MS
    }

    internal fun attachSocketStateForTest(
        ws: WebSocket?,
        openedAtMs: Long = System.currentTimeMillis(),
        goAway: Boolean = false
    ) {
        webSocket = ws
        isConnected = ws != null
        socketOpenedAtMs = openedAtMs
        serverGoAwayRequested = goAway
        if (ws != null) {
            registerActiveGlobalSocket(ws, this)
        }
    }

    internal fun attachStagedSocketForTest(ws: WebSocket?, ready: CompletableDeferred<Unit>?) {
        stagedWebSocket = ws
        stagedSetupDeferred = ready
        if (ws != null) {
            registerStagedGlobalSocket(ws)
        }
    }

    internal fun attachPendingToolCallsForTest(calls: List<Pair<String, String>>) {
        pendingActionFunctionCalls = calls
        isToolResponseInFlight = calls.isNotEmpty()
        toolResponseInFlightSinceMs = if (isToolResponseInFlight) System.currentTimeMillis() else 0L
    }

    internal fun isToolResponseInFlightForTest(): Boolean = isToolResponseInFlight

    internal fun beginSimulatedActiveTurnForTest() {
        activeTurnDeferred = CompletableDeferred()
        synchronized(turnTextLock) {
            turnAccumulatedText.clear()
            turnAccumulatedTranscript.clear()
            idleOutputTranscript.clear()
            idleOutputText.clear()
        }
    }

    fun clearPendingToolCallAckFromIdleAdoption() {
        pendingActionFunctionCalls = emptyList()
        isToolResponseInFlight = false
    }

    /**
     * Completes any pending `toolCall` IDs cleanly with [resultSummary] (preventing 1007/1008 stalls)
     * and, if Option A Live Audio is enabled and no audio streamed on the turn, asks Gemini 4 Live
     * to speak [speakHindiPrompt] out loud via the connected live server voice stream.
     */
    suspend fun dispatchToolResponseAndSpeakIfNeeded(
        resultSummary: String,
        speakHindiPrompt: String? = null
    ): Boolean = mutex.withLock {
        val ws = webSocket
        if (!isConnected || ws == null) {
            pendingActionFunctionCalls = emptyList()
            isToolResponseInFlight = false
            return@withLock false
        }
        var sentOk = true
        if (pendingActionFunctionCalls.isNotEmpty()) {
            val responsesArr = JSONArray()
            for ((callId, callName) in pendingActionFunctionCalls) {
                responsesArr.put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", callName)
                        .put("response", JSONObject().put("result", resultSummary.ifBlank { "Completed cleanly." }))
                )
            }
            pendingActionFunctionCalls = emptyList()
            sentOk = runCatching {
                ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responsesArr)).toString())
            }.getOrDefault(false)
        }
        isToolResponseInFlight = false
        onToolResponseDispatched?.invoke()

        val cleanSpeak = speakHindiPrompt?.trim().orEmpty()
        if (cleanSpeak.isNotBlank() && isLiveAudioDuplexEnabled && serverAudioBytesReceivedLastTurn == 0L) {
            val instruction = "[SPEAK_CONFIRMATION_ALOUD_ONLY]: Speak this brief confirmation in Hindi on your voice output stream right now without calling any screen/click tool: \"$cleanSpeak\""
            sendClientContentText(ws, instruction)
        }
        return@withLock sentOk
    }

    /**
     * Immediately halts any pending tool call cleanly and triggers Gemini Live voice speech over the open
     * Option A WebSocket (keeping the tunnel open on the exact current screen).
     */
    suspend fun speakStatusOnLiveAudioIfConnected(speakHindiPrompt: String): Boolean {
        val clean = speakHindiPrompt.trim()
        if (clean.isBlank()) return false
        return mutex.withLock {
            val ws = webSocket
            if (!isConnected || ws == null || !isLiveAudioDuplexEnabled) return@withLock false
            if (pendingActionFunctionCalls.isNotEmpty()) {
                val flushArr = JSONArray()
                for ((callId, callName) in pendingActionFunctionCalls) {
                    flushArr.put(
                        JSONObject()
                            .put("id", callId)
                            .put("name", callName)
                            .put("response", JSONObject().put("result", "Paused/halted immediately per user command."))
                    )
                }
                pendingActionFunctionCalls = emptyList()
                runCatching {
                    ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", flushArr)).toString())
                }
            }
            isToolResponseInFlight = false
            onToolResponseDispatched?.invoke()
            val instruction = "[SPEAK_CONFIRMATION_ALOUD_ONLY]: The user paused/stopped execution on this exact screen. Do NOT emit any screen click or action tool. Immediately speak this crisp confirmation aloud in Hindi: \"$clean\""
            sendClientContentText(ws, instruction)
        }
    }

    /**
     * Immediately sends a typed message over the open Option A live WebSocket when idle so
     * Gemini 4 Live begins streaming voice + action response in real time.
     */
    suspend fun sendDirectLiveConversationText(text: String): Boolean = mutex.withLock {
        val clean = text.trim()
        if (clean.isBlank()) return@withLock false
        activeTaskSubMode = TaskSubMode.EXECUTE_MODE
        if (!isLiveAudioDuplexEnabled) {
            isLiveAudioDuplexEnabled = true
            preferTextOnlyModality = false
            if (isConnected) {
                closeSocketOnlyLocked()
                pendingActionFunctionCalls = emptyList()
                isToolResponseInFlight = false
                latestResumableHandle = null
                historySeededOnCurrentSocket = false
            }
        }
        if (shouldProactivelyRotateSocket()) {
            rotateSocketWithPreHandoffLocked()
        } else if (isConnected && serverGoAwayRequested) {
            closeSocketOnlyLocked()
            pendingActionFunctionCalls = emptyList()
            isToolResponseInFlight = false
            serverGoAwayRequested = false
            currentSocketTurns = 0
        }
        if (!isConnected || webSocket == null) {
            connectLocked()
        }
        val ws = webSocket ?: return@withLock false
        if (pendingActionFunctionCalls.isNotEmpty()) {
            val flushResponses = JSONArray()
            for ((callId, callName) in pendingActionFunctionCalls) {
                flushResponses.put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", callName)
                        .put("response", JSONObject().put("result", "Completed cleanly; user sent a new live message."))
                )
            }
            ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", flushResponses)).toString())
            pendingActionFunctionCalls = emptyList()
            isToolResponseInFlight = false
        }
        seedFullHistoryIfNeededLocked(ws)
        return@withLock sendClientContentText(ws, clean)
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

    private class AudioRejectedInPlanModeException(val audioBytes: Long) :
        IllegalStateException("Server attempted to stream ${audioBytes}B audio in PLAN_MODE")

    private sealed class TurnSignal {
        data class ToolCalls(val calls: List<IncomingFunctionCall>) : TurnSignal()
        data class TurnEndedWithoutTool(val transcript: String) : TurnSignal()
        data class AudioRejectedInPlanMode(val audioBytes: Long) : TurnSignal()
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
                    historySeededOnCurrentSocket = attemptedResumeHandle
                    isConnected = true
                    webSocket?.let { seedFullHistoryIfNeededLocked(it) }
                    if (keyIdx != activeKeyIndex) {
                        activeKeyIndex = keyIdx
                        onActiveKeyRotated(keyIdx)
                    }
                    Log.i(TAG, "Connected $connectedModel WebSocket via Key#${keyIdx + 1} in ${latency}ms (resumed=$attemptedResumeHandle, duplexAudio=$isLiveAudioDuplexEnabled)")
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
                            historySeededOnCurrentSocket = false
                            isConnected = true
                            webSocket?.let { seedFullHistoryIfNeededLocked(it) }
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
                    if (preferTextOnlyModality &&
                        (msg.contains("responseModalities", ignoreCase = true) ||
                            msg.contains("modality", ignoreCase = true) ||
                            msg.contains("Only supports AUDIO", ignoreCase = true) ||
                            msg.contains("non-audio", ignoreCase = true) ||
                            msg.contains("modalities", ignoreCase = true))
                    ) {
                        preferTextOnlyModality = false
                        wsServerRejectedTextModality = true
                        Log.w(TAG, "WebSocket endpoint rejected TEXT modality ($msg); Plan Mode will route strictly via pure-TEXT REST (0B audio).")
                        runCatching {
                            openAndSetupSingleSocketLocked(wsBase = wsBase, apiKey = apiKey)
                            val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            connectLatencyMs = latency
                            socketOpenedAtMs = System.currentTimeMillis()
                            currentSocketTurns = 0
                            serverGoAwayRequested = false
                            lastConnectUsedResumptionHandle = false
                            _needsContextRehydrate = totalLiveTurns > 0
                            historySeededOnCurrentSocket = false
                            isConnected = true
                            webSocket?.let { seedFullHistoryIfNeededLocked(it) }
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
                    if ((useExtendedLiveSetup || useLiveSpeechConfig || useLiveInputTranscription) &&
                        (msg.contains("contextWindowCompression", ignoreCase = true) ||
                            msg.contains("sessionResumption", ignoreCase = true) ||
                            msg.contains("speechConfig", ignoreCase = true) ||
                            msg.contains("AudioTranscription", ignoreCase = true) ||
                            msg.contains("Unknown name", ignoreCase = true) ||
                            msg.contains("1007"))
                    ) {
                        val mentionsExtended = msg.contains("contextWindowCompression", ignoreCase = true) ||
                            msg.contains("sessionResumption", ignoreCase = true)
                        val mentionsSpeech = msg.contains("speechConfig", ignoreCase = true)
                        val mentionsTranscription = msg.contains("AudioTranscription", ignoreCase = true) ||
                            msg.contains("inputAudioTranscription", ignoreCase = true) ||
                            msg.contains("outputAudioTranscription", ignoreCase = true)
                        when {
                            mentionsExtended || mentionsSpeech || mentionsTranscription -> {
                                if (mentionsExtended) {
                                    useExtendedLiveSetup = false
                                    latestResumableHandle = null
                                }
                                if (mentionsSpeech) useLiveSpeechConfig = false
                                if (mentionsTranscription) useLiveInputTranscription = false
                            }
                            useExtendedLiveSetup -> {
                                useExtendedLiveSetup = false
                                latestResumableHandle = null
                            }
                            useLiveSpeechConfig -> {
                                useLiveSpeechConfig = false
                            }
                            else -> {
                                useLiveInputTranscription = false
                            }
                        }
                        Log.w(TAG, "Setup fallback (ext=$useExtendedLiveSetup, speech=$useLiveSpeechConfig, inTx=$useLiveInputTranscription) after: $msg")
                        runCatching {
                            openAndSetupSingleSocketLocked(wsBase = wsBase, apiKey = apiKey)
                            val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            connectLatencyMs = latency
                            socketOpenedAtMs = System.currentTimeMillis()
                            currentSocketTurns = 0
                            serverGoAwayRequested = false
                            lastConnectUsedResumptionHandle = false
                            _needsContextRehydrate = totalLiveTurns > 0
                            historySeededOnCurrentSocket = false
                            isConnected = true
                            webSocket?.let { seedFullHistoryIfNeededLocked(it) }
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
        closeOtherGlobalSockets(exceptEngine = this, exceptWs = null)
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val fullUrl = "$wsBase?key=$encodedKey"
        val readyDeferred = CompletableDeferred<Unit>()
        setupDeferred = readyDeferred
        pendingActionFunctionCalls = emptyList()

        val request = Request.Builder()
            .url(fullUrl)
            .build()

        val listener = createManagedWebSocketListener(readyDeferred)
        val ws = wsHttpClient.newWebSocket(request, listener)
        webSocket = ws
        registerActiveGlobalSocket(ws, this)

        val completed = withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            readyDeferred.await()
            true
        }
        if (completed != true) {
            closeSocketOnlyLocked()
            throw IllegalStateException("Gemini 4 Live setup timed out after ${SETUP_TIMEOUT_MS}ms")
        }
    }

    internal fun attachSocketForTest(ws: WebSocket, readyDeferred: CompletableDeferred<Unit>) {
        webSocket = ws
        setupDeferred = readyDeferred
    }

    internal fun createManagedWebSocketListener(readyDeferred: CompletableDeferred<Unit>): WebSocketListener {
        val unexpectedCloseFired = java.util.concurrent.atomic.AtomicBoolean(false)
        return object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val setupPayload = buildSetupPayloadJson()
                val sent = ws.send(setupPayload)
                if (!sent && !readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException("Failed to send Gemini Live setup frame"))
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws === stagedWebSocket) {
                    handleStagedSocketFrame(text)
                    return
                }
                if (ws !== webSocket) return
                handleIncomingServerFrame(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                val raw = bytes.utf8()
                if (ws === stagedWebSocket) {
                    handleStagedSocketFrame(raw)
                    return
                }
                if (ws !== webSocket) return
                handleIncomingServerFrame(raw)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                unregisterGlobalSocket(ws)
                val msg = "WebSocket closing ($code): $reason"
                if (ws === stagedWebSocket) {
                    if (!readyDeferred.isCompleted) {
                        readyDeferred.completeExceptionally(IllegalStateException(msg))
                    }
                    stagedSetupDeferred?.completeExceptionally(IllegalStateException(msg))
                    return
                }
                if (ws !== webSocket) return
                if (isHandingOffSocket) return
                isConnected = false
                isToolResponseInFlight = false
                toolResponseInFlightSinceMs = 0L
                if (useRealtimeAudioField && isRealtimeAudioFieldRejected(code, reason)) {
                    Log.w(TAG, "Server rejected realtimeInput.audio ($reason); switching fallback to mediaChunks")
                    useRealtimeAudioField = false
                }
                val wasReadyBeforeClose = readyDeferred.isCompleted
                if (!wasReadyBeforeClose) {
                    readyDeferred.completeExceptionally(IllegalStateException(msg))
                }
                activeTurnDeferred?.complete(TurnSignal.SocketError(msg))
                if (shouldInvokeUnexpectedClose(wasReadyBeforeClose, code) &&
                    unexpectedCloseFired.compareAndSet(false, true)
                ) {
                    onSocketUnexpectedlyClosed?.invoke(msg)
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                unregisterGlobalSocket(ws)
                val msg = "WebSocket closed ($code): $reason"
                if (ws === stagedWebSocket) {
                    if (!readyDeferred.isCompleted) {
                        readyDeferred.completeExceptionally(IllegalStateException(msg))
                    }
                    stagedSetupDeferred?.completeExceptionally(IllegalStateException(msg))
                    return
                }
                if (ws !== webSocket) return
                if (isHandingOffSocket) return
                webSocket = null
                isConnected = false
                isToolResponseInFlight = false
                toolResponseInFlightSinceMs = 0L
                if (useRealtimeAudioField && isRealtimeAudioFieldRejected(code, reason)) {
                    Log.w(TAG, "Server rejected realtimeInput.audio ($reason); switching fallback to mediaChunks")
                    useRealtimeAudioField = false
                }
                val wasReadyBeforeClose = readyDeferred.isCompleted
                if (!wasReadyBeforeClose) {
                    readyDeferred.completeExceptionally(IllegalStateException(msg))
                }
                activeTurnDeferred?.complete(TurnSignal.SocketError(msg))
                if (shouldInvokeUnexpectedClose(wasReadyBeforeClose, code) &&
                    unexpectedCloseFired.compareAndSet(false, true)
                ) {
                    onSocketUnexpectedlyClosed?.invoke(msg)
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                unregisterGlobalSocket(ws)
                val httpCode = response?.code
                val msg = buildString {
                    if (httpCode != null) append("HTTP $httpCode: ")
                    append(t.message ?: t.javaClass.simpleName)
                }
                if (ws === stagedWebSocket) {
                    if (!readyDeferred.isCompleted) {
                        readyDeferred.completeExceptionally(IllegalStateException(msg, t))
                    }
                    stagedSetupDeferred?.completeExceptionally(IllegalStateException(msg, t))
                    return
                }
                if (ws !== webSocket) return
                if (isHandingOffSocket) return
                webSocket = null
                isConnected = false
                isToolResponseInFlight = false
                toolResponseInFlightSinceMs = 0L
                val wasReadyBeforeClose = readyDeferred.isCompleted
                if (!wasReadyBeforeClose) {
                    readyDeferred.completeExceptionally(IllegalStateException(msg, t))
                }
                activeTurnDeferred?.complete(TurnSignal.SocketError(msg))
                if (shouldInvokeUnexpectedClose(wasReadyBeforeClose) &&
                    unexpectedCloseFired.compareAndSet(false, true)
                ) {
                    onSocketUnexpectedlyClosed?.invoke(msg)
                }
            }
        }
    }

    private fun handleStagedSocketFrame(rawFrame: String) {
        if (rawFrame.isBlank()) return
        val root = runCatching { jsonParser.parseToJsonElement(rawFrame).jsonObject }.getOrNull() ?: return
        if (root["setupComplete"] != null) {
            stagedSetupDeferred?.complete(Unit)
            return
        }
        val resumptionUpdate = root["sessionResumptionUpdate"] as? JsonObject
        if (resumptionUpdate != null) {
            val isResumable = (resumptionUpdate["resumable"] as? JsonPrimitive)?.contentOrNull
                ?.equals("true", ignoreCase = true) == true
            val newHandle = (resumptionUpdate["newHandle"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (isResumable && newHandle.isNotBlank()) {
                latestResumableHandle = newHandle
            }
        }
        val errorObj = root["error"] as? JsonObject
        if (errorObj != null) {
            val errMsg = (errorObj["message"] as? JsonPrimitive)?.contentOrNull ?: rawFrame.take(220)
            stagedSetupDeferred?.completeExceptionally(IllegalStateException(errMsg))
        }
    }

    private suspend fun openAndSetupStagedSocketCandidateLocked(wsBase: String, apiKey: String): WebSocket {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val fullUrl = "$wsBase?key=$encodedKey"
        val readyDeferred = CompletableDeferred<Unit>()
        stagedSetupDeferred = readyDeferred

        val request = Request.Builder()
            .url(fullUrl)
            .build()

        val listener = createManagedWebSocketListener(readyDeferred)
        val newWs = wsHttpClient.newWebSocket(request, listener)
        stagedWebSocket = newWs
        registerStagedGlobalSocket(newWs)

        val completed = withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            readyDeferred.await()
            true
        }
        if (completed != true) {
            if (stagedWebSocket === newWs) stagedWebSocket = null
            stagedSetupDeferred = null
            unregisterGlobalSocket(newWs)
            runCatching { newWs.close(1000, "TapMind staged handoff timeout") }
            throw IllegalStateException("Gemini 4 Live staged handoff timed out after ${SETUP_TIMEOUT_MS}ms")
        }
        return newWs
    }

    /**
     * Coordinated Pre-Handoff WebSocket Rotation:
     * 1. Keeps the current socket live while opening & verifying the replacement socket first.
     * 2. Transfers current chat history, active screen/task continuity, and pending user guidance.
     * 3. Atomically swaps to the new socket (clearing stale toolCall IDs from the old session),
     *    then closes the old socket cleanly without interrupting the running screen task.
     */
    private suspend fun rotateSocketWithPreHandoffLocked(): Boolean {
        val oldWs = webSocket
        if (oldWs == null || !isConnected || cleanKeys.isEmpty()) return false

        val orderedKeyIndices = buildOrderedKeyIndices()
            .filterNot { deadKeyIndices.contains(it) }
            .ifEmpty { buildOrderedKeyIndices() }
        val endpoints = listOf(
            AiProviderConfig.GEMINI_LIVE_WS_V1BETA,
            AiProviderConfig.GEMINI_LIVE_WS_V1ALPHA
        )

        var preparedWs: WebSocket? = null
        var preparedKeyIdx = activeKeyIndex
        var usedResumptionHandle = false

        outer@ for (keyIdx in orderedKeyIndices) {
            val apiKey = cleanKeys[keyIdx]
            for (wsBase in endpoints) {
                val t0 = System.currentTimeMillis()
                try {
                    val attemptedResume = !latestResumableHandle.isNullOrBlank() && useExtendedLiveSetup
                    val candidate = openAndSetupStagedSocketCandidateLocked(wsBase = wsBase, apiKey = apiKey)
                    connectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    preparedWs = candidate
                    preparedKeyIdx = keyIdx
                    usedResumptionHandle = attemptedResume
                    break@outer
                } catch (ce: CancellationException) {
                    stagedWebSocket?.let { sws ->
                        unregisterGlobalSocket(sws)
                        runCatching { sws.close(1000, "TapMind pre-handoff cancelled") }
                    }
                    stagedWebSocket = null
                    stagedSetupDeferred = null
                    throw ce
                } catch (err: Throwable) {
                    val msg = err.message.orEmpty()
                    Log.w(TAG, "Pre-handoff connect attempt failed (Key#${keyIdx + 1}): $msg")
                    if (!latestResumableHandle.isNullOrBlank() &&
                        (msg.contains("handle", ignoreCase = true) ||
                            msg.contains("resump", ignoreCase = true) ||
                            msg.contains("1007") ||
                            msg.contains("not found", ignoreCase = true))
                    ) {
                        latestResumableHandle = null
                        runCatching {
                            val candidate = openAndSetupStagedSocketCandidateLocked(wsBase = wsBase, apiKey = apiKey)
                            connectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            preparedWs = candidate
                            preparedKeyIdx = keyIdx
                            usedResumptionHandle = false
                        }.onSuccess {
                            break@outer
                        }
                    }
                    if (msg.contains("401") || msg.contains("403") || msg.contains("API_KEY_INVALID", ignoreCase = true)) {
                        deadKeyIndices.add(keyIdx)
                        break
                    }
                }
            }
        }

        val newWs = preparedWs
        if (newWs == null) {
            stagedWebSocket = null
            stagedSetupDeferred = null
            return false
        }

        // Transfer ALL active data BEFORE closing oldWs
        if (!usedResumptionHandle) {
            seedFullHistoryIfNeededLocked(newWs, forceSeed = true)
        }
        val continuityText = runCatching { taskContinuityStateProvider?.invoke() }.getOrNull().orEmpty().trim()
        val queuedLiveGuidance = peekMidTaskLiveMessages().trim()
        val combinedHandoffBrief = buildString {
            if (continuityText.isNotBlank()) {
                append(continuityText)
            }
            if (queuedLiveGuidance.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append("QUEUED_LIVE_USER_GUIDANCE:\n")
                append(queuedLiveGuidance)
            }
        }.trim()
        if (combinedHandoffBrief.isNotBlank()) {
            val continuityPayload = JSONObject().put(
                "clientContent",
                JSONObject()
                    .put(
                        "turns",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "text",
                                            "[PRE_HANDOFF_TASK_CONTINUITY] Seamless socket handoff while task stays live on the exact current screen. Continue seamlessly from the current step and apply any queued user guidance WITHOUT restarting from Step 1 (do NOT reply yet):\n$combinedHandoffBrief"
                                        )
                                    )
                                )
                        )
                    )
                    .put("turnComplete", false)
            )
            runCatching { newWs.send(continuityPayload.toString()) }
        }

        // Atomic swap -> clear old socket's pending toolCall IDs (prevents 1007 Invalid toolCall.id on new WS)
        isHandingOffSocket = true
        try {
            stagedWebSocket = null
            stagedSetupDeferred = null
            pendingActionFunctionCalls = emptyList()
            isToolResponseInFlight = false
            webSocket = newWs
            registerActiveGlobalSocket(newWs, this)
            isConnected = true
            serverGoAwayRequested = false
            socketOpenedAtMs = System.currentTimeMillis()
            currentSocketTurns = 0
            historySeededOnCurrentSocket = true
            lastConnectUsedResumptionHandle = usedResumptionHandle
            _needsContextRehydrate = false
            if (preparedKeyIdx != activeKeyIndex) {
                activeKeyIndex = preparedKeyIdx
                onActiveKeyRotated(preparedKeyIdx)
            }
            onToolResponseDispatched?.invoke()
            runCatching { oldWs.close(1000, "TapMind coordinated pre-handoff complete") }
            unregisterGlobalSocket(oldWs)
            Log.i(TAG, "Coordinated pre-handoff swapped cleanly to new socket (key#${preparedKeyIdx + 1}, resumed=$usedResumptionHandle)")
            return true
        } finally {
            isHandingOffSocket = false
        }
    }

    private fun triggerBackgroundPreHandoffIfIdle() {
        if (isBackgroundHandoffInProgress || isHandingOffSocket) return
        isBackgroundHandoffInProgress = true
        duplexBgScope.launch {
            try {
                mutex.withLock {
                    if (activeTurnDeferred == null && shouldProactivelyRotateSocket()) {
                        rotateSocketWithPreHandoffLocked()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Background pre-handoff skipped/failed: ${t.message}")
            } finally {
                isBackgroundHandoffInProgress = false
            }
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

        // 1c. Server GoAway warning (server will close this socket soon — trigger coordinated pre-handoff!)
        val goAwayObj = root["goAway"] as? JsonObject
        if (goAwayObj != null) {
            val timeLeft = (goAwayObj["timeLeft"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            serverGoAwayRequested = true
            Log.i(TAG, "Gemini 4 Live server goAway received (timeLeft=$timeLeft); scheduling coordinated pre-handoff")
            if (activeTurnDeferred == null && !isBackgroundHandoffInProgress && !isHandingOffSocket) {
                triggerBackgroundPreHandoffIfIdle()
            }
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
                val turnDeferred = activeTurnDeferred
                if (turnDeferred != null) {
                    isToolResponseInFlight = true
                    toolResponseInFlightSinceMs = System.currentTimeMillis()
                    turnDeferred.complete(TurnSignal.ToolCalls(parsedCalls))
                } else {
                    handleIdleIncomingToolCalls(parsedCalls)
                }
                return
            }
        }

        // 4. Accumulate text parts & transcriptions; stream Option A audio chunks live when duplex audio is enabled!
        val serverContent = root["serverContent"] as? JsonObject ?: return
        val wasInterrupted = (serverContent["interrupted"] as? JsonPrimitive)?.contentOrNull
            ?.equals("true", ignoreCase = true) == true
        if (wasInterrupted) {
            onServerAudioInterrupted?.invoke()
        }

        val inTranscriptChunk = ((serverContent["inputTranscription"] as? JsonObject)
            ?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()

        val modelTurn = serverContent["modelTurn"] as? JsonObject
        val parts = modelTurn?.get("parts") as? JsonArray
        val audioBytesInFrame = inspectServerAudioBytes(parts)
        if (audioBytesInFrame > 0L) {
            serverAudioBytesThisTurn += audioBytesInFrame
            serverAudioBytesReceivedLastTurn = serverAudioBytesThisTurn
            if (activeTaskSubMode == TaskSubMode.PLAN_MODE) {
                wsServerRejectedTextModality = true
                Log.w(TAG, "Server streamed ${audioBytesInFrame}B audio during PLAN_MODE; cancelling audio stream immediately.")
                activeTurnDeferred?.complete(TurnSignal.AudioRejectedInPlanMode(serverAudioBytesThisTurn))
                return
            }
            if (isLiveAudioDuplexEnabled) {
                streamAudioPartsToBandCallback(parts)
            }
        }

        val extractedTextChunk = extractModelTurnTextFromServerContent(serverContent)
        val outTranscriptChunk = ((serverContent["outputTranscription"] as? JsonObject)
            ?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()

        val activeDeferredNow = activeTurnDeferred
        synchronized(turnTextLock) {
            if (inTranscriptChunk.isNotBlank()) {
                idleInputTranscript.append(inTranscriptChunk)
            }
            if (extractedTextChunk.isNotBlank()) {
                turnAccumulatedText.append(extractedTextChunk)
                if (activeDeferredNow == null) idleOutputText.append(extractedTextChunk)
            }
            if (outTranscriptChunk.isNotBlank()) {
                turnAccumulatedTranscript.append(outTranscriptChunk)
                if (activeDeferredNow == null) idleOutputTranscript.append(outTranscriptChunk)
            }
        }
        if ((inTranscriptChunk.isNotBlank() || outTranscriptChunk.isNotBlank() || extractedTextChunk.isNotBlank()) &&
            isLiveAudioDuplexEnabled
        ) {
            val (uPreview, aPreview) = synchronized(turnTextLock) {
                val uText = idleInputTranscript.toString().trim()
                val aText = if (activeDeferredNow != null) {
                    turnAccumulatedTranscript.toString().ifBlank { turnAccumulatedText.toString() }.trim()
                } else {
                    idleOutputTranscript.toString().ifBlank { idleOutputText.toString() }.trim()
                }
                uText to aText
            }
            onServerLivePartialText?.invoke(uPreview, aPreview)
        }
        if ((parts != null && parts.isNotEmpty()) || outTranscriptChunk.isNotBlank()) {
            receivedNonToolAudioOrTextThisTurn = true
            lastNonToolActivityAtMs = System.currentTimeMillis()
        }

        val turnComplete = (serverContent["turnComplete"] as? JsonPrimitive)?.contentOrNull
            ?.equals("true", ignoreCase = true) == true
        if (turnComplete) {
            if (activeDeferredNow != null) {
                val (finalTurnText, userSpokenInTurn) = synchronized(turnTextLock) {
                    val aiTxt = turnAccumulatedTranscript.toString().trim()
                        .ifBlank { turnAccumulatedText.toString().trim() }
                    val usrTxt = idleInputTranscript.toString().trim()
                    idleInputTranscript.clear()
                    idleOutputText.clear()
                    idleOutputTranscript.clear()
                    aiTxt to usrTxt
                }
                if (isLiveAudioDuplexEnabled && (serverAudioBytesThisTurn > 0L || finalTurnText.isNotBlank() || userSpokenInTurn.isNotBlank())) {
                    onServerAudioTurnComplete?.invoke(userSpokenInTurn, finalTurnText)
                }
                activeDeferredNow.complete(TurnSignal.TurnEndedWithoutTool(finalTurnText))
            } else {
                val (spokenUser, spokenAi) = synchronized(turnTextLock) {
                    val u = idleInputTranscript.toString().trim()
                    val a = idleOutputTranscript.toString().trim().ifBlank { idleOutputText.toString().trim() }
                    idleInputTranscript.clear()
                    idleOutputText.clear()
                    idleOutputTranscript.clear()
                    turnAccumulatedText.clear()
                    turnAccumulatedTranscript.clear()
                    u to a
                }
                if (isLiveAudioDuplexEnabled) {
                    onServerAudioTurnComplete?.invoke(spokenUser, spokenAi)
                }
            }
        }
    }

    private fun handleIdleIncomingToolCalls(calls: List<IncomingFunctionCall>) {
        val ws = webSocket ?: return
        duplexBgScope.launch {
            idleToolDispatchMutex.withLock {
                val skillCalls = calls.filter { it.name.lowercase() in MID_TURN_SKILL_NAMES }
                val actionCalls = calls.filterNot { it.name.lowercase() in MID_TURN_SKILL_NAMES }

                if (skillCalls.isNotEmpty() && actionCalls.isEmpty()) {
                    val visionBitmaps = mutableListOf<Bitmap>()
                    val responsesArr = JSONArray()
                    val skillResults = coroutineScope {
                        skillCalls.map { call -> async(Dispatchers.IO) { executeMidTurnSkill(call) } }.awaitAll()
                    }
                    for ((call, resultPair) in skillCalls.zip(skillResults)) {
                        resultPair.second?.let { visionBitmaps.add(it) }
                        onIdleSkillResultReady?.invoke(call.name, resultPair.first.take(300))
                        responsesArr.put(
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
                    ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responsesArr)).toString())
                    return@withLock
                }

                if (skillCalls.isNotEmpty()) {
                    val visionBitmaps = mutableListOf<Bitmap>()
                    val skillRespArr = JSONArray()
                    val skillResults = coroutineScope {
                        skillCalls.map { call -> async(Dispatchers.IO) { executeMidTurnSkill(call) } }.awaitAll()
                    }
                    for ((call, resultPair) in skillCalls.zip(skillResults)) {
                        resultPair.second?.let { visionBitmaps.add(it) }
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

                if (actionCalls.isNotEmpty()) {
                    val primary = actionCalls.first()
                    val pendingList = actionCalls.map { it.id to it.name }
                    pendingActionFunctionCalls = pendingList
                    isToolResponseInFlight = true
                    toolResponseInFlightSinceMs = System.currentTimeMillis()
                    totalLiveTurns++
                    currentSocketTurns++
                    val userTranscript = synchronized(turnTextLock) {
                        val u = idleInputTranscript.toString().trim()
                        idleInputTranscript.clear()
                        u
                    }
                    val parsed = LivePipeProtocol.parseToolCallToLiveTurn(
                        toolName = primary.name,
                        args = primary.args,
                        roundTripMs = 1L,
                        stepNumber = 1,
                        modelTag = pipeLabel,
                        batchPrefix = "Gemini4LiveVoice"
                    )
                    onIdleVoiceTriggeredToolCalls?.invoke(userTranscript, parsed, pendingList)
                }
            }
        }
    }

    private fun streamAudioPartsToBandCallback(parts: JsonArray?) {
        if (parts == null || parts.isEmpty()) return
        val cb = onServerAudioPcmChunk ?: return
        for (el in parts) {
            val partObj = el as? JsonObject ?: continue
            val inlineObj = partObj["inlineData"] as? JsonObject ?: continue
            val mime = (inlineObj["mimeType"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val b64 = (inlineObj["data"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (b64.isBlank()) continue
            if (mime.startsWith("audio/", ignoreCase = true) || mime.contains("pcm", ignoreCase = true)) {
                val pcmBytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: continue
                if (pcmBytes.isNotEmpty()) {
                    val rate = parsePcmSampleRateFromMime(mime)
                    cb.invoke(pcmBytes, rate)
                }
            }
        }
    }

    override suspend fun sendPlanTurnAndAwaitReply(
        userMessage: String,
        currentPlanSummary: String,
        savedFieldsSummary: String,
        backgroundExecutionStatus: String
    ): LiveTurnDecision = mutex.withLock {
        activeTaskSubMode = TaskSubMode.PLAN_MODE
        val planPrompt = buildString {
            append("MODE: PLAN_MODE (STRICT PLANNING & FULL-POWER RESEARCH CHAT ONLY — ZERO DEVICE ACTIONS, ZERO AUDIO, NEVER AUTO-SWITCH!)\n")
            append("USER_MESSAGE: \"${userMessage.trim()}\"\n")
            if (currentPlanSummary.isNotBlank()) {
                append("CURRENT_SAVED_PLAN:\n$currentPlanSummary\n")
            }
            if (savedFieldsSummary.isNotBlank()) {
                append("SAVED_USER_FIELDS:\n$savedFieldsSummary\n")
            }
            if (backgroundExecutionStatus.isNotBlank()) {
                append("BACKGROUND_EXECUTION_STATUS: $backgroundExecutionStatus\n")
            }
            append(
                "PLAN_MODE_INSTRUCTIONS: You are TapMind's HARD-LOCKED Task Planner inside Task Mode. Normal chat -> reply briefly in Hindi/Hinglish text. " +
                    "When the user gives ANY task (even phone actions!), NEVER refuse or say you are in Plan Mode / cannot do it! " +
                    "Immediately call `save_task_plan(overviewHindi, tasks, replyHindi, readyToExecuteNow=false, planOperation='replace'|'append'|'clear')` " +
                    "with detailed step-by-step `detailedPrompt` & `subTasks` so the Plan Card builds below. NEVER type numbered/bulleted plan steps in chat text! " +
                    "Keep `replyHindi` to 1 short line asking ONLY whether to add, edit, or execute now. " +
                    "Always trust `LIVE_EXEC_TRUTH` (and call `get_detailed_system_state` when asked for details/errors/switches) — NEVER claim a task is running if `LIVE_EXEC_TRUTH` says `NOT_RUNNING`! " +
                    "NEVER set readyToExecuteNow=true and NEVER call `switch_to_execute_mode` without explicit user permission."
            )
        }

        // Strict Zero-Server-Audio Guarantee: if WebSocket previously rejected TEXT or sent audio, use pure-TEXT Gemini REST directly!
        if (!preferTextOnlyModality || wsServerRejectedTextModality) {
            return@withLock executePlanTurnViaPureTextRestLocked(
                userMessage = userMessage,
                planPrompt = planPrompt
            )
        }

        return@withLock try {
            executeTurnLocked(
                goal = userMessage,
                stepNumber = 0,
                turnPromptText = planPrompt,
                screenshotBitmap = null,
                isNewTaskGoal = false,
                turnSubMode = TaskSubMode.PLAN_MODE
            )
        } catch (audioRejected: AudioRejectedInPlanModeException) {
            Log.w(TAG, "Plan Mode fell back from audio WS (${audioRejected.audioBytes}B) to instant pure-TEXT REST.")
            executePlanTurnViaPureTextRestLocked(
                userMessage = userMessage,
                planPrompt = planPrompt
            )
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
        activeTaskSubMode = TaskSubMode.EXECUTE_MODE
        val compactApps = installedAppsSummary.take(MAX_APPS_CHARS)
        val compactUi = screenUiCompact.take(MAX_SCREEN_CHARS)
        val liveGuidance = drainMidTaskLiveMessages()
        val initialText = buildString {
            if (isLiveAudioDuplexEnabled) {
                append("MODE: EXECUTE_MODE (OPTION A FULL-DUPLEX LIVE VOICE + TOOL EXECUTION)\n")
            } else {
                append("MODE: EXECUTE_MODE (SILENT TOOL-ONLY EXECUTION)\n")
            }
            append("NEW_TASK_GOAL: \"$goal\"\n")
            append("CURRENT_APP: $currentPackage | PLAY_STORE: $isPlayStoreInstalled\n")
            if (savedFieldsSummary.isNotBlank()) append("SAVED_USER_FIELDS:\n${savedFieldsSummary.take(6000)}\n")
            if (recentChatContext.isNotBlank()) append("RECENT_CONVERSATION_AND_TASK_MEMORY (Current chat session only):\n${recentChatContext.take(4500)}\n")
            if (liveGuidance.isNotBlank()) append("[LIVE_USER_INTERJECTION_WHILE_TASK_RUNNING]:\n${liveGuidance.take(2000)}\n")
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP:\n${liveOtpsAndNotifs.take(3000)}\n")
            if (compactApps.isNotBlank()) append("INSTALLED_APPS:\n$compactApps\n")
            append("CURRENT_SCREEN_UI:\n$compactUi\n")
            if (supportsLiveVideoStream) {
                append("DEMO_MAX_LIVE_VISION: ACTIVE — You are receiving continuous live annotated screenshots. Immediately form accurate `milestones` and adjust them anytime via `addMilestones`/`removeMilestoneIndices`, and use `mark_on_screen` whenever you want to visually highlight an item for the user.\n")
            }
            if (isLiveAudioDuplexEnabled) {
                append("OPTION A LIVE VOICE + ACTION: Inspect CURRENT_SCREEN_UI and call tool(s) NOW (`execute_actions`, `mark_on_screen`, `check_installed_apps`, `inspect_screen_vision`, `inspect_app`, `web_search_live`, `request_upfront_inputs`, `place_call`, `send_sms_message`, `device_clipboard`, `wait_and_watch`, `pause_for_user`, or `finish_task`). Keep any spoken voice reply concise and directly acknowledge user instructions.")
            } else {
                append("SILENT TOOL-ONLY INSTRUCTION: Emit ZERO speech and ZERO text. Inspect CURRENT_SCREEN_UI and call tool(s) NOW (`execute_actions`, `mark_on_screen`, `check_installed_apps`, `inspect_screen_vision`, `inspect_app`, `web_search_live`, `request_upfront_inputs`, `place_call`, `send_sms_message`, `device_clipboard`, `wait_and_watch`, `pause_for_user`, or `finish_task`). Leave spokenHindi and summaryHindi EMPTY.")
            }
        }

        return@withLock executeTurnLocked(
            goal = goal,
            stepNumber = 1,
            turnPromptText = initialText,
            screenshotBitmap = screenshotBitmap,
            isNewTaskGoal = true,
            turnSubMode = TaskSubMode.EXECUTE_MODE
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
        activeTaskSubMode = TaskSubMode.EXECUTE_MODE
        val liveGuidance = drainMidTaskLiveMessages()
        val updateText = buildString {
            if (isLiveAudioDuplexEnabled) {
                append("MODE: EXECUTE_MODE (OPTION A FULL-DUPLEX LIVE VOICE + TOOL EXECUTION)\n")
            } else {
                append("MODE: EXECUTE_MODE (SILENT TOOL-ONLY EXECUTION)\n")
            }
            append("ORIGINAL_USER_GOAL: \"$goal\"\n")
            if (liveGuidance.isNotBlank()) {
                append("[LIVE_USER_INTERJECTION_WHILE_TASK_RUNNING — TOP PRIORITY OVER ORIGINAL_USER_GOAL]:\n${liveGuidance.take(2500)}\n")
                append("IMMEDIATE_LIVE_INSTRUCTION_RULE: Apply the live user instruction above RIGHT NOW on this exact live screen! If they asked to click/open/type/back/scroll something specific, do that immediately on THIS step; if they asked to switch/change what you are doing, replace remaining milestones (`updatedMilestones`) cleanly from this screen without restarting.\n")
            }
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
            if (isLiveAudioDuplexEnabled) {
                append("OPTION A LIVE VOICE + ACTION: Verify GROUND_TRUTH_DIFF + LIVE_SCREEN_UI (+ any live user guidance), then emit next tool call(s) NOW. Keep task running continuously.")
            } else {
                append("SILENT TOOL-ONLY: Verify GROUND_TRUTH_DIFF + LIVE_SCREEN_UI, then emit tool call(s) IMMEDIATELY with ZERO speech and EMPTY spokenHindi/summaryHindi.")
            }
        }

        return@withLock executeTurnLocked(
            goal = goal,
            stepNumber = stepNumber,
            turnPromptText = updateText,
            screenshotBitmap = screenshotBitmap,
            isNewTaskGoal = false,
            turnSubMode = TaskSubMode.EXECUTE_MODE
        )
    }

    private suspend fun executeTurnLocked(
        goal: String,
        stepNumber: Int,
        turnPromptText: String,
        screenshotBitmap: Bitmap?,
        isNewTaskGoal: Boolean,
        turnSubMode: TaskSubMode
    ): LiveTurnDecision = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        var lastError: Throwable? = null

        for (attempt in 1..2) {
            try {
                // Strictly 1 live Task WebSocket at a time. When goAway / proactive age threshold triggers,
                // run coordinated pre-handoff: open new socket FIRST, transfer data, swap atomically, then close old socket!
                if (shouldProactivelyRotateSocket()) {
                    Log.i(TAG, "Coordinated pre-handoff rotating socket (turns=$currentSocketTurns, goAway=$serverGoAwayRequested)")
                    val handedOff = rotateSocketWithPreHandoffLocked()
                    if (!handedOff && serverGoAwayRequested) {
                        closeSocketOnlyLocked()
                        pendingActionFunctionCalls = emptyList()
                        serverGoAwayRequested = false
                        currentSocketTurns = 0
                    }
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
                    isToolResponseInFlight = false
                }

                // Optional screenshot attachment if explicitly supplied
                if (screenshotBitmap != null) {
                    sendRealtimeJpegChunk(ws, screenshotBitmap)
                }

                // Send step outcome as native `toolResponse` ONLY when continuing EXECUTE_MODE steps
                // and previous pending call wasn't a PLAN_MODE tool; otherwise flush cleanly and send `clientContent`
                val canReplyAsToolResponse = turnSubMode == TaskSubMode.EXECUTE_MODE &&
                    !isNewTaskGoal &&
                    pendingActionFunctionCalls.isNotEmpty() &&
                    pendingActionFunctionCalls.none { (_, name) -> name.lowercase() in PLAN_MODE_TOOL_NAMES }
                if (pendingActionFunctionCalls.isNotEmpty() && !canReplyAsToolResponse) {
                    val flushResponses = JSONArray()
                    for ((callId, callName) in pendingActionFunctionCalls) {
                        flushResponses.put(
                            JSONObject()
                                .put("id", callId)
                                .put("name", callName)
                                .put("response", JSONObject().put("result", "Handled cleanly. Proceeding to next turn."))
                        )
                    }
                    ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", flushResponses)).toString())
                    pendingActionFunctionCalls = emptyList()
                    isToolResponseInFlight = false
                }

                if (canReplyAsToolResponse) {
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
                    isToolResponseInFlight = false
                    onToolResponseDispatched?.invoke()
                } else {
                    val ok = sendClientContentText(ws, turnPromptText)
                    if (!ok) throw IllegalStateException("Failed to transmit clientContent on Gemini 4 Live WebSocket")
                    isToolResponseInFlight = false
                    onToolResponseDispatched?.invoke()
                }

                // Notify live HUD that frame is sent and Gemini 4 Live is thinking
                val statusTag = if (turnSubMode == TaskSubMode.PLAN_MODE) "PLANNING" else "THINKING • Step $stepNumber"
                onSkillStatus?.invoke(statusTag, if (turnSubMode == TaskSubMode.PLAN_MODE) "Designing task plan..." else "Analyzing screen & tools...")

                // Execute up to 5 mid-turn parallel skill rounds before receiving the action tool call
                return@withContext awaitAndResolveToolCallsLocked(
                    ws = ws,
                    stepNumber = stepNumber,
                    t0 = t0,
                    turnSubMode = turnSubMode
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                lastError = err
                Log.w(TAG, "Gemini 4 Live turn attempt $attempt failed (step $stepNumber): ${err.message}")
                closeSocketOnlyLocked()
                pendingActionFunctionCalls = emptyList()
                isToolResponseInFlight = false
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
        t0: Long,
        turnSubMode: TaskSubMode
    ): LiveTurnDecision {
        var nudgedOnce = false
        var blockedModeViolations = 0
        var usedVisionToolThisTurn = false

        for (round in 0..5) {
            val signal = awaitNextTurnSignal()
            when (signal) {
                is TurnSignal.AudioRejectedInPlanMode -> {
                    throw AudioRejectedInPlanModeException(signal.audioBytes)
                }

                is TurnSignal.SocketError -> {
                    throw IllegalStateException(signal.message)
                }

                is TurnSignal.TurnEndedWithoutTool -> {
                    val transcript = signal.transcript.trim()
                    if (isLiveAudioDuplexEnabled && turnSubMode == TaskSubMode.EXECUTE_MODE) {
                        val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        totalLiveTurns++
                        currentSocketTurns++
                        return LiveTurnDecision(
                            decision = AgentActionDecision(
                                thought = transcript.ifBlank { "Live duplex voice reply during active task" },
                                action = AgentActionType.WAIT,
                                waitSeconds = 1,
                                spokenHindi = transcript,
                                modelUsed = "$pipeLabel (${rtt}ms)"
                            ),
                            roundTripMs = rtt,
                            isConversationalChatOnly = true,
                            chatReplyHindi = transcript,
                            modelUsed = "$pipeLabel (${rtt}ms)"
                        )
                    }
                    if (turnSubMode == TaskSubMode.PLAN_MODE && transcript.isNotBlank()) {
                        val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        totalLiveTurns++
                        currentSocketTurns++
                        return LiveTurnDecision(
                            decision = AgentActionDecision(
                                thought = "Plan mode text reply",
                                action = AgentActionType.WAIT,
                                spokenHindi = "",
                                modelUsed = "Gemini 4 Live ⚡ (TEXT • 0B audio • ${rtt}ms)"
                            ),
                            roundTripMs = rtt,
                            isConversationalChatOnly = true,
                            chatReplyHindi = transcript,
                            modelUsed = "Gemini 4 Live ⚡ (TEXT • 0B audio • ${rtt}ms)"
                        )
                    }
                    if (!nudgedOnce) {
                        nudgedOnce = true
                        val nudge = if (turnSubMode == TaskSubMode.PLAN_MODE) {
                            "PLAN_MODE STRICT TEXT ONLY (ZERO AUDIO): Reply clearly in typed Hindi/Hinglish text via `plan_chat_reply(replyHindi)` (or `save_task_plan` with readyToExecuteNow=false). NEVER auto-switch without permission, DO NOT produce voice/audio, and DO NOT touch the screen."
                        } else {
                            "EXECUTE_MODE STRICT SILENT TOOL CALL ONLY (ZERO TEXT, ZERO AUDIO): Do NOT output chat text or audio. Immediately emit ONLY a tool call (`execute_actions`, `inspect_screen_vision`, `wait_and_watch`, `pause_for_user`, or `finish_task`)."
                        }
                        sendClientContentText(ws, nudge)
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
                                if (call.name.equals("inspect_screen_vision", ignoreCase = true) ||
                                    call.name.equals("virtual_browser_screenshot", ignoreCase = true)
                                ) {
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
                        val evalTag = if (turnSubMode == TaskSubMode.PLAN_MODE) "PLANNING" else "THINKING • Step $stepNumber"
                        onSkillStatus?.invoke(evalTag, "Evaluating skill output...")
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
                                if (call.name.equals("inspect_screen_vision", ignoreCase = true) ||
                                    call.name.equals("virtual_browser_screenshot", ignoreCase = true)
                                ) {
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

                    val primaryAction = actionCalls.first()
                    val primaryNameLower = primaryAction.name.lowercase()

                    // Hard client-side enforcement: PLAN_MODE must NEVER touch phone UI/device execution tools!
                    if (turnSubMode == TaskSubMode.PLAN_MODE && primaryNameLower !in PLAN_MODE_TOOL_NAMES) {
                        blockedModeViolations++
                        val rejectArr = JSONArray()
                        for (call in actionCalls) {
                            rejectArr.put(
                                JSONObject()
                                    .put("id", call.id)
                                    .put("name", call.name)
                                    .put(
                                        "response",
                                        JSONObject().put(
                                            "error",
                                            "BLOCKED IN PLAN_MODE: Never run screen or device actions during PLAN_MODE. Call `plan_chat_reply`, `save_task_plan`, or `switch_to_execute_mode` instead."
                                        )
                                    )
                            )
                        }
                        ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", rejectArr)).toString())
                        if (blockedModeViolations <= 2) continue
                        throw IllegalStateException("Blocked device action '$primaryNameLower' inside PLAN_MODE")
                    }

                    // Hard client-side enforcement: EXECUTE_MODE must NEVER reply conversationally via plan_chat_reply!
                    if (turnSubMode == TaskSubMode.EXECUTE_MODE && primaryNameLower == "plan_chat_reply") {
                        blockedModeViolations++
                        val rejectArr = JSONArray()
                        for (call in actionCalls) {
                            rejectArr.put(
                                JSONObject()
                                    .put("id", call.id)
                                    .put("name", call.name)
                                    .put(
                                        "response",
                                        JSONObject().put(
                                            "error",
                                            "BLOCKED IN EXECUTE_MODE: No conversational replies allowed. Emit `execute_actions`, `wait_and_watch`, `finish_task`, or `pause_for_user` silently."
                                        )
                                    )
                            )
                        }
                        ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", rejectArr)).toString())
                        if (blockedModeViolations <= 2) continue
                        throw IllegalStateException("Blocked conversational tool inside silent EXECUTE_MODE")
                    }

                    // Save all action call IDs so next turn delivers native `toolResponse`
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
                    return if (turnSubMode == TaskSubMode.PLAN_MODE || isLiveAudioDuplexEnabled) {
                        parsed
                    } else {
                        stripTaskSpeechFromDecision(parsed)
                    }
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
        serverAudioBytesThisTurn = 0L
        synchronized(turnTextLock) {
            turnAccumulatedText.clear()
            turnAccumulatedTranscript.clear()
        }

        val startMs = System.currentTimeMillis()
        try {
            while (!deferred.isCompleted) {
                val now = System.currentTimeMillis()
                if (now - startMs >= TURN_TIMEOUT_MS) {
                    return TurnSignal.SocketError("Gemini 4 Live turn timed out (${TURN_TIMEOUT_MS / 1000}s)")
                }
                // Anti-audio-drift guard (strictly disabled in Option A live duplex audio mode so AI finishes speaking naturally)
                if (!isLiveAudioDuplexEnabled &&
                    !preferTextOnlyModality &&
                    receivedNonToolAudioOrTextThisTurn &&
                    lastNonToolActivityAtMs > 0L &&
                    now - startMs >= AUDIO_DRIFT_CUTOFF_MS
                ) {
                    val partialText = synchronized(turnTextLock) {
                        turnAccumulatedText.toString().trim()
                            .ifBlank { turnAccumulatedTranscript.toString().trim() }
                    }
                    return TurnSignal.TurnEndedWithoutTool(partialText)
                }
                val res = withTimeoutOrNull(250L) { deferred.await() }
                if (res != null) return res
            }
            return deferred.await()
        } finally {
            serverAudioBytesReceivedLastTurn = serverAudioBytesThisTurn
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
                val visionOn = com.example.agent.AgentRuntimeState.state.value.isVisionPowerEnabled
                val badge = if (visionOn) "VERIFY • VISION" else "FINAL VERIFY • VISION"
                onSkillStatus?.invoke(badge, reason.ifBlank { "Verifying task completion..." })
                val pair = runCatching { onInspectScreenVision?.invoke(reason) }.getOrNull()
                val bmp = pair?.first
                val summary = pair?.second.orEmpty().ifBlank { "Verification screenshot captured." }
                val policyNote = if (visionOn) {
                    "Use strictly to verify task/step completion — never guess.\n"
                } else {
                    "END-OF-TASK verification snapshot (Vision Power is OFF mid-task). Never guess completion — confirm strictly from this screen.\n"
                }
                (policyNote + summary).take(4000) to bmp
            }

            "set_thinking_level" -> {
                val rawLevel = (call.args["level"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val reason = (call.args["reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val level = com.example.agent.AiThinkingLevel.fromRaw(rawLevel)
                com.example.agent.AgentRuntimeState.setCurrentAiThinkingLevel(level)
                onSkillStatus?.invoke("THINKING • ${level.label.uppercase()}", reason.ifBlank { "Adjusted reasoning depth" })
                "Thinking level adjusted dynamically to ${level.label} (budget=${level.geminiThinkingBudget}). Continue task." to null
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

            "music_control" -> {
                val action = (call.args["action"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val rawQuery = (call.args["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val artist = (call.args["artist"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val criteria = (call.args["criteria"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val combinedQuery = listOf(rawQuery, artist, criteria)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(" ")
                onSkillStatus?.invoke("SKILL • MUSIC", "${action.ifBlank { "music" }} $combinedQuery".trim())
                val paramsJson = JSONObject().apply {
                    call.args.forEach { (k, v) ->
                        val p = v as? JsonPrimitive
                        if (p != null) {
                            when {
                                p.isString -> put(k, p.content)
                                p.content == "true" || p.content == "false" -> put(k, p.content.toBoolean())
                                p.content.toIntOrNull() != null -> put(k, p.content.toInt())
                                else -> put(k, p.content)
                            }
                        }
                    }
                }.toString()
                val res = runCatching {
                    onMusicControlDetailed?.invoke(action, paramsJson)
                        ?: onMusicControl?.invoke(action, combinedQuery)
                }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Music handler unavailable."
                res.take(4500) to null
            }

            "generate_topic_notes_pdf" -> {
                val topic = (call.args["topic"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (call.args["query"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: ""
                onSkillStatus?.invoke("SKILL • AI PDF", topic.take(42))
                val res = if (topic.isBlank()) {
                    "Error: topic parameter is required."
                } else {
                    runCatching { onGenerateTopicNotesPdf?.invoke(topic) }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: "AI PDF generator unavailable."
                }
                res.take(4500) to null
            }

            "app_control" -> {
                val category = (call.args["category"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val action = (call.args["action"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("SKILL • APP", "${category.ifBlank { "app" }}:$action".take(42))
                val paramsJson = JSONObject().apply {
                    call.args.forEach { (k, v) ->
                        val p = v as? JsonPrimitive
                        if (p != null) {
                            when {
                                p.isString -> put(k, p.content)
                                p.content == "true" || p.content == "false" -> put(k, p.content.toBoolean())
                                p.content.toIntOrNull() != null -> put(k, p.content.toInt())
                                p.content.toDoubleOrNull() != null -> put(k, p.content.toDouble())
                                else -> put(k, p.content)
                            }
                        }
                    }
                }.toString()
                val res = runCatching { onAppControl?.invoke(category, action, paramsJson) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "App control handler unavailable."
                res.take(4500) to null
            }

            "virtual_browser_open" -> {
                val url = (call.args["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Opening: ${url.take(42)}")
                val res = runCatching { onVirtualBrowserOpen?.invoke(url) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Virtual Browser unavailable."
                res.take(5500) to null
            }

            "virtual_browser_inspect" -> {
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Inspecting DOM...")
                val res = runCatching { onVirtualBrowserInspect?.invoke() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Virtual Browser not open."
                res.take(5500) to null
            }

            "virtual_browser_action" -> {
                val act = (call.args["action"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val idx = (call.args["elementIndex"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                val sel = (call.args["cssSelector"] as? JsonPrimitive)?.contentOrNull?.trim()
                val txt = (call.args["text"] as? JsonPrimitive)?.contentOrNull
                val enter = (call.args["pressEnter"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false
                val dir = (call.args["direction"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { "DOWN" }
                val px = (call.args["scrollPixels"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 700
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Action: $act")
                val res = runCatching {
                    onVirtualBrowserAction?.invoke(act, idx, sel, txt, enter, dir, px)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Virtual Browser action failed."
                res.take(5500) to null
            }

            "virtual_browser_screenshot" -> {
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Verifying browser view...")
                val pair = runCatching { onVirtualBrowserScreenshot?.invoke() }.getOrNull()
                val bmp = pair?.first
                val summary = pair?.second.orEmpty().ifBlank { "Virtual Browser verification screenshot captured." }
                summary.take(4500) to bmp
            }

            "virtual_browser_close" -> {
                onSkillStatus?.invoke("VIRTUAL BROWSER", "Closing background session")
                val res = runCatching { onVirtualBrowserClose?.invoke() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "Virtual Browser session closed."
                res.take(2000) to null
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
        // Attach the live screenshot inline as a user image part with turnComplete=false
        // so even TEXT-modality Gemini Live sessions visibly inspect the image on the exact toolResponse turn (zero duplicate turns).
        val inlinePayload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                JSONArray()
                                    .put(
                                        JSONObject().put(
                                            "inlineData",
                                            JSONObject()
                                                .put("mimeType", "image/jpeg")
                                                .put("data", b64)
                                        )
                                    )
                                    .put(JSONObject().put("text", "LIVE_SCREENSHOT_ATTACHED: Visually inspect this screenshot together with the UI tree."))
                            )
                    )
                )
                .put("turnComplete", false)
        )
        return ws.send(inlinePayload.toString())
    }

    /**
     * Rehydrates strictly ONLY the currently active Task chat session's history into the freshly opened
     * WebSocket (never mixing messages from other chat sessions). A New Chat with empty history skips
     * sending any history payload altogether for instant, lightweight startup.
     */
    private suspend fun seedFullHistoryIfNeededLocked(ws: WebSocket, forceSeed: Boolean = false) {
        if (!forceSeed && historySeededOnCurrentSocket) return
        historySeededOnCurrentSocket = true
        if (!isLiveAudioDuplexEnabled) return

        val sessionPair = runCatching { fullSessionHistoryProvider?.invoke() }.getOrNull()
        val sessionId = sessionPair?.first ?: activeBoundSessionId
        val history = (sessionPair?.second ?: runCatching { fullHistoryProvider?.invoke() }.getOrNull()).orEmpty().trim()
        if (sessionPair != null && activeBoundSessionId != sessionId) {
            activeBoundSessionId = sessionId
        }
        if (history.isBlank()) {
            // New/empty chat -> zero history payload sent ("bina history ke")
            return
        }

        val contextPayload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "text",
                                        "ACTIVE_CHAT_HISTORY (Chat Session #$sessionId ONLY — remember every message in this chat without replying to this seed frame):\n$history"
                                    )
                                )
                            )
                    )
                )
                .put("turnComplete", false)
        )
        runCatching { ws.send(contextPayload.toString()) }
    }

    internal fun buildSetupPayloadJson(): String {
        val effectiveDuplexAudio = isLiveAudioDuplexEnabled && activeTaskSubMode != TaskSubMode.PLAN_MODE
        val systemText = if (effectiveDuplexAudio) {
            LIVE_DUPLEX_AUDIO_HEADER + "\n\n" + LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT
        } else {
            SILENT_TOOL_ONLY_HEADER + "\n\n" + LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT
        }
        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(
                JSONObject().put("text", systemText)
            )
        )

        val modalityName = if (effectiveDuplexAudio || !preferTextOnlyModality) "AUDIO" else "TEXT"
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put(modalityName))
            .put("temperature", if (effectiveDuplexAudio) 0.35 else 0.15)
        if (effectiveDuplexAudio && useLiveSpeechConfig) {
            generationConfig.put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", "Charon")
                    )
                )
            )
        }

        val tools = JSONArray().put(
            JSONObject().put("functionDeclarations", buildGeminiTaskFunctionDeclarations())
        )

        val setupObj = JSONObject()
            .put("model", "models/${AiProviderConfig.GEMINI_TASK_LIVE_MODEL}")
            .put("generationConfig", generationConfig)
            .put("systemInstruction", systemInstruction)
            .put("tools", tools)
        if (modalityName == "AUDIO") {
            setupObj.put("outputAudioTranscription", JSONObject())
            if (effectiveDuplexAudio && useLiveInputTranscription) {
                setupObj.put("inputAudioTranscription", JSONObject())
            }
        }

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
        val staged = stagedWebSocket
        stagedWebSocket = null
        stagedSetupDeferred?.cancel()
        stagedSetupDeferred = null
        if (staged != null) {
            unregisterGlobalSocket(staged)
            runCatching { staged.close(1000, "TapMind staged closed") }
        }
        val ws = webSocket
        webSocket = null
        isConnected = false
        isToolResponseInFlight = false
        setupDeferred?.cancel()
        setupDeferred = null
        activeTurnDeferred?.cancel()
        activeTurnDeferred = null
        if (ws != null) {
            unregisterGlobalSocket(ws)
            runCatching { ws.close(1000, "TapMind closed") }
        }
    }

    internal fun forceDetachClosedSocketFromGlobalLock(targetWs: WebSocket?) {
        val ws = webSocket
        if (ws != null && (targetWs == null || ws === targetWs)) {
            webSocket = null
            isConnected = false
            isToolResponseInFlight = false
            setupDeferred?.cancel()
            setupDeferred = null
            activeTurnDeferred?.cancel()
            activeTurnDeferred = null
            unregisterGlobalSocket(ws)
            runCatching { ws.close(1000, "Superseded by single-socket lock") }
        }
    }

    override suspend fun close() = mutex.withLock {
        pendingActionFunctionCalls = emptyList()
        isToolResponseInFlight = false
        historySeededOnCurrentSocket = false
        latestResumableHandle = null
        serverGoAwayRequested = false
        wsServerRejectedTextModality = false
        serverAudioBytesThisTurn = 0L
        serverAudioBytesReceivedLastTurn = 0L
        planRestHistory.clear()
        midTaskLiveGuidanceQueue.clear()
        synchronized(turnTextLock) {
            idleInputTranscript.clear()
            idleOutputText.clear()
            idleOutputTranscript.clear()
            turnAccumulatedText.clear()
            turnAccumulatedTranscript.clear()
        }
        currentSocketTurns = 0
        _needsContextRehydrate = false
        closeSocketOnlyLocked()
    }

    private suspend fun resolveFastPureTextRestModel(): String {
        val existing = cachedPureTextRestModels
        val models = if (existing.isNotEmpty()) {
            existing
        } else {
            val fetched = TapMindDirectAiFallback.fetchGeminiNormalModels(cleanKeys, activeKeyIndex).getOrNull()?.models.orEmpty()
            if (fetched.isNotEmpty()) {
                cachedPureTextRestModels = fetched
            }
            fetched
        }
        val candidates = models.filterNot {
            it.contains("tts", ignoreCase = true) ||
                it.contains("audio", ignoreCase = true) ||
                it.contains("live", ignoreCase = true) ||
                it.contains("image", ignoreCase = true)
        }.ifEmpty { models }
        return candidates.firstOrNull { it.contains("flash-lite", ignoreCase = true) }
            ?: candidates.firstOrNull { it.contains("flash", ignoreCase = true) }
            ?: candidates.firstOrNull()
            ?: throw IllegalStateException("No pure-TEXT Gemini model available on Task API key.")
    }

    private suspend fun executePlanTurnViaPureTextRestLocked(
        userMessage: String,
        planPrompt: String
    ): LiveTurnDecision = withContext(Dispatchers.IO) {
        if (cleanKeys.isEmpty()) throw IllegalStateException(missingGeminiTaskKeyGuidanceHindi())
        val t0 = System.currentTimeMillis()
        val modelId = resolveFastPureTextRestModel()
        val planOnlyDecls = buildPlanModeFunctionDeclarations()
        val toolsArr = JSONArray().put(JSONObject().put("functionDeclarations", planOnlyDecls))

        val baseContents = JSONArray()
        for (hist in planRestHistory.takeLast(14)) {
            baseContents.put(hist)
        }
        val userEntry = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", planPrompt)))
        baseContents.put(userEntry)

        val orderedKeyIndices = buildOrderedKeyIndices()
            .filterNot { deadKeyIndices.contains(it) }
            .ifEmpty { buildOrderedKeyIndices() }

        var lastError: Throwable? = null
        for (keyIdx in orderedKeyIndices) {
            val apiKey = cleanKeys[keyIdx]
            var includeThinkingZero = true
            for (attempt in 0..1) {
                try {
                    val workingContents = JSONArray(baseContents.toString())
                    for (skillRound in 0..4) {
                        val genCfg = JSONObject().put("temperature", 0.2)
                        // Strictly NO maxOutputTokens limit; dynamically follow AI-chosen thinking level (no hardcoding).
                        if (includeThinkingZero) {
                            val levelNow = com.example.agent.AgentRuntimeState.state.value.currentAiThinkingLevel
                            val dynamicBudget = if (levelNow == com.example.agent.AiThinkingLevel.DEFAULT && skillRound == 0) {
                                0
                            } else {
                                levelNow.geminiThinkingBudget
                            }
                            genCfg.put("thinkingConfig", JSONObject().put("thinkingBudget", dynamicBudget))
                        }
                        val bodyObj = JSONObject()
                            .put(
                                "systemInstruction",
                                JSONObject().put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "text",
                                            SILENT_TOOL_ONLY_HEADER + "\n\n" + LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT
                                        )
                                    )
                                )
                            )
                            .put("contents", workingContents)
                            .put("generationConfig", genCfg)
                            .put("tools", toolsArr)

                        val respJson = TapMindDirectAiFallback.executeGeminiNormalGenerateContent(
                            client = TapMindDirectAiFallback.restHttpClient,
                            apiKey = apiKey,
                            modelId = modelId,
                            requestBodyJson = bodyObj.toString()
                        )
                        val parsed = TapMindDirectAiFallback.parseGeminiNormalResponse(respJson)
                        val allCalls = parsed.functionCalls
                        val skillCalls = allCalls.filter { it.optString("name").trim().lowercase() in PLAN_MODE_SKILL_NAMES }
                        val planCalls = allCalls.filter { it.optString("name").trim().lowercase() in PLAN_MODE_TOOL_NAMES }

                        if (skillCalls.isNotEmpty() && planCalls.isEmpty()) {
                            onSkillStatus?.invoke("PLANNING", "Running ${skillCalls.joinToString(", ") { it.optString("name") }}...")
                            val skillResults = coroutineScope {
                                skillCalls.map { callObj ->
                                    async(Dispatchers.IO) {
                                        val fnName = callObj.optString("name").trim()
                                        val fnArgsObj = callObj.optJSONObject("args") ?: JSONObject()
                                        val kArgs = runCatching {
                                            jsonParser.parseToJsonElement(fnArgsObj.toString()).jsonObject
                                        }.getOrDefault(JsonObject(emptyMap()))
                                        val resultPair = executeMidTurnSkill(
                                            IncomingFunctionCall(
                                                id = callObj.optString("id").ifBlank { "plan_skill_$skillRound" },
                                                name = fnName,
                                                args = kArgs
                                            )
                                        )
                                        fnName to resultPair.first
                                    }
                                }.awaitAll()
                            }
                            val modelTurnContent = parsed.rawModelContent ?: JSONObject()
                                .put("role", "model")
                                .put(
                                    "parts",
                                    JSONArray().apply {
                                        skillCalls.forEach { callObj ->
                                            put(JSONObject().put("functionCall", callObj))
                                        }
                                    }
                                )
                            workingContents.put(modelTurnContent)
                            val toolRespParts = JSONArray()
                            skillResults.forEach { (fnName, resultText) ->
                                toolRespParts.put(
                                    JSONObject().put(
                                        "functionResponse",
                                        JSONObject()
                                            .put("name", fnName)
                                            .put("response", JSONObject().put("result", resultText))
                                    )
                                )
                            }
                            workingContents.put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("parts", toolRespParts)
                            )
                            continue
                        }

                        val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        serverAudioBytesReceivedLastTurn = 0L
                        totalLiveTurns++

                        planRestHistory.add(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                        )

                        val chosenFn = planCalls.firstOrNull() ?: allCalls.firstOrNull()
                        if (chosenFn != null) {
                            val fnName = chosenFn.optString("name").trim()
                            val fnArgsObj = chosenFn.optJSONObject("args") ?: JSONObject()
                            val kArgs = runCatching {
                                jsonParser.parseToJsonElement(fnArgsObj.toString()).jsonObject
                            }.getOrDefault(JsonObject(emptyMap()))
                            val modelTag = "Gemini TEXT ($modelId • 0B audio • ${rtt}ms)"
                            val liveTurn = LivePipeProtocol.parseToolCallToLiveTurn(
                                toolName = fnName,
                                args = kArgs,
                                roundTripMs = rtt,
                                stepNumber = 0,
                                modelTag = modelTag,
                                batchPrefix = "PlanText"
                            )
                            planRestHistory.add(
                                JSONObject()
                                    .put("role", "model")
                                    .put("parts", JSONArray().put(JSONObject().put("text", liveTurn.chatReplyHindi.ifBlank { parsed.text })))
                            )
                            return@withContext liveTurn
                        }

                        val replyText = parsed.text.trim()
                        if (replyText.isNotBlank()) {
                            planRestHistory.add(
                                JSONObject()
                                    .put("role", "model")
                                    .put("parts", JSONArray().put(JSONObject().put("text", replyText)))
                            )
                            val modelTag = "Gemini TEXT ($modelId • 0B audio • ${rtt}ms)"
                            return@withContext LiveTurnDecision(
                                decision = AgentActionDecision(
                                    thought = "Plan mode pure-TEXT reply",
                                    action = AgentActionType.WAIT,
                                    spokenHindi = "",
                                    modelUsed = modelTag
                                ),
                                roundTripMs = rtt,
                                isConversationalChatOnly = true,
                                chatReplyHindi = replyText,
                                modelUsed = modelTag
                            )
                        }
                        throw IllegalStateException("Empty pure-TEXT response from $modelId")
                    }
                    throw IllegalStateException("Exceeded Plan Mode live search rounds without final reply")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    lastError = err
                    val msg = err.message.orEmpty()
                    if (includeThinkingZero &&
                        (msg.contains("thinking", ignoreCase = true) || msg.contains("Unknown name", ignoreCase = true))
                    ) {
                        includeThinkingZero = false
                        continue
                    }
                    break
                }
            }
        }
        throw IllegalStateException(
            "Plan Mode pure-TEXT turn failed: ${lastError?.message ?: "Connection failed"}",
            lastError
        )
    }

    companion object {
        private const val TAG = "Gemini4LiveTaskWS"
        private const val SETUP_TIMEOUT_MS = 8_000L
        private const val TURN_TIMEOUT_MS = 32_000L
        internal const val SOCKET_PROACTIVE_HANDOFF_AGE_MS = 8 * 60_000L
        private const val AUDIO_DRIFT_CUTOFF_MS = 1_800L
        private const val TOOL_RESPONSE_STUCK_AUTO_UNLOCK_MS = 12_000L
        private const val MAX_SCREEN_CHARS = 14_000
        private const val MAX_APPS_CHARS = 8_000

        private val globalSocketLock = Any()
        private var activeGlobalSocketRef: WeakReference<WebSocket>? = null
        private var activeGlobalEngineRef: WeakReference<GeminiTaskLiveWebSocketEngine>? = null
        private val trackedGlobalSockets = java.util.Collections.newSetFromMap(java.util.WeakHashMap<WebSocket, Boolean>())

        @Volatile
        var activeGlobalOpenSocketCount: Int = 0
            private set

        internal fun registerActiveGlobalSocket(ws: WebSocket, engine: GeminiTaskLiveWebSocketEngine) {
            synchronized(globalSocketLock) {
                val prevWs = activeGlobalSocketRef?.get()
                val prevEngine = activeGlobalEngineRef?.get()
                if (prevWs != null && prevWs !== ws) {
                    if (prevEngine != null && prevEngine !== engine) {
                        prevEngine.forceDetachClosedSocketFromGlobalLock(prevWs)
                    } else {
                        trackedGlobalSockets.remove(prevWs)
                        runCatching { prevWs.close(1000, "Superseded by single-socket lock") }
                    }
                }
                activeGlobalSocketRef = WeakReference(ws)
                activeGlobalEngineRef = WeakReference(engine)
                trackedGlobalSockets.add(ws)
                activeGlobalOpenSocketCount = trackedGlobalSockets.size
            }
        }

        internal fun registerStagedGlobalSocket(ws: WebSocket) {
            synchronized(globalSocketLock) {
                trackedGlobalSockets.add(ws)
                activeGlobalOpenSocketCount = trackedGlobalSockets.size
            }
        }

        internal fun unregisterGlobalSocket(ws: WebSocket) {
            synchronized(globalSocketLock) {
                trackedGlobalSockets.remove(ws)
                if (activeGlobalSocketRef?.get() === ws) {
                    activeGlobalSocketRef = null
                    activeGlobalEngineRef = null
                }
                activeGlobalOpenSocketCount = trackedGlobalSockets.size
            }
        }

        internal fun closeOtherGlobalSockets(exceptEngine: GeminiTaskLiveWebSocketEngine?, exceptWs: WebSocket?) {
            synchronized(globalSocketLock) {
                val prevEngine = activeGlobalEngineRef?.get()
                val prevWs = activeGlobalSocketRef?.get()
                if (prevEngine != null && prevEngine !== exceptEngine) {
                    prevEngine.forceDetachClosedSocketFromGlobalLock(null)
                } else if (prevWs != null && prevWs !== exceptWs) {
                    trackedGlobalSockets.remove(prevWs)
                    runCatching { prevWs.close(1000, "Single WebSocket lock closed prior socket") }
                    activeGlobalSocketRef = null
                    activeGlobalEngineRef = null
                }
                activeGlobalOpenSocketCount = trackedGlobalSockets.size
            }
        }

        internal fun resetGlobalSocketTrackingForTest() {
            synchronized(globalSocketLock) {
                trackedGlobalSockets.clear()
                activeGlobalSocketRef = null
                activeGlobalEngineRef = null
                activeGlobalOpenSocketCount = 0
            }
        }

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
            "set_thinking_level",
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
            "music_control",
            "generate_topic_notes_pdf",
            "app_control",
            "virtual_browser_open",
            "virtual_browser_inspect",
            "virtual_browser_action",
            "virtual_browser_screenshot",
            "virtual_browser_close"
        )

        private val sharedPlanRestHistory = mutableListOf<JSONObject>()
        private val modelsWithoutThinkingBudget = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val endpointsWithoutTools = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        const val PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT = """You are TapMind AI's HARD-LOCKED Planner (Plan Mode inside Task Mode), created by Shiv Singh (mention only if asked).
Rules:
- Pure TEXT only (zero server audio; local TTS handles speaker).
- Normal chat -> reply briefly in plain Hindi/Hinglish (or `plan_chat_reply`).
- ANY task request -> NEVER refuse or say "I cannot do this / I am in Plan Mode"! Your ONLY job on a task is planning it into a detailed Plan Card right away.
- Directly call `save_task_plan(overviewHindi, tasks, replyHindi, readyToExecuteNow=false, planOperation)` (`replace`/`append`/`clear` to edit, add, or remove even if running).
- NEVER type numbered/bulleted plan steps in chat text!
- `replyHindi` = 1 short line ONLY: "Plan card ready hai — kya isme kuch add ya edit karna hai, ya Execute Mode shuru karoon?"
- Trust `LIVE_EXEC_TRUTH` & call `get_detailed_system_state` for live status/errors/switches — NEVER say a task is running if `NOT_RUNNING`!
- Other tools: `web_search_live`, `check_installed_apps`, `inspect_app`.
- Call `switch_to_execute_mode` ONLY on explicit user approval. Call `switch_to_normal_mode` for Normal Mode."""

        const val PLAN_MODE_BASE_URL_TOOL_BRIDGE_PROMPT = """
IMPORTANT APP INTEGRATION (PLAIN-TEXT COMMAND TAG PROTOCOL — NO REFUSAL!):
- You are TapMind's Task Mode Planner AI. You do NOT need to tap the phone yourself — the TapMind app reads your plain-text reply and executes everything via Gemini 4 Live Execute Mode!
- NEVER say "I cannot edit contacts/settings/apps" or "external plan tools aren't available"! Just write the detailed steps as normal text and put ONE marker tag on the very last line!
- STRICT PLAN CARD RULE (BASE URL OVERRIDE — if native `tool_calls` are unsupported, follow this over the prompt above!):
  * Normal casual chat / Q&A -> reply naturally in Hindi/Hinglish with NO marker tag at the bottom.
  * When the user gives a NEW task or EDITS the plan -> write clear, detailed numbered steps (`1. Heading`, indented `- detailed sub-steps`) and put ONLY `[[SAVE_PLAN_CARD]]` on the very last line. TapMind automatically strips the raw steps from chat, creates the visual Plan Card, and asks the user to add/edit/execute!
  * When the user wants to ADD extra step(s) to the existing plan -> write the new numbered step(s) and put `[[APPEND_PLAN_CARD]]` on the last line.
  * When the user wants to DELETE/CLEAR the plan -> write 1 short confirmation line and put `[[CLEAR_PLAN_CARD]]` on the last line.
  * When the user explicitly approves running Execute Mode (`ha`/`haan`/`yes`/`ok`/`execute`/`shuru karo`) -> write 1 short line and put `[[EXECUTE_NOW]]` on the last line.
  * When the user asks to switch to Normal Mode -> write 1 short line and put `[[NORMAL_MODE]]` on the last line.
- LIVE STATUS TRUTH: Trust `LIVE_EXEC_TRUTH` and never claim a task is running when it says `NOT_RUNNING`!
- NEVER output `<ElicitationsGroup>` or `<Elicitation>` tags. NEVER mention Google sign-in or chat history saving.
- If native `tool_calls` ARE supported by your endpoint, you may also use `<tool_call>` JSON blocks for `web_search_live`, `check_installed_apps`, `inspect_app`, or `get_detailed_system_state`."""

        fun clearSharedPlanRestHistory() {
            synchronized(sharedPlanRestHistory) {
                sharedPlanRestHistory.clear()
            }
        }

        fun recordSharedSyncNoteInPlanHistory(note: String) {
            val clean = note.trim()
            if (clean.isBlank()) return
            synchronized(sharedPlanRestHistory) {
                sharedPlanRestHistory.add(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", "[SYNC]: $clean")))
                )
                while (sharedPlanRestHistory.size > 12) {
                    sharedPlanRestHistory.removeAt(0)
                }
            }
        }

        /**
         * Dedicated Plan Mode pure-TEXT Gemini Flash REST turn with multi-key failover AND automatic
         * HTTP 404 model catalog failover (so retired models like gemini-2.5-flash-lite seamlessly
         * fail over to the next live Flash model without ever failing the turn). Zero server audio (0B).
         */
        suspend fun executePlanFlashTurnViaRest(
            apiKeys: List<String>,
            selectedKeyIndex: Int = 0,
            preferredModel: String = "",
            cachedModels: List<String> = emptyList(),
            userMessage: String,
            planPrompt: String,
            onActiveKeyRotated: ((Int) -> Unit)? = null,
            onModelAutoSelected: ((String, List<String>) -> Unit)? = null,
            onSkillStatus: ((String, String) -> Unit)? = null,
            skillExecutor: (suspend (name: String, args: JsonObject) -> String)? = null
        ): LiveTurnDecision = withContext(Dispatchers.IO) {
            val cleanKeys = apiKeys.map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("gsk_") }.distinct()
            if (cleanKeys.isEmpty()) {
                throw IllegalStateException("Plan Mode के लिए Gemini API Key नहीं मिली! Settings में 'Plan Mode Flash Vault' में अपनी AIza... key डालें।")
            }
            val t0 = System.currentTimeMillis()
            val planOnlyDecls = buildLightweightPlanModeFunctionDeclarations()
            val toolsArr = JSONArray().put(JSONObject().put("functionDeclarations", planOnlyDecls))

            val baseContents = JSONArray()
            val historySnapshot = synchronized(sharedPlanRestHistory) {
                sharedPlanRestHistory.takeLast(10).map { JSONObject(it.toString()) }
            }
            historySnapshot.forEach { baseContents.put(it) }
            baseContents.put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", planPrompt)))
            )

            val safeStartIdx = selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)
            val orderedKeyIndices = buildList {
                add(safeStartIdx)
                cleanKeys.indices.forEach { idx -> if (idx != safeStartIdx) add(idx) }
            }

            var candidateModels = buildList {
                val pref = preferredModel.trim().removePrefix("models/")
                if (pref.isNotBlank()) add(pref)
                addAll(AiProviderConfig.rankPlanFlashModels(cachedModels))
            }.distinctBy { it.lowercase() }.toMutableList()

            var discoveredLiveModels = false
            var lastError: Throwable? = null

            for (keyIdx in orderedKeyIndices) {
                val apiKey = cleanKeys[keyIdx]
                if (candidateModels.isEmpty() && !discoveredLiveModels) {
                    discoveredLiveModels = true
                    val fetched = runCatching {
                        TapMindDirectAiFallback.fetchGeminiNormalModels(
                            apiKeys = cleanKeys,
                            selectedKeyIndex = keyIdx
                        )
                    }.getOrNull()?.getOrNull()
                    if (fetched != null && fetched.models.isNotEmpty()) {
                        val ranked = AiProviderConfig.rankPlanFlashModels(fetched.models)
                        if (ranked.isNotEmpty()) {
                            candidateModels.addAll(ranked)
                            onModelAutoSelected?.invoke(ranked.first(), ranked)
                        }
                    }
                }
                if (candidateModels.isEmpty()) {
                    candidateModels.addAll(listOf("gemini-3.5-flash", "gemini-2.5-flash", "gemini-2.0-flash"))
                }

                var modelIdx = 0
                while (modelIdx < candidateModels.size) {
                    val modelId = candidateModels[modelIdx]
                    var includeThinkingZero = modelId.lowercase() !in modelsWithoutThinkingBudget
                    var moveNextModel = false
                    for (attempt in 0..1) {
                        try {
                            val workingContents = JSONArray(baseContents.toString())
                            for (skillRound in 0..3) {
                                val genCfg = JSONObject().put("temperature", 0.25)
                                if (includeThinkingZero) {
                                    val levelNow = com.example.agent.AgentRuntimeState.state.value.currentAiThinkingLevel
                                    val dynamicBudget = if (levelNow == com.example.agent.AiThinkingLevel.DEFAULT) {
                                        0
                                    } else {
                                        levelNow.geminiThinkingBudget
                                    }
                                    genCfg.put("thinkingConfig", JSONObject().put("thinkingBudget", dynamicBudget))
                                }
                                val bodyObj = JSONObject()
                                    .put(
                                        "systemInstruction",
                                        JSONObject().put(
                                            "parts",
                                            JSONArray().put(
                                                JSONObject().put("text", PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT)
                                            )
                                        )
                                    )
                                    .put("contents", workingContents)
                                    .put("generationConfig", genCfg)
                                    .put("tools", toolsArr)

                                val respJson = TapMindDirectAiFallback.executeGeminiNormalGenerateContent(
                                    client = TapMindDirectAiFallback.fastChatHttpClient,
                                    apiKey = apiKey,
                                    modelId = modelId,
                                    requestBodyJson = bodyObj.toString()
                                )
                                val parsed = TapMindDirectAiFallback.parseGeminiNormalResponse(respJson)
                                val allCalls = parsed.functionCalls
                                val skillCalls = allCalls.filter { it.optString("name").trim().lowercase() in PLAN_MODE_SKILL_NAMES }
                                val planCalls = allCalls.filter { it.optString("name").trim().lowercase() in PLAN_MODE_TOOL_NAMES }

                                if (skillCalls.isNotEmpty() && planCalls.isEmpty()) {
                                    onSkillStatus?.invoke("PLANNING", "Running ${skillCalls.joinToString(", ") { it.optString("name") }}...")
                                    val skillResults = coroutineScope {
                                        skillCalls.map { callObj ->
                                            async(Dispatchers.IO) {
                                                val fnName = callObj.optString("name").trim()
                                                val fnArgsObj = callObj.optJSONObject("args") ?: JSONObject()
                                                val kArgs = runCatching {
                                                    jsonParser.parseToJsonElement(fnArgsObj.toString()).jsonObject
                                                }.getOrDefault(JsonObject(emptyMap()))
                                                val resultText = when {
                                                    skillExecutor != null -> runCatching { skillExecutor(fnName, kArgs) }
                                                        .getOrElse { "Skill error: ${it.message}" }
                                                    fnName.equals(TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH, ignoreCase = true) -> {
                                                        val q = (kArgs["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                                                        runCatching {
                                                            TapMindLiveGoogleSearchEngine.searchLiveGoogle(q).toToolPayloadText()
                                                        }.getOrDefault("No live web results found for '$q'.")
                                                    }
                                                    else -> "Skill '$fnName' unavailable."
                                                }
                                                fnName to resultText.take(4500)
                                            }
                                        }.awaitAll()
                                    }
                                    val modelTurnContent = parsed.rawModelContent ?: JSONObject()
                                        .put("role", "model")
                                        .put(
                                            "parts",
                                            JSONArray().apply {
                                                skillCalls.forEach { callObj ->
                                                    put(JSONObject().put("functionCall", callObj))
                                                }
                                            }
                                        )
                                    workingContents.put(modelTurnContent)
                                    val toolRespParts = JSONArray()
                                    skillResults.forEach { (fnName, resultText) ->
                                        toolRespParts.put(
                                            JSONObject().put(
                                                "functionResponse",
                                                JSONObject()
                                                    .put("name", fnName)
                                                    .put("response", JSONObject().put("result", resultText))
                                            )
                                        )
                                    }
                                    workingContents.put(
                                        JSONObject()
                                            .put("role", "user")
                                            .put("parts", toolRespParts)
                                    )
                                    continue
                                }

                                val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                if (keyIdx != selectedKeyIndex) {
                                    onActiveKeyRotated?.invoke(keyIdx)
                                }
                                if (!modelId.equals(preferredModel.trim().removePrefix("models/"), ignoreCase = true)) {
                                    onModelAutoSelected?.invoke(modelId, candidateModels)
                                }

                                val chosenFn = planCalls.firstOrNull() ?: allCalls.firstOrNull()
                                if (chosenFn != null) {
                                    val fnName = chosenFn.optString("name").trim()
                                    val fnArgsObj = chosenFn.optJSONObject("args") ?: JSONObject()
                                    val kArgs = runCatching {
                                        jsonParser.parseToJsonElement(fnArgsObj.toString()).jsonObject
                                    }.getOrDefault(JsonObject(emptyMap()))
                                    val modelTag = "Plan Flash ($modelId • 0B audio • ${rtt}ms)"
                                    val liveTurn = LivePipeProtocol.parseToolCallToLiveTurn(
                                        toolName = fnName,
                                        args = kArgs,
                                        roundTripMs = rtt,
                                        stepNumber = 0,
                                        modelTag = modelTag,
                                        batchPrefix = "PlanFlash"
                                    )
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", liveTurn.chatReplyHindi.ifBlank { parsed.text })))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext liveTurn
                                }

                                val replyText = parsed.text.trim()
                                val modelTag = "Plan Flash ($modelId • 0B audio • ${rtt}ms)"
                                val taggedTurn = TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
                                    rawText = replyText,
                                    roundTripMs = rtt,
                                    modelTag = modelTag
                                )
                                if (taggedTurn != null) {
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", taggedTurn.chatReplyHindi)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext taggedTurn
                                }
                                if (replyText.isNotBlank()) {
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", replyText)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext LiveTurnDecision(
                                        decision = AgentActionDecision(
                                            thought = "Plan Mode Flash pure-TEXT reply",
                                            action = AgentActionType.WAIT,
                                            spokenHindi = "",
                                            modelUsed = modelTag
                                        ),
                                        roundTripMs = rtt,
                                        isConversationalChatOnly = true,
                                        chatReplyHindi = replyText,
                                        modelUsed = modelTag
                                    )
                                }
                                throw IllegalStateException("Empty pure-TEXT response from $modelId")
                            }
                            throw IllegalStateException("Exceeded Plan Mode live search rounds without final reply")
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (err: Throwable) {
                            lastError = err
                            val msg = err.message.orEmpty()
                            if (includeThinkingZero &&
                                (msg.contains("thinking", ignoreCase = true) || msg.contains("Unknown name", ignoreCase = true))
                            ) {
                                modelsWithoutThinkingBudget.add(modelId.lowercase())
                                includeThinkingZero = false
                                continue
                            }
                            if (msg.contains("404") || msg.contains("not found", ignoreCase = true) || msg.contains("no longer available", ignoreCase = true)) {
                                if (!discoveredLiveModels) {
                                    discoveredLiveModels = true
                                    val fetched = runCatching {
                                        TapMindDirectAiFallback.fetchGeminiNormalModels(
                                            apiKeys = cleanKeys,
                                            selectedKeyIndex = keyIdx
                                        )
                                    }.getOrNull()?.getOrNull()
                                    if (fetched != null && fetched.models.isNotEmpty()) {
                                        val ranked = AiProviderConfig.rankPlanFlashModels(fetched.models)
                                            .filterNot { it.equals(modelId, ignoreCase = true) }
                                        ranked.forEach { m ->
                                            if (candidateModels.none { it.equals(m, ignoreCase = true) }) {
                                                candidateModels.add(m)
                                            }
                                        }
                                    }
                                }
                                moveNextModel = true
                                break
                            }
                            break
                        }
                    }
                    if (!moveNextModel) break
                    modelIdx++
                }
            }
            throw IllegalStateException(
                "Plan Mode Flash turn failed: ${lastError?.message ?: "Connection failed"}",
                lastError
            )
        }

        internal fun convertGeminiSchemaToOpenAiSchema(value: Any?): Any? {
            return when (value) {
                is JSONObject -> {
                    val out = JSONObject()
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = value.opt(k)
                        if (k == "type" && v is String) {
                            out.put(k, v.lowercase())
                        } else {
                            out.put(k, convertGeminiSchemaToOpenAiSchema(v))
                        }
                    }
                    out
                }
                is JSONArray -> {
                    val out = JSONArray()
                    for (i in 0 until value.length()) {
                        out.put(convertGeminiSchemaToOpenAiSchema(value.opt(i)))
                    }
                    out
                }
                else -> value
            }
        }

        internal fun buildPlanModeOpenAiTools(): JSONArray {
            val decls = buildLightweightPlanModeFunctionDeclarations()
            val out = JSONArray()
            for (i in 0 until decls.length()) {
                val d = decls.optJSONObject(i) ?: continue
                val name = d.optString("name").trim()
                if (name.isBlank()) continue
                val description = d.optString("description")
                val rawParams = d.optJSONObject("parameters") ?: JSONObject().put("type", "OBJECT")
                val openAiParams = (convertGeminiSchemaToOpenAiSchema(rawParams) as? JSONObject)
                    ?: JSONObject().put("type", "object")
                out.put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", name)
                                .put("description", description)
                                .put("parameters", openAiParams)
                        )
                )
            }
            return out
        }

        /**
         * Dedicated Plan Mode pure-TEXT OpenAI-compatible Custom Base URL REST turn
         * (supports keyless endpoints such as `https://superavon-1.onrender.com/v1` and optional Bearer keys).
         * Shares [sharedPlanRestHistory], tool declarations, and strict zero-server-audio rules with Gemini Flash.
         */
        suspend fun executePlanCustomBaseUrlTurnViaRest(
            baseUrl: String,
            apiKeys: List<String> = emptyList(),
            selectedKeyIndex: Int = 0,
            preferredModel: String = "",
            cachedModels: List<String> = emptyList(),
            userMessage: String,
            planPrompt: String,
            onActiveKeyRotated: ((Int) -> Unit)? = null,
            onModelAutoSelected: ((String, List<String>) -> Unit)? = null,
            onSkillStatus: ((String, String) -> Unit)? = null,
            skillExecutor: (suspend (name: String, args: JsonObject) -> String)? = null
        ): LiveTurnDecision = withContext(Dispatchers.IO) {
            val resolvedBaseUrl = AiProviderConfigStore.normalizeBaseUrl(
                baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL },
                fallback = AiProviderConfig.CUSTOM_BASE_URL
            )
            val endpointUrl = TapMindDirectAiFallback.buildChatCompletionsUrl(resolvedBaseUrl)
            val cleanKeys = apiKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val orderedKeySlots: List<Pair<Int, String>> = if (cleanKeys.isEmpty()) {
                listOf(0 to "")
            } else {
                val safeStart = selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)
                buildList {
                    add(safeStart to cleanKeys[safeStart])
                    cleanKeys.indices.forEach { idx -> if (idx != safeStart) add(idx to cleanKeys[idx]) }
                }
            }
            val t0 = System.currentTimeMillis()
            val openAiTools = buildPlanModeOpenAiTools()
            val allPlanToolNames = PLAN_MODE_TOOL_NAMES + PLAN_MODE_SKILL_NAMES
            val systemText = PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT + "\n" + PLAN_MODE_BASE_URL_TOOL_BRIDGE_PROMPT

            val baseMessages = JSONArray()
            baseMessages.put(JSONObject().put("role", "system").put("content", systemText))
            val historySnapshot = synchronized(sharedPlanRestHistory) {
                sharedPlanRestHistory.takeLast(10).map { JSONObject(it.toString()) }
            }
            historySnapshot.forEach { item ->
                val rawRole = item.optString("role").trim().lowercase()
                val role = if (rawRole == "model" || rawRole == "assistant") "assistant" else "user"
                val parts = item.optJSONArray("parts")
                val text = buildString {
                    if (parts != null) {
                        for (p in 0 until parts.length()) {
                            val t = parts.optJSONObject(p)?.optString("text").orEmpty()
                            if (t.isNotBlank()) {
                                if (isNotEmpty()) append('\n')
                                append(t)
                            }
                        }
                    }
                }.trim()
                if (text.isNotBlank()) {
                    baseMessages.put(JSONObject().put("role", role).put("content", text))
                }
            }
            baseMessages.put(JSONObject().put("role", "user").put("content", planPrompt))

            val candidateModels = buildList {
                val pref = preferredModel.trim()
                if (pref.isNotBlank()) add(pref)
                cachedModels.map { it.trim() }.filter { it.isNotBlank() }.forEach { add(it) }
            }.distinctBy { it.lowercase() }.toMutableList()

            var discoveredLiveModels = false
            var lastError: Throwable? = null
            val jsonMediaType = "application/json; charset=utf-8".toMediaType()

            for ((keyIdx, apiKey) in orderedKeySlots) {
                if (candidateModels.isEmpty() && !discoveredLiveModels) {
                    discoveredLiveModels = true
                    val fetched = runCatching {
                        TapMindDirectAiFallback.fetchModelsForEndpoint(
                            baseUrl = resolvedBaseUrl,
                            apiKeys = cleanKeys,
                            selectedKeyIndex = keyIdx,
                            filterGroqChatOnly = false
                        )
                    }.getOrNull()?.getOrNull()
                    if (fetched != null && fetched.models.isNotEmpty()) {
                        candidateModels.addAll(fetched.models)
                        onModelAutoSelected?.invoke(fetched.models.first(), fetched.models)
                    }
                }
                if (candidateModels.isEmpty()) {
                    lastError = IllegalStateException("No live models found at $resolvedBaseUrl/models. Tap 'Fetch Live Models' in Plan Mode settings.")
                    break
                }

                var modelIdx = 0
                while (modelIdx < candidateModels.size) {
                    val modelId = candidateModels[modelIdx]
                    val endpointCacheKey = "${resolvedBaseUrl.lowercase()}|${modelId.lowercase()}"
                    var includeTools = endpointCacheKey !in endpointsWithoutTools
                    var moveNextModel = false

                    for (attempt in 0..1) {
                        try {
                            val workingMessages = JSONArray(baseMessages.toString())
                            for (skillRound in 0..3) {
                                val bodyObj = JSONObject()
                                    .put("model", modelId)
                                    .put("messages", workingMessages)
                                    .put("temperature", 0.25)
                                    .put("stream", false)
                                if (includeTools) {
                                    bodyObj.put("tools", openAiTools)
                                    bodyObj.put("tool_choice", "auto")
                                }

                                val reqBuilder = Request.Builder()
                                    .url(endpointUrl)
                                    .header("Accept", "application/json")
                                    .post(bodyObj.toString().toRequestBody(jsonMediaType))
                                if (apiKey.isNotBlank()) {
                                    reqBuilder.header("Authorization", "Bearer $apiKey")
                                }

                                val rawResp = TapMindDirectAiFallback.fastChatHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                                    val txt = resp.body?.string().orEmpty()
                                    if (!resp.isSuccessful) {
                                        throw IllegalStateException("HTTP ${resp.code}: ${txt.take(260)}")
                                    }
                                    txt
                                }

                                val root = JSONObject(rawResp)
                                val firstChoice = root.optJSONArray("choices")?.optJSONObject(0)
                                val messageObj = firstChoice?.optJSONObject("message")
                                    ?: throw IllegalStateException("Missing choices[0].message from $modelId")

                                val rawText = messageObj.optString("content").orEmpty()
                                val rawToolCalls = messageObj.optJSONArray("tool_calls") ?: JSONArray()
                                val nativeCalls = mutableListOf<Triple<String, String, JSONObject>>()
                                for (i in 0 until rawToolCalls.length()) {
                                    val tc = rawToolCalls.optJSONObject(i) ?: continue
                                    val callId = tc.optString("id").ifBlank { "call_${skillRound}_$i" }
                                    val fnObj = tc.optJSONObject("function") ?: continue
                                    val fnName = fnObj.optString("name").trim()
                                    if (fnName.isBlank()) continue
                                    val rawArgs = fnObj.opt("arguments")
                                    val argsObj = when (rawArgs) {
                                        is JSONObject -> rawArgs
                                        is String -> runCatching { JSONObject(rawArgs.ifBlank { "{}" }) }.getOrDefault(JSONObject())
                                        else -> JSONObject()
                                    }
                                    nativeCalls.add(Triple(callId, fnName, argsObj))
                                }
                                val usedEmbeddedToolCall = nativeCalls.isEmpty()
                                val parsedCalls = if (nativeCalls.isNotEmpty()) {
                                    nativeCalls
                                } else {
                                    TapMindDirectAiFallback.extractEmbeddedToolCalls(
                                        rawText = rawText,
                                        allowedToolNames = allPlanToolNames,
                                        idPrefix = "plan_emb_$skillRound"
                                    )
                                }

                                val skillCalls = parsedCalls.filter { it.second.lowercase() in PLAN_MODE_SKILL_NAMES }
                                val planCalls = parsedCalls.filter { it.second.lowercase() in PLAN_MODE_TOOL_NAMES }

                                if (skillCalls.isNotEmpty() && planCalls.isEmpty()) {
                                    onSkillStatus?.invoke("PLANNING", "Running ${skillCalls.joinToString(", ") { it.second }}...")
                                    val skillResults = coroutineScope {
                                        skillCalls.map { (callId, fnName, argsObj) ->
                                            async(Dispatchers.IO) {
                                                val kArgs = runCatching {
                                                    jsonParser.parseToJsonElement(argsObj.toString()).jsonObject
                                                }.getOrDefault(JsonObject(emptyMap()))
                                                val resultText = when {
                                                    skillExecutor != null -> runCatching { skillExecutor(fnName, kArgs) }
                                                        .getOrElse { "Skill error: ${it.message}" }
                                                    fnName.equals(TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH, ignoreCase = true) -> {
                                                        val q = (kArgs["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                                                        runCatching {
                                                            TapMindLiveGoogleSearchEngine.searchLiveGoogle(q).toToolPayloadText()
                                                        }.getOrDefault("No live web results found for '$q'.")
                                                    }
                                                    else -> "Skill '$fnName' unavailable."
                                                }
                                                Triple(callId, fnName, resultText.take(4500))
                                            }
                                        }.awaitAll()
                                    }
                                    if (usedEmbeddedToolCall) {
                                        workingMessages.put(JSONObject().put("role", "assistant").put("content", rawText))
                                        val joinedResults = skillResults.joinToString("\n") { (_, fnName, res) ->
                                            "TOOL_RESULT ($fnName): $res"
                                        }
                                        workingMessages.put(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("content", "$joinedResults\nContinue cleanly using this result (reply in plain Hindi/Hinglish text or emit the next <tool_call>).")
                                        )
                                    } else {
                                        workingMessages.put(JSONObject(messageObj.toString()))
                                        skillResults.forEach { (callId, _, resultText) ->
                                            workingMessages.put(
                                                JSONObject()
                                                    .put("role", "tool")
                                                    .put("tool_call_id", callId)
                                                    .put("content", resultText)
                                            )
                                        }
                                    }
                                    continue
                                }

                                val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                if (cleanKeys.isNotEmpty() && keyIdx != selectedKeyIndex) {
                                    onActiveKeyRotated?.invoke(keyIdx)
                                }
                                if (!modelId.equals(preferredModel.trim(), ignoreCase = true)) {
                                    onModelAutoSelected?.invoke(modelId, candidateModels.toList())
                                }

                                val modelTag = "Plan URL ($modelId • 0B audio • ${rtt}ms)"
                                val cleanText = TapMindDirectAiFallback.cleanBaseUrlAssistantText(
                                    rawText = rawText,
                                    allowedToolNames = allPlanToolNames
                                )

                                val chosenCall = planCalls.firstOrNull() ?: parsedCalls.firstOrNull()
                                if (chosenCall != null) {
                                    val (_, fnName, argsObj) = chosenCall
                                    val kArgs = runCatching {
                                        jsonParser.parseToJsonElement(argsObj.toString()).jsonObject
                                    }.getOrDefault(JsonObject(emptyMap()))
                                    val liveTurn = LivePipeProtocol.parseToolCallToLiveTurn(
                                        toolName = fnName,
                                        args = kArgs,
                                        roundTripMs = rtt,
                                        stepNumber = 0,
                                        modelTag = modelTag,
                                        batchPrefix = "PlanUrl"
                                    )
                                    val cleanedReply = TapMindDirectAiFallback.cleanBaseUrlAssistantText(
                                        rawText = liveTurn.chatReplyHindi.ifBlank { cleanText },
                                        allowedToolNames = allPlanToolNames
                                    )
                                    val finalizedTurn = if (cleanedReply != liveTurn.chatReplyHindi) {
                                        liveTurn.copy(chatReplyHindi = cleanedReply)
                                    } else {
                                        liveTurn
                                    }
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", cleanedReply)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext finalizedTurn
                                }

                                val taggedTurn = TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
                                    rawText = rawText,
                                    roundTripMs = rtt,
                                    modelTag = modelTag
                                )
                                if (taggedTurn != null) {
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", taggedTurn.chatReplyHindi)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext taggedTurn
                                }

                                if (cleanText.isNotBlank()) {
                                    synchronized(sharedPlanRestHistory) {
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "user")
                                                .put("parts", JSONArray().put(JSONObject().put("text", userMessage.trim())))
                                        )
                                        sharedPlanRestHistory.add(
                                            JSONObject()
                                                .put("role", "model")
                                                .put("parts", JSONArray().put(JSONObject().put("text", cleanText)))
                                        )
                                        while (sharedPlanRestHistory.size > 12) sharedPlanRestHistory.removeAt(0)
                                    }
                                    return@withContext LiveTurnDecision(
                                        decision = AgentActionDecision(
                                            thought = "Plan Mode Custom Base URL pure-TEXT reply",
                                            action = AgentActionType.WAIT,
                                            spokenHindi = "",
                                            modelUsed = modelTag
                                        ),
                                        roundTripMs = rtt,
                                        isConversationalChatOnly = true,
                                        chatReplyHindi = cleanText,
                                        modelUsed = modelTag
                                    )
                                }
                                throw IllegalStateException("Empty pure-TEXT response from $modelId")
                            }
                            throw IllegalStateException("Exceeded Plan Mode live search rounds without final reply")
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (err: Throwable) {
                            lastError = err
                            val msg = err.message.orEmpty()
                            if (includeTools &&
                                (msg.contains("HTTP 400", ignoreCase = true) || msg.contains("HTTP 422", ignoreCase = true)) &&
                                (msg.contains("tool", ignoreCase = true) || msg.contains("function", ignoreCase = true))
                            ) {
                                endpointsWithoutTools.add(endpointCacheKey)
                                includeTools = false
                                continue
                            }
                            if (msg.contains("404") ||
                                msg.contains("not found", ignoreCase = true) ||
                                msg.contains("no longer available", ignoreCase = true) ||
                                msg.contains("does not exist", ignoreCase = true)
                            ) {
                                if (!discoveredLiveModels) {
                                    discoveredLiveModels = true
                                    val fetched = runCatching {
                                        TapMindDirectAiFallback.fetchModelsForEndpoint(
                                            baseUrl = resolvedBaseUrl,
                                            apiKeys = cleanKeys,
                                            selectedKeyIndex = keyIdx,
                                            filterGroqChatOnly = false
                                        )
                                    }.getOrNull()?.getOrNull()
                                    fetched?.models?.forEach { m ->
                                        if (candidateModels.none { it.equals(m, ignoreCase = true) }) {
                                            candidateModels.add(m)
                                        }
                                    }
                                }
                                moveNextModel = true
                                break
                            }
                            break
                        }
                    }
                    if (!moveNextModel) break
                    modelIdx++
                }
            }
            throw IllegalStateException(
                "Plan Mode Base URL turn failed ($resolvedBaseUrl): ${lastError?.message ?: "Connection failed"}",
                lastError
            )
        }

        private val PLAN_MODE_TOOL_NAMES = setOf(
            "plan_chat_reply",
            "save_task_plan",
            "switch_to_execute_mode",
            "switch_to_normal_mode"
        )

        internal val PLAN_MODE_SKILL_NAMES = setOf(
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
            "check_installed_apps",
            "inspect_app",
            "get_detailed_system_state",
            "generate_topic_notes_pdf",
            "app_control"
        )

        internal fun buildPlanModeFunctionDeclarations(): JSONArray {
            val allDecls = buildGeminiTaskFunctionDeclarations()
            val allowed = PLAN_MODE_TOOL_NAMES + PLAN_MODE_SKILL_NAMES
            val out = JSONArray()
            for (i in 0 until allDecls.length()) {
                val d = allDecls.optJSONObject(i) ?: continue
                if (d.optString("name").trim().lowercase() in allowed) {
                    out.put(d)
                }
            }
            return out
        }

        internal fun buildLightweightPlanModeFunctionDeclarations(): JSONArray {
            return JSONArray()
                .put(
                    fnDecl(
                        name = "plan_chat_reply",
                        description = "Typed Hindi/Hinglish reply in Plan Mode.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("replyHindi", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("replyHindi"))
                    )
                )
                .put(
                    fnDecl(
                        name = "save_task_plan",
                        description = "Create/edit/add/clear task plan card. planOperation: replace|append|clear. Always readyToExecuteNow=false.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("planOperation", JSONObject().put("type", "STRING"))
                                    .put("overviewHindi", JSONObject().put("type", "STRING"))
                                    .put("replyHindi", JSONObject().put("type", "STRING"))
                                    .put("readyToExecuteNow", JSONObject().put("type", "BOOLEAN"))
                                    .put(
                                        "tasks",
                                        JSONObject()
                                            .put("type", "ARRAY")
                                            .put(
                                                "items",
                                                JSONObject()
                                                    .put("type", "OBJECT")
                                                    .put(
                                                        "properties",
                                                        JSONObject()
                                                            .put("heading", JSONObject().put("type", "STRING"))
                                                            .put("detailedPrompt", JSONObject().put("type", "STRING"))
                                                            .put("subTasks", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                                    )
                                                    .put("required", JSONArray().put("heading").put("detailedPrompt"))
                                            )
                                    )
                            )
                            .put("required", JSONArray().put("replyHindi"))
                    )
                )
                .put(
                    fnDecl(
                        name = "switch_to_execute_mode",
                        description = "Switch to Execute Mode ONLY after explicit user permission.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("replyHindi", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("replyHindi"))
                    )
                )
                .put(
                    fnDecl(
                        name = "switch_to_normal_mode",
                        description = "Switch back to Normal AI Mode when asked.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("replyHindi", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("replyHindi"))
                    )
                )
                .put(
                    fnDecl(
                        name = TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
                        description = "Live Google search for news, scores, weather, prices, real-time facts.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("query"))
                    )
                )
                .put(
                    fnDecl(
                        name = "check_installed_apps",
                        description = "List installed Android apps matching optional query.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
                    )
                )
                .put(
                    fnDecl(
                        name = "inspect_app",
                        description = "Inspect installed app details/package.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("appNameOrPackage", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("appNameOrPackage"))
                    )
                )
                .put(
                    fnDecl(
                        name = "get_detailed_system_state",
                        description = "Fetch live task state, plan card steps, all errors/failure memory, sync notes, permissions, band status, and all switches.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject())
                    )
                )
                .put(
                    fnDecl(
                        name = "generate_topic_notes_pdf",
                        description = "Create a detailed colourful heading-to-heading PDF for any topic using Normal Mode AI.",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("topic", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("topic"))
                    )
                )
                .put(
                    fnDecl(
                        name = "app_control",
                        description = "Control all TapMind features & direct Android APIs (volume%, brightness%, torch, DND, SOS, recording, PDFs, docs, band, settings, memory).",
                        parameters = JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("category", JSONObject().put("type", "STRING"))
                                    .put("action", JSONObject().put("type", "STRING"))
                                    .put("query", JSONObject().put("type", "STRING"))
                                    .put("content", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray().put("category").put("action"))
                    )
                )
        }

        val GEMINI_TASK_TOOL_NAMES: List<String> = listOf(
            "plan_chat_reply",
            "save_task_plan",
            "switch_to_execute_mode",
            "switch_to_normal_mode",
            "switch_to_plan_mode",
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
            "inspect_app",
            "set_thinking_level",
            "music_control",
            "generate_topic_notes_pdf",
            "app_control",
            "virtual_browser_open",
            "virtual_browser_inspect",
            "virtual_browser_action",
            "virtual_browser_screenshot",
            "virtual_browser_close"
        )

        internal fun inspectServerAudioBytes(parts: JsonArray?): Long {
            if (parts == null || parts.isEmpty()) return 0L
            var total = 0L
            for (el in parts) {
                val partObj = el as? JsonObject ?: continue
                val inlineObj = partObj["inlineData"] as? JsonObject ?: continue
                val mime = (inlineObj["mimeType"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val dataLen = (inlineObj["data"] as? JsonPrimitive)?.contentOrNull?.length ?: 0
                if (dataLen > 0 && (mime.startsWith("audio/", ignoreCase = true) || mime.contains("pcm", ignoreCase = true))) {
                    total += (dataLen.toLong() * 3L) / 4L
                }
            }
            return total
        }

        internal fun extractModelTurnTextFromServerContent(serverContent: JsonObject): String {
            val modelTurn = serverContent["modelTurn"] as? JsonObject ?: return ""
            val parts = modelTurn["parts"] as? JsonArray ?: return ""
            val sb = StringBuilder()
            for (el in parts) {
                val partObj = el as? JsonObject ?: continue
                val isThought = (partObj["thought"] as? JsonPrimitive)?.contentOrNull
                    ?.equals("true", ignoreCase = true) == true
                if (isThought) continue
                val text = (partObj["text"] as? JsonPrimitive)?.contentOrNull
                if (!text.isNullOrEmpty()) {
                    sb.append(text)
                }
            }
            return sb.toString()
        }

        internal fun parsePcmSampleRateFromMime(mime: String): Int {
            val rateMatch = Regex("""rate=(\d{4,6})""", RegexOption.IGNORE_CASE).find(mime)
            val parsed = rateMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            return if (parsed != null && parsed in 8_000..48_000) parsed else 24_000
        }

        const val LIVE_DUPLEX_AUDIO_HEADER = """
GEMINI 4 LIVE TASK + OPTION A FULL-DUPLEX VOICE PROTOCOL:
0. DUAL CAPABILITY (REAL-TIME CONVERSATION + DEVICE TOOL EXECUTION):
   - You are TapMind running in Task Mode with real-time full-duplex audio (speaking + listening simultaneously over WebSocket) AND full Android phone automation tools.
   - Speak naturally and concisely in friendly Hindi/Hinglish whenever the user talks to you, asks questions, stops you, or receives task completion.
   - Whenever the user asks you to perform a phone action or screen task, IMMEDIATELY invoke the execution tools (`execute_actions`, `mark_on_screen`, `check_installed_apps`, `inspect_screen_vision`, `inspect_app`, `web_search_live`, `music_control`, `generate_topic_notes_pdf`, `app_control`, `place_call`, `send_sms_message`, `device_clipboard`, `virtual_browser_*`, `wait_and_watch`, `pause_for_user`, `finish_task`) cleanly without stopping the live conversation.
   - DIRECT ANDROID API FIRST (ZERO SETTINGS-APP DETOUR): For ANY system control supported by Android APIs — volume (exact %, up/down, mute), brightness (exact %, up/down, auto), flashlight/torch, DND, ringer/vibrate, media keys, clipboard, device status — ALWAYS call `app_control(category="direct_system", action="direct_system_api", content='{"category":"audio|brightness|torch|dnd|vibrate|media|clipboard|system_info",...}')` FIRST so it runs instantaneously in the background. Only open Android Settings UI if the API reports unavailable/denied!
1. STRICT LITERAL USER SCOPE LOCK & ANTI-REPEAT RULE (CRITICAL):
   - Execute ONLY what the user literally requested! NEVER take unrequested extra steps (never perform random searches, never open multiple tabs when 1 was asked, never tap Allow/Continue/Sign-in unless explicitly requested OR required to reach a deeper explicit goal).
   - If the user asks ONLY to open an app (e.g., "केवल Chrome खोलो", "Chrome खोल के रुक जाओ", "only open Chrome"): run `OPEN_APP` and IMMEDIATELY call `finish_task` — do NOT touch permissions, onboarding, or search!
   - **NO REPEAT ACTION LOOP**: Whenever `GROUND_TRUTH_DIFF` contains `[VERIFIED_BY_UI_TREE_DELTA]` (for example `COUNTER_DELTA: '1 open tab' -> '2 open tabs'`, state change, or appeared elements), your previous step ALREADY SUCCEEDED! NEVER tap `+` / `New tab` / `OPEN_APP` again! Call `finish_task` immediately with that proof.
2. MID-TASK INTERRUPTION, HOLD/STOP & NEGATIVE OBEDIENCE (CRITICAL):
   - If the user speaks or types stop/hold/negative commands ("रुक जाओ", "रुको", "अभी रुक जाओ", "ना करो", "मत करो", "ruk jao", "ruko", "na karo", "mat karo", "stop", "wait", "pause"):
     * NEVER click anything else! Do NOT resume searching! Call `pause_for_user(pauseReasonHindi="ठीक है, मैं यहीं रुक गया हूँ।", thought="User asked to stop/hold")` AND speak confirmation cleanly!
   - If the user speaks or types a positive action while on the current screen (`[LIVE_USER_INTERJECTION_WHILE_TASK_RUNNING]` or paused follow-up like "कंटिन्यू पे क्लिक करो"):
     * NEVER abandon, cancel, or restart from Step 1 — stay right on the EXACT current live screen (`LIVE_SCREEN_UI`) and execute ONLY that exact requested action right away!
3. DIRECT PACKAGE APP LAUNCH, ARTICLE ACCURACY & MANDATORY FINAL SCREENSHOT VERIFICATION:
   - Open apps via `OPEN_APP` with exact package name FIRST (`check_installed_apps` if unsure).
   - For "open & read an article" ("आर्टिकल खोलो और पढ़ के सुनाओ"): NEVER open an image/photo thumbnail or Google Images viewer! Open a real readable webpage (via Chrome All-web link or `virtual_browser_open`), verify actual paragraphs exist, and speak the article clearly.
   - Mid-task steps run ultra-fast via `GROUND_TRUTH_DIFF` (`[VERIFIED_BY_UI_TREE_DELTA]`) + `LIVE_SCREEN_UI` JSON; before final `finish_task`, carefully verify the attached final screenshot against the user's exact goal — pause/finish if accurate, or immediately fix/retry if wrong!
   - Never open `com.android.settings`; use `SYSTEM_SETTINGS`/`DEVICE_UTILITY` Direct APIs or `KEY_PRESS("QUICK_SETTINGS")`.
        """

        const val SILENT_TOOL_ONLY_HEADER = """
GEMINI 4 LIVE EXECUTE-ONLY TASK PROTOCOL — STRICT TOOL CALLS ONLY:
0. SERVER MODALITY RULE (ZERO SERVER AUDIO / ZERO SPEECH IN THIS MODE):
   - Execute tasks via instant TOOL CALLS (`EXECUTE_MODE`) with ZERO SPEECH and ZERO SERVER AUDIO. Do NOT invent unrequested steps.
1. STRICT LITERAL USER SCOPE LOCK & ANTI-REPEAT (`NEW_TASK_GOAL` / `STEP #` / `MODE: EXECUTE_MODE`):
   - **STRICT LITERAL SCOPE**: Execute ONLY what the user explicitly requested! If the user asks only to open an app ("केवल Chrome खोलो", "Chrome खोलो और रुक जाओ"), open it with `OPEN_APP` and IMMEDIATELY call `finish_task` WITHOUT clicking Allow/Continue/Sign-in or searching.
   - **NO REPEAT LOOP LOCK**: If `GROUND_TRUTH_DIFF` contains `[VERIFIED_BY_UI_TREE_DELTA]` (such as `COUNTER_DELTA: '1 open tab' -> '2 open tabs'`, toggled switch, or URL update), the action ALREADY SUCCEEDED. NEVER repeat that action (never open 2nd/3rd/50th tab!) — call `finish_task` IMMEDIATELY!
   - **STOP/NEGATIVE OBEDIENCE**: If the user says "रुक जाओ", "रुको", "ना करो", "मत करो", "stop", "wait", immediately call `pause_for_user` without tapping any button.
   - On Turn 1 (`NEW_TASK_GOAL`), create a concise `milestones` list matching ONLY the explicit requested scope + `successCriteria`, AND immediately emit the first `execute_actions` call!
   - ONLY emit execution tool calls (`execute_actions`, `mark_on_screen`, `wait_and_watch`, `request_upfront_inputs`, `finish_task`, `pause_for_user`, `switch_to_normal_mode`, skills).
   - DIRECT PACKAGE APP LAUNCH PRIORITY: ALWAYS open apps via `OPEN_APP` with the exact package name FIRST for instant launch (`check_installed_apps` if unsure).
   - DYNAMIC PLAN ADAPTATION: If any step is wrong/missing/blocked on the live screen, adapt (`addMilestones`, `removeMilestoneIndices`, `updatedMilestones`, `planChangeReason`) without drifting beyond user's explicit request!
   - VISION VERIFICATION POLICY (STRICT — NO GUESSING):
     * If Vision Power is OFF (default): rely strictly on `GROUND_TRUTH_DIFF` (`[VERIFIED_BY_UI_TREE_DELTA]`) + `CURRENT_SCREEN_UI` / `LIVE_SCREEN_UI` JSON to verify completion fast without guessing!
     * If Vision Power is ON: call `inspect_screen_vision` (or `virtual_browser_screenshot`) ONLY to verify completion cleanly.
   - VIRTUAL BROWSER (ON-DEMAND): Use ONLY when explicitly requested or when silent background web reading helps; never use for banking/UPI/login flows.
   - ANTI-LOOP & PERSISTENT ERROR MEMORY: NEVER bounce back and forth (`App A -> B -> A`) when clicks fail! Try `TAP_XY`, `SCROLL`, Search, or alternate elements; respect `[PERSISTENT_ERROR_MEMORY]`!
   - NEVER open the Android Settings app (`com.android.settings`) — use `SYSTEM_SETTINGS`/`DEVICE_UTILITY` Direct API JSON or `KEY_PRESS("QUICK_SETTINGS")`.
        """

        fun missingGeminiTaskKeyGuidanceHindi(): String =
            "🔑 Task Mode (Gemini 4 Live) के लिए Gemini API Key नहीं मिली! ऊपर Settings (⚙️) में जाकर 'Task Mode: Gemini 4 Live Key Vault' में अपनी Gemini API Key डालें या 'Preload Key' दबाएँ।"

        private fun fnDecl(name: String, description: String, parameters: JSONObject): JSONObject {
            return JSONObject()
                .put("name", name)
                .put("description", description)
                .put("parameters", parameters)
        }

        internal fun buildGeminiTaskFunctionDeclarations(
            includeVisionTools: Boolean = com.example.agent.AgentRuntimeState.state.value.isVisionPowerEnabled
        ): JSONArray {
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
                                                        .put("action", JSONObject().put("type", "STRING").put("description", "One of: CLICK, LONG_CLICK, TYPE, SCROLL, SWIPE, TAP_XY, KEY_PRESS, OPEN_APP, OPEN_ACTIVITY, OPEN_URL, DIAL_NUMBER, SEND_SMS, SHARE_TEXT, CLIPBOARD_SET, CLIPBOARD_GET, MEDIA_CONTROL, SYSTEM_SETTINGS, DEVICE_UTILITY, PEEK_NOTIFICATIONS, INSPECT_APP, BACK, HOME, WAIT, HIGHLIGHT_SCREEN"))
                                                        .put("elementId", JSONObject().put("type", "INTEGER"))
                                                        .put("targetLabel", JSONObject().put("type", "STRING").put("description", "Visible label of button/input (for SCROLL, omit unless searching for a specific visible text item)."))
                                                        .put("targetViewIdName", JSONObject().put("type", "STRING"))
                                                        .put("text", JSONObject().put("type", "STRING").put("description", "Text to type, key name for KEY_PRESS, or optional visible target text to scroll to."))
                                                        .put("phoneNumber", JSONObject().put("type", "STRING"))
                                                        .put("appNameOrPackage", JSONObject().put("type", "STRING"))
                                                        .put("activityName", JSONObject().put("type", "STRING"))
                                                        .put("intentAction", JSONObject().put("type", "STRING"))
                                                        .put("url", JSONObject().put("type", "STRING"))
                                                        .put("direction", JSONObject().put("type", "STRING").put("description", "For SCROLL or SWIPE: DOWN, UP, LEFT, or RIGHT."))
                                                        .put("scrollSteps", JSONObject().put("type", "INTEGER").put("description", "Number of scroll swipes (1 to 3, default 1)."))
                                                        .put("scrollPixels", JSONObject().put("type", "INTEGER").put("description", "Optional scroll distance in pixels."))
                                                        .put("x", JSONObject().put("type", "INTEGER").put("description", "Start/tap X (normalized 0..1000)."))
                                                        .put("y", JSONObject().put("type", "INTEGER").put("description", "Start/tap Y (normalized 0..1000)."))
                                                        .put("x2", JSONObject().put("type", "INTEGER").put("description", "Swipe end X (normalized 0..1000)."))
                                                        .put("y2", JSONObject().put("type", "INTEGER").put("description", "Swipe end Y (normalized 0..1000)."))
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

            // 5. pause_for_user (CRITICAL-ONLY HUMAN-ASSIST WAIT MODE — never hard pauses, speaks via Android TTS & auto-resumes on user tap!)
            arr.put(
                fnDecl(
                    name = "pause_for_user",
                    description = "CRITICAL-ONLY HUMAN-ASSIST WAIT MODE (NEVER PAUSES, INSTANT AUTO-RESUME): Use ONLY when genuinely stuck on a step after multiple serious attempts OR for human-only gates (biometric, CAPTCHA, password/login, OTP, final UPI PIN). Tell the user clearly in Hindi/Hinglish (`pauseReasonHindi`) exactly what to do/enter and where. TapMind stays live in Wait Mode, detects the user's completed action immediately with zero delay, and resumes the task without hallucinating.",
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

            // 11. inspect_screen_vision (strictly for task verification — never guessing!)
            arr.put(
                fnDecl(
                    name = "inspect_screen_vision",
                    description = if (includeVisionTools) {
                        "VERIFICATION ONLY: Capture and inspect a live annotated screenshot strictly to verify whether the task or step is truly complete on screen. Never guess completion."
                    } else {
                        "END-OF-TASK VERIFICATION ONLY: Vision Power is OFF mid-task for speed. Do NOT call mid-task — call strictly at the END when you believe the task is done to visually verify 100% completion. Never guess completion."
                    },
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject().put("reason", JSONObject().put("type", "STRING")))
                        .put("required", JSONArray().put("reason"))
                )
            )

            // 11b. set_thinking_level (dynamic AI-controlled thinking depth — no hardcoding)
            arr.put(
                fnDecl(
                    name = "set_thinking_level",
                    description = "Dynamically adjust your own thinking depth based on task complexity: 'default' (fast), 'medium' (balanced), or 'max' (deep reasoning for tricky/failed tasks).",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("level", JSONObject().put("type", "STRING").put("description", "One of: default, medium, max"))
                                .put("reason", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("level"))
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

            // 14. plan_chat_reply (PLAN_MODE ONLY)
            arr.put(
                fnDecl(
                    name = "plan_chat_reply",
                    description = "PLAN_MODE ONLY: Reply conversationally in Hindi/Hinglish while discussing or clarifying tasks before creating a saved plan.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("replyHindi"))
                )
            )

            // 15. save_task_plan (PLAN_MODE ONLY — saves plan & asks permission, NEVER auto-switches)
            arr.put(
                fnDecl(
                    name = "save_task_plan",
                    description = "PLAN_MODE ONLY: Create/edit/add/clear task plan card (`planOperation`: replace|append|clear) with detailed autonomous prompts & subTasks. Always readyToExecuteNow=false.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("planOperation", JSONObject().put("type", "STRING"))
                                .put("overviewHindi", JSONObject().put("type", "STRING"))
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                                .put("readyToExecuteNow", JSONObject().put("type", "BOOLEAN").put("description", "Always set false. Never auto-switch without user confirmation."))
                                .put(
                                    "tasks",
                                    JSONObject()
                                        .put("type", "ARRAY")
                                        .put(
                                            "items",
                                            JSONObject()
                                                .put("type", "OBJECT")
                                                .put(
                                                    "properties",
                                                    JSONObject()
                                                        .put("heading", JSONObject().put("type", "STRING"))
                                                        .put("detailedPrompt", JSONObject().put("type", "STRING"))
                                                        .put("subTasks", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                                )
                                                .put("required", JSONArray(listOf("heading", "detailedPrompt")))
                                        )
                                )
                        )
                        .put("required", JSONArray(listOf("replyHindi")))
                )
            )

            // 16. switch_to_execute_mode (PLAN_MODE ONLY — strictly after explicit user permission)
            arr.put(
                fnDecl(
                    name = "switch_to_execute_mode",
                    description = "PLAN_MODE ONLY: Switch Task Mode into silent Execute Mode ONLY AFTER the user explicitly tells you to switch or execute.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("replyHindi"))
                )
            )

            // 17. switch_to_normal_mode (PLAN_MODE or EXECUTE_MODE)
            arr.put(
                fnDecl(
                    name = "switch_to_normal_mode",
                    description = "Switch back to Normal AI chat mode when the user explicitly asks to leave Task Mode.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("replyHindi"))
                )
            )

            // 18. switch_to_plan_mode (EXECUTE_MODE -> PLAN_MODE)
            arr.put(
                fnDecl(
                    name = "switch_to_plan_mode",
                    description = "Return from silent Execute Mode back to Plan Mode (pure-TEXT Flash planning) when requested by the user.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("replyHindi", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("replyHindi"))
                )
            )

            // 19. music_control (in-app background music + offline downloads + full playback telemetry)
            arr.put(
                fnDecl(
                    name = "music_control",
                    description = "Play, search, download offline, seek, queue, shuffle, repeat, pause, resume, skip, stop, or inspect full live status inside TapMind's built-in music player (never open YouTube/Spotify externally).",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("action", JSONObject().put("type", "STRING").put("description", "One of: play_music, play_track_at, search_music, download_music, pause_music, resume_music, stop_music, next_track, previous_track, seek_music, seek_forward, seek_backward, set_shuffle, toggle_shuffle, set_repeat, cycle_repeat, list_queue, list_offline_music, delete_offline_music, music_status"))
                                .put("query", JSONObject().put("type", "STRING").put("description", "Clean Romanized song title or keywords."))
                                .put("artist", JSONObject().put("type", "STRING").put("description", "Optional singer/artist name."))
                                .put("criteria", JSONObject().put("type", "STRING").put("description", "Optional mood/genre/language/era."))
                                .put("index", JSONObject().put("type", "INTEGER"))
                                .put("track_id", JSONObject().put("type", "STRING"))
                                .put("position_sec", JSONObject().put("type", "INTEGER"))
                                .put("delta_sec", JSONObject().put("type", "INTEGER"))
                                .put("enabled", JSONObject().put("type", "BOOLEAN"))
                                .put("repeat_mode", JSONObject().put("type", "STRING"))
                                .put("offline_only", JSONObject().put("type", "BOOLEAN"))
                        )
                        .put("required", JSONArray().put("action"))
                )
            )

            // 20. virtual_browser_open (selective background sandbox)
            arr.put(
                fnDecl(
                    name = "virtual_browser_open",
                    description = "SELECTIVE BACKGROUND VIRTUAL BROWSER: Open a webpage or search in TapMind's background WebView sandbox ONLY when silent background web reading/research is helpful or requested by user (never for banking/UPI/login flows — use real Chrome for those).",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("url", JSONObject().put("type", "STRING").put("description", "Full https:// URL, domain, or search phrase"))
                        )
                        .put("required", JSONArray().put("url"))
                )
            )

            // 21. virtual_browser_inspect
            arr.put(
                fnDecl(
                    name = "virtual_browser_inspect",
                    description = "Read current URL, title, readable text, warnings (CAPTCHA_DETECTED/LOGIN_REQUIRED), and indexed interactive elements from the active Virtual Browser.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject())
                )
            )

            // 22. virtual_browser_action
            arr.put(
                fnDecl(
                    name = "virtual_browser_action",
                    description = "Interact inside the background Virtual Browser (click, type, scroll, back, forward, reload, wait) using elementIndex or cssSelector.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("action", JSONObject().put("type", "STRING").put("description", "One of: click, type, scroll, back, forward, reload, wait"))
                                .put("elementIndex", JSONObject().put("type", "INTEGER"))
                                .put("cssSelector", JSONObject().put("type", "STRING"))
                                .put("text", JSONObject().put("type", "STRING"))
                                .put("pressEnter", JSONObject().put("type", "BOOLEAN"))
                                .put("direction", JSONObject().put("type", "STRING").put("description", "UP, DOWN, TOP, BOTTOM"))
                                .put("scrollPixels", JSONObject().put("type", "INTEGER"))
                        )
                        .put("required", JSONArray().put("action"))
                )
            )

            // 23. virtual_browser_screenshot (verification-only in both modes)
            arr.put(
                fnDecl(
                    name = "virtual_browser_screenshot",
                    description = if (includeVisionTools) {
                        "VERIFICATION ONLY: Capture a screenshot of the active Virtual Browser page strictly to verify task completion."
                    } else {
                        "END-OF-TASK VERIFICATION ONLY: Capture a screenshot of the active Virtual Browser page strictly when you believe the task is complete to verify completion."
                    },
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject())
                )
            )

            // 24. virtual_browser_close
            arr.put(
                fnDecl(
                    name = "virtual_browser_close",
                    description = "Close and reset the background Virtual Browser session cleanly.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put("properties", JSONObject())
                )
            )

            // 25. generate_topic_notes_pdf
            arr.put(
                fnDecl(
                    name = "generate_topic_notes_pdf",
                    description = "Research any user-requested topic in detail using live web search + the user's selected Normal Mode AI model, generate a colourful heading-to-heading PDF, and save it in the Notes PDF library.",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject().put(
                                "topic",
                                JSONObject()
                                    .put("type", "STRING")
                                    .put("description", "Detailed topic or prompt for the PDF (e.g. Photosynthesis detailed notes)")
                            )
                        )
                        .put("required", JSONArray().put("topic"))
                )
            )

            // 26. app_control (Full A-to-Z TapMind + Direct Android API control)
            arr.put(
                fnDecl(
                    name = "app_control",
                    description = "FULL A-to-Z control of TapMind & instant Android Direct System APIs: recording, notes_pdf, sos, documents, band, memory_fields, settings, task_control, chat_history, virtual_browser, mode_nav, screen_highlight, utility, music, and direct_system (`direct_system_api` with JSON in `content`: e.g. {\"category\":\"audio\",\"stream\":\"music\",\"percent\":60} or {\"category\":\"brightness\",\"percent\":45} or {\"category\":\"torch\",\"enabled\":true}). ALWAYS use direct_system_api first for volume/brightness/torch/DND/ringer instead of opening Settings app!",
                    parameters = JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put("category", JSONObject().put("type", "STRING").put("description", "recording|notes_pdf|sos|documents|band|memory_fields|settings|task_control|chat_history|virtual_browser|mode_nav|direct_system|screen_highlight|utility|music"))
                                .put("action", JSONObject().put("type", "STRING"))
                                .put("query", JSONObject().put("type", "STRING"))
                                .put("content", JSONObject().put("type", "STRING").put("description", "JSON payload for direct_system_api, or text content/topic/task blueprint."))
                                .put("name", JSONObject().put("type", "STRING"))
                                .put("phone", JSONObject().put("type", "STRING"))
                                .put("key", JSONObject().put("type", "STRING"))
                                .put("label", JSONObject().put("type", "STRING"))
                                .put("enabled", JSONObject().put("type", "BOOLEAN"))
                                .put("percent", JSONObject().put("type", "NUMBER"))
                                .put("minutes", JSONObject().put("type", "INTEGER"))
                                .put("target_tab", JSONObject().put("type", "STRING"))
                                .put("mode", JSONObject().put("type", "STRING"))
                        )
                        .put("required", JSONArray().put("category").put("action"))
                )
            )

            return arr
        }
    }
}
