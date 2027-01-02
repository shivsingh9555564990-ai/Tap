package com.example.ai

import android.util.Base64
import android.util.Log
import com.example.agent.AgentRuntimeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated, single-socket Gemini 4 Live WebSocket engine strictly for Normal Mode.
 *
 * Isolation guarantees:
 * - Completely separate WebSocket session, OkHttp pool, and sessionResumption handle from
 *   [GeminiTaskLiveWebSocketEngine] (Google allows up to 5 concurrent Live WS sessions per key).
 * - Single-socket invariant: never opens a second socket unless Google sends `goAway`
 *   (opens replacement silently, awaits `setupComplete`, swaps pointer, closes old socket)
 *   or the active socket actually dies.
 * - Direct streamed audio ONLY (`responseModalities: ["AUDIO"]`) — caller suppresses local TTS.
 * - Full Normal Mode tool parity by converting [NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray]
 *   directly into Gemini `functionDeclarations` and executing via [onExecuteToolCall].
 */
class NormalGeminiLiveWebSocketEngine(
    private val systemPromptProvider: () -> String,
    private val onExecuteToolCall: suspend (callName: String, argsObj: JSONObject, userContext: String) -> String,
    private val onIncomingServerPcmChunk: ((ByteArray, Int) -> Unit)? = null,
    private val onPartialTranscript: ((userText: String, aiText: String) -> Unit)? = null,
    private val onTurnComplete: ((userTranscript: String, aiTranscript: String, streamedAudioBytes: Long) -> Unit)? = null,
    private val onServerInterrupted: (() -> Unit)? = null,
    private val onConnectionStateChanged: ((connected: Boolean, connecting: Boolean, model: String, latencyMs: Long) -> Unit)? = null,
    private val onStatusNotice: ((String) -> Unit)? = null,
    private val onSocketUnexpectedlyClosed: ((reason: String) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jsonParser = Json { ignoreUnknownKeys = true }
    private val connectMutex = Mutex()
    private val textLock = Any()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var stagedWebSocket: WebSocket? = null

    @Volatile
    private var isSocketReady: Boolean = false

    @Volatile
    private var isConnectingFlag: Boolean = false

    @Volatile
    private var isRotatingGoAway: Boolean = false

    @Volatile
    private var serverGoAwayRequested: Boolean = false

    @Volatile
    private var latestResumableHandle: String? = null

    @Volatile
    private var setupDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var isToolResponseInFlight: Boolean = false

    @Volatile
    private var toolResponseInFlightSinceMs: Long = 0L

    @Volatile
    private var activeKeyIndex: Int = 0

    @Volatile
    private var useSpeechConfig: Boolean = true

    @Volatile
    private var useInputTranscription: Boolean = true

    @Volatile
    private var useExtendedSetup: Boolean = true

    @Volatile
    private var useRealtimeAudioField: Boolean = true

    @Volatile
    private var useZeroThinking: Boolean = true

    @Volatile
    private var useFastVad: Boolean = true

    @Volatile
    private var lastUserPromptText: String = ""

    @Volatile
    private var lastLatencyMs: Long = 0L

    @Volatile
    private var currentTurnAudioBytes: Long = 0L

    private val destroyed = AtomicBoolean(false)
    private val deadKeyIndices = mutableSetOf<Int>()
    private val turnInputTranscript = StringBuilder()
    private val turnOutputTranscript = StringBuilder()
    private val turnOutputText = StringBuilder()

    val isConnected: Boolean
        get() = isSocketReady && activeWebSocket != null

    val isReady: Boolean
        get() = isConnected

    val isConnecting: Boolean
        get() = isConnectingFlag

    val latencyMs: Long
        get() = lastLatencyMs

    fun canSendRealtimeAudioNow(): Boolean {
        if (isToolResponseInFlight) {
            val elapsed = System.currentTimeMillis() - toolResponseInFlightSinceMs
            if (elapsed > TOOL_RESPONSE_GUARD_TIMEOUT_MS) {
                isToolResponseInFlight = false
                toolResponseInFlightSinceMs = 0L
            }
        }
        return isConnected && !isToolResponseInFlight
    }

    suspend fun connect(forceReconnect: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        if (destroyed.get()) {
            return@withContext Result.failure(IllegalStateException("Normal Gemini Live engine destroyed"))
        }
        connectMutex.withLock {
            if (!forceReconnect && isConnected && !serverGoAwayRequested) {
                return@withContext Result.success(AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
            }
            val endpoint = AiProviderConfigStore.resolveNormalLiveGeminiEndpoint()
            val keys = endpoint.apiKeys.map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("gsk_") }
            if (keys.isEmpty()) {
                notifyConnection(connected = false, connecting = false, model = AiProviderConfig.GEMINI_TASK_LIVE_MODEL, latency = 0L)
                return@withContext Result.failure(
                    IllegalStateException("Gemini API key missing! Settings → Task/Gemini Key Vault me key add karein.")
                )
            }
            if (forceReconnect) {
                closeSocketOnlyLocked(activeWebSocket)
                activeWebSocket = null
                isSocketReady = false
                serverGoAwayRequested = false
            }

            isConnectingFlag = true
            notifyConnection(connected = false, connecting = true, model = AiProviderConfig.GEMINI_TASK_LIVE_MODEL, latency = lastLatencyMs)
            val orderedIndices = buildOrderedKeyIndices(keys.size, endpoint.selectedKeyIndex.coerceIn(0, keys.lastIndex))
            val candidateIndices = orderedIndices
                .filterNot { deadKeyIndices.contains(it) }
                .ifEmpty {
                    deadKeyIndices.clear()
                    orderedIndices
                }
            val wsEndpoints = listOf(
                AiProviderConfig.GEMINI_LIVE_WS_V1BETA,
                AiProviderConfig.GEMINI_LIVE_WS_V1ALPHA
            )
            var lastErr: Throwable? = null
            for (idx in candidateIndices) {
                val apiKey = keys[idx]
                for (wsBase in wsEndpoints) {
                    val openResult = openAndSetupSocketLocked(
                        wsBase = wsBase,
                        apiKey = apiKey,
                        promoteToActive = true
                    )
                    if (openResult.isSuccess) {
                        activeKeyIndex = idx
                        isConnectingFlag = false
                        serverGoAwayRequested = false
                        notifyConnection(
                            connected = true,
                            connecting = false,
                            model = AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
                            latency = lastLatencyMs
                        )
                        return@withContext Result.success(AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
                    }
                    val err = openResult.exceptionOrNull()
                    lastErr = err
                    val errMsg = err?.message.orEmpty()
                    if (errMsg.contains("401") || errMsg.contains("403") || errMsg.contains("API_KEY_INVALID", ignoreCase = true)) {
                        deadKeyIndices.add(idx)
                        break // No point trying v1alpha with an invalid key
                    }
                }
            }
            isConnectingFlag = false
            isSocketReady = false
            notifyConnection(connected = false, connecting = false, model = AiProviderConfig.GEMINI_TASK_LIVE_MODEL, latency = 0L)
            Result.failure(lastErr ?: IllegalStateException("Gemini 4 Live Normal Mode WebSocket connect failed"))
        }
    }

    private suspend fun openAndSetupSocketLocked(
        wsBase: String,
        apiKey: String,
        promoteToActive: Boolean
    ): Result<WebSocket> {
        // Up to 4 attempts to gracefully downgrade optional fields if Google rejects fast-VAD / thinkingConfig / speechConfig / transcription / extended setup.
        var lastError: Throwable? = null
        val encodedKey = runCatching { URLEncoder.encode(apiKey, "UTF-8") }.getOrDefault(apiKey)
        repeat(4) { attempt ->
            val tStart = System.currentTimeMillis()
            val deferred = CompletableDeferred<Unit>()
            setupDeferred = deferred
            val url = "$wsBase?key=$encodedKey"
            val request = Request.Builder().url(url).build()
            val listener = createManagedWebSocketListener(deferred)

            val createdWs = client.newWebSocket(request, listener)
            if (promoteToActive) {
                activeWebSocket = createdWs
            } else {
                stagedWebSocket = createdWs
            }

            val setupOutcome = runCatching {
                withTimeout(SETUP_TIMEOUT_MS) { deferred.await() }
            }
            if (setupOutcome.isSuccess) {
                lastLatencyMs = (System.currentTimeMillis() - tStart).coerceAtLeast(1L)
                isSocketReady = true
                return Result.success(createdWs)
            }

            val err = setupOutcome.exceptionOrNull()
            lastError = err
            closeSocketOnlyLocked(createdWs)
            if (promoteToActive && activeWebSocket === createdWs) {
                activeWebSocket = null
            } else if (!promoteToActive && stagedWebSocket === createdWs) {
                stagedWebSocket = null
            }
            val msgLower = err?.message.orEmpty().lowercase(Locale.ROOT)
            if (msgLower.contains("401") || msgLower.contains("403") || msgLower.contains("api_key_invalid")) {
                return Result.failure(err ?: IllegalStateException("Unauthorized key"))
            }
            val isSchemaReject = msgLower.contains("unknown name") || msgLower.contains("1007") || msgLower.contains("invalid")
            val downgraded = when {
                attempt <= 2 && useFastVad && (msgLower.contains("realtimeinputconfig") || msgLower.contains("activity") || msgLower.contains("sensitivity") || isSchemaReject) -> {
                    useFastVad = false; true
                }
                attempt <= 2 && useZeroThinking && (msgLower.contains("thinking") || msgLower.contains("budget") || isSchemaReject) -> {
                    useZeroThinking = false; true
                }
                attempt <= 2 && useInputTranscription && msgLower.contains("transcription") -> {
                    useInputTranscription = false; true
                }
                attempt <= 2 && useSpeechConfig && (msgLower.contains("speech") || msgLower.contains("voice")) -> {
                    useSpeechConfig = false; true
                }
                attempt <= 2 && useExtendedSetup && (msgLower.contains("compression") || msgLower.contains("resumption") || isSchemaReject) -> {
                    useExtendedSetup = false; true
                }
                else -> false
            }
            if (!downgraded) {
                return Result.failure(err ?: IllegalStateException("Setup failed"))
            }
        }
        return Result.failure(lastError ?: IllegalStateException("Normal Live setup failed"))
    }

    internal fun attachSocketForTest(ws: WebSocket, readyDeferred: CompletableDeferred<Unit>) {
        activeWebSocket = ws
        setupDeferred = readyDeferred
    }

    internal fun createManagedWebSocketListener(readyDeferred: CompletableDeferred<Unit>): WebSocketListener {
        val terminatedGuard = AtomicBoolean(false)
        return object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setupPayload = buildSetupPayloadJson(
                    baseSystemPrompt = systemPromptProvider(),
                    useSpeechConfig = useSpeechConfig,
                    useInputTranscription = useInputTranscription,
                    useExtendedSetup = useExtendedSetup,
                    resumptionHandle = latestResumableHandle,
                    useZeroThinking = useZeroThinking,
                    useFastVad = useFastVad
                )
                val sent = runCatching { webSocket.send(setupPayload) }.getOrDefault(false)
                if (!sent && !readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException("Failed to send Normal Live setup frame"))
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket === activeWebSocket || webSocket === stagedWebSocket || readyDeferred === setupDeferred) {
                    handleIncomingFrame(webSocket, text, readyDeferred)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val raw = bytes.utf8()
                if (webSocket === activeWebSocket || webSocket === stagedWebSocket || readyDeferred === setupDeferred) {
                    handleIncomingFrame(webSocket, raw, readyDeferred)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (terminatedGuard.compareAndSet(false, true)) {
                    handleSocketTerminated(
                        ws = webSocket,
                        code = code,
                        reason = reason,
                        isFailure = code != 1000,
                        readyDeferred = readyDeferred
                    )
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (terminatedGuard.compareAndSet(false, true)) {
                    handleSocketTerminated(
                        ws = webSocket,
                        code = code,
                        reason = reason,
                        isFailure = code != 1000,
                        readyDeferred = readyDeferred
                    )
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code ?: 1006
                val msg = buildString {
                    if (response?.code != null) append("HTTP ${response.code}: ")
                    append(t.message ?: response?.message ?: "Connection failed")
                }
                if (terminatedGuard.compareAndSet(false, true)) {
                    handleSocketTerminated(
                        ws = webSocket,
                        code = code,
                        reason = msg,
                        isFailure = true,
                        readyDeferred = readyDeferred,
                        failureCause = t
                    )
                }
            }
        }
    }

    internal fun shouldInvokeUnexpectedClose(wasReadyBeforeClose: Boolean, closeCode: Int? = null): Boolean {
        return wasReadyBeforeClose && !destroyed.get() && (closeCode == null || closeCode != 1000)
    }

    private fun handleSocketTerminated(
        ws: WebSocket,
        code: Int,
        reason: String,
        isFailure: Boolean,
        readyDeferred: CompletableDeferred<Unit>? = setupDeferred,
        failureCause: Throwable? = null
    ) {
        if (isRealtimeAudioFieldRejected(code, reason) && useRealtimeAudioField) {
            useRealtimeAudioField = false
            Log.w(TAG, "Server rejected realtimeInput.audio in Normal Live WS; switching to mediaChunks")
        }
        val wasReadyBeforeClose = readyDeferred?.isCompleted == true
        if (readyDeferred != null && !wasReadyBeforeClose) {
            readyDeferred.completeExceptionally(
                IllegalStateException(reason.ifBlank { "Socket closed ($code)" }, failureCause)
            )
        }
        if (ws === stagedWebSocket) {
            stagedWebSocket = null
            return
        }
        if (ws !== activeWebSocket) return
        activeWebSocket = null
        isSocketReady = false
        isToolResponseInFlight = false
        toolResponseInFlightSinceMs = 0L
        if (!destroyed.get()) {
            notifyConnection(connected = false, connecting = false, model = AiProviderConfig.GEMINI_TASK_LIVE_MODEL, latency = 0L)
            val summaryReason = reason.ifBlank { "Socket closed ($code)" }
            if (isFailure && code != 1000) {
                Log.w(TAG, "Normal Gemini Live WS dropped (code=$code, reason=$summaryReason)")
            }
            if (shouldInvokeUnexpectedClose(wasReadyBeforeClose, code)) {
                onSocketUnexpectedlyClosed?.invoke(summaryReason)
            }
        }
    }

    private fun triggerSilentGoAwayRotation() {
        if (destroyed.get() || isRotatingGoAway) return
        isRotatingGoAway = true
        scope.launch {
            try {
                connectMutex.withLock {
                    if (destroyed.get() || !serverGoAwayRequested) return@withLock
                    val endpoint = AiProviderConfigStore.resolveNormalLiveGeminiEndpoint()
                    val keys = endpoint.apiKeys.map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("gsk_") }
                    if (keys.isEmpty()) return@withLock
                    val key = keys[activeKeyIndex.coerceIn(0, keys.lastIndex)]
                    val oldWs = activeWebSocket
                    Log.i(TAG, "Normal Gemini Live silent goAway rotation starting...")
                    val stagedResult = openAndSetupSocketLocked(
                        wsBase = AiProviderConfig.GEMINI_LIVE_WS_V1BETA,
                        apiKey = key,
                        promoteToActive = false
                    )
                    val newWs = stagedResult.getOrNull()
                    if (newWs != null) {
                        activeWebSocket = newWs
                        stagedWebSocket = null
                        isSocketReady = true
                        serverGoAwayRequested = false
                        // Gracefully close old socket AFTER new socket has completed setup!
                        runCatching { oldWs?.close(1000, "goAway silent rotation complete") }
                        Log.i(TAG, "Normal Gemini Live silent goAway rotation COMPLETE (zero drop)")
                        notifyConnection(
                            connected = true,
                            connecting = false,
                            model = AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
                            latency = lastLatencyMs
                        )
                    } else {
                        Log.w(TAG, "Normal Gemini Live silent goAway rotation failed: ${stagedResult.exceptionOrNull()?.message}")
                    }
                }
            } finally {
                isRotatingGoAway = false
            }
        }
    }

    private fun handleIncomingFrame(
        ws: WebSocket,
        rawFrame: String,
        readyDeferred: CompletableDeferred<Unit>? = setupDeferred
    ) {
        if (rawFrame.isBlank()) return
        val root = runCatching { jsonParser.parseToJsonElement(rawFrame).jsonObject }.getOrNull() ?: return

        if (root["setupComplete"] != null) {
            readyDeferred?.complete(Unit)
            setupDeferred?.complete(Unit)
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

        val goAwayObj = root["goAway"] as? JsonObject
        if (goAwayObj != null && ws === activeWebSocket) {
            val timeLeft = (goAwayObj["timeLeft"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            serverGoAwayRequested = true
            Log.i(TAG, "Normal Gemini Live goAway received (timeLeft=$timeLeft); rotating silently")
            triggerSilentGoAwayRotation()
        }

        val errorObj = root["error"] as? JsonObject
        if (errorObj != null) {
            val errMsg = (errorObj["message"] as? JsonPrimitive)?.contentOrNull ?: rawFrame.take(220)
            readyDeferred?.completeExceptionally(IllegalStateException(errMsg))
            setupDeferred?.completeExceptionally(IllegalStateException(errMsg))
            onStatusNotice?.invoke("Gemini 4 Live error: $errMsg")
            return
        }

        // Ignore media/tool frames from a staged socket until it is promoted.
        if (ws !== activeWebSocket) return

        val toolCallObj = root["toolCall"] as? JsonObject
        val functionCallsArr = toolCallObj?.get("functionCalls") as? JsonArray
        if (functionCallsArr != null && functionCallsArr.isNotEmpty()) {
            handleIncomingToolCalls(functionCallsArr)
            return
        }

        val serverContent = root["serverContent"] as? JsonObject ?: return
        val wasInterrupted = (serverContent["interrupted"] as? JsonPrimitive)?.contentOrNull
            ?.equals("true", ignoreCase = true) == true
        if (wasInterrupted) {
            onServerInterrupted?.invoke()
        }

        val inTranscriptChunk = ((serverContent["inputTranscription"] as? JsonObject)
            ?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val outTranscriptChunk = ((serverContent["outputTranscription"] as? JsonObject)
            ?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()

        val modelTurn = serverContent["modelTurn"] as? JsonObject
        val parts = modelTurn?.get("parts") as? JsonArray
        var extractedText = ""
        if (parts != null) {
            for (partEl in parts) {
                val partObj = partEl as? JsonObject ?: continue
                val txt = (partObj["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (txt.isNotBlank()) {
                    extractedText += txt
                }
                val inlineData = partObj["inlineData"] as? JsonObject ?: continue
                val mime = (inlineData["mimeType"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val b64 = (inlineData["data"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (b64.isNotBlank() && mime.startsWith("audio/", ignoreCase = true)) {
                    val pcm = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                    if (pcm != null && pcm.isNotEmpty()) {
                        currentTurnAudioBytes += pcm.size.toLong()
                        val sampleRate = parsePcmRateFromMime(mime)
                        onIncomingServerPcmChunk?.invoke(pcm, sampleRate)
                    }
                }
            }
        }

        val hasPreviewUpdate = inTranscriptChunk.isNotBlank() || outTranscriptChunk.isNotBlank() || extractedText.isNotBlank()
        if (hasPreviewUpdate) {
            val (uPreview, aPreview) = synchronized(textLock) {
                if (inTranscriptChunk.isNotBlank()) turnInputTranscript.append(inTranscriptChunk)
                if (outTranscriptChunk.isNotBlank()) turnOutputTranscript.append(outTranscriptChunk)
                if (extractedText.isNotBlank()) turnOutputText.append(extractedText)
                val u = turnInputTranscript.toString().trim().ifBlank { lastUserPromptText }
                val a = turnOutputTranscript.toString().trim().ifBlank { turnOutputText.toString().trim() }
                u to a
            }
            onPartialTranscript?.invoke(uPreview, aPreview)
        }

        val turnComplete = (serverContent["turnComplete"] as? JsonPrimitive)?.contentOrNull
            ?.equals("true", ignoreCase = true) == true
        if (turnComplete) {
            val (finalUser, finalAi) = synchronized(textLock) {
                val u = turnInputTranscript.toString().trim().ifBlank { lastUserPromptText }
                val a = turnOutputTranscript.toString().trim().ifBlank { turnOutputText.toString().trim() }
                turnInputTranscript.clear()
                turnOutputTranscript.clear()
                turnOutputText.clear()
                lastUserPromptText = ""
                u to a
            }
            val audioBytes = currentTurnAudioBytes
            currentTurnAudioBytes = 0L
            onTurnComplete?.invoke(finalUser, finalAi, audioBytes)
        }
    }

    private fun handleIncomingToolCalls(functionCallsArr: JsonArray) {
        isToolResponseInFlight = true
        toolResponseInFlightSinceMs = System.currentTimeMillis()
        scope.launch {
            try {
                val responses = JSONArray()
                for (el in functionCallsArr) {
                    val fc = el as? JsonObject ?: continue
                    val callName = (fc["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (callName.isBlank()) continue
                    val callId = (fc["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        .ifBlank { "nrm_${System.currentTimeMillis()}_${responses.length()}" }
                    val argsObj = runCatching {
                        val raw = fc["args"]?.toString().orEmpty().ifBlank { "{}" }
                        JSONObject(raw)
                    }.getOrElse { JSONObject() }

                    val toolNotice = NormalLiveWebSocketEngine.describeNormalToolCallHindi(callName, argsObj)
                    onStatusNotice?.invoke(toolNotice)

                    val userContextSnapshot = synchronized(textLock) {
                        turnInputTranscript.toString().trim().ifBlank { lastUserPromptText }
                    }
                    val resultJsonStr = runCatching {
                        withTimeoutOrNull(TOOL_EXECUTION_TIMEOUT_MS) {
                            onExecuteToolCall(callName, argsObj, userContextSnapshot)
                        } ?: JSONObject().put("status", "timeout").put("message", "Tool timed out").toString()
                    }.getOrElse { err ->
                        JSONObject().put("status", "error").put("message", err.message ?: "Tool error").toString()
                    }
                    val resultObj = runCatching { JSONObject(resultJsonStr) }
                        .getOrElse { JSONObject().put("result", resultJsonStr) }
                    responses.put(
                        JSONObject()
                            .put("id", callId)
                            .put("name", callName)
                            .put("response", resultObj)
                    )
                }
                val ws = activeWebSocket
                if (ws != null && responses.length() > 0) {
                    val frame = JSONObject()
                        .put("toolResponse", JSONObject().put("functionResponses", responses))
                        .toString()
                    runCatching { ws.send(frame) }
                }
            } finally {
                isToolResponseInFlight = false
                toolResponseInFlightSinceMs = 0L
            }
        }
    }

    suspend fun sendTextTurn(userText: String): Result<Unit> = withContext(Dispatchers.IO) {
        val clean = userText.trim()
        if (clean.isBlank()) return@withContext Result.failure(IllegalArgumentException("Empty message"))
        if (!isConnected) {
            val connRes = connect(forceReconnect = false)
            if (connRes.isFailure) {
                return@withContext Result.failure(connRes.exceptionOrNull() ?: IllegalStateException("Connect failed"))
            }
        }
        val ws = activeWebSocket ?: return@withContext Result.failure(IllegalStateException("Normal Live WS unavailable"))
        synchronized(textLock) {
            lastUserPromptText = clean
            turnInputTranscript.clear()
            turnOutputTranscript.clear()
            turnOutputText.clear()
        }
        currentTurnAudioBytes = 0L
        val payload = buildTextTurnPayloadJson(clean)
        val sent = runCatching { ws.send(payload) }.getOrDefault(false)
        if (sent) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Failed to send message over Normal Gemini Live WS"))
        }
    }

    fun sendRealtimeAudioChunk(pcmBytes: ByteArray): Boolean {
        if (!canSendRealtimeAudioNow() || pcmBytes.isEmpty()) return false
        val ws = activeWebSocket ?: return false
        val b64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
        val payload = buildRealtimeAudioPayloadJson(b64, useRealtimeAudioField)
        return runCatching { ws.send(payload) }.getOrDefault(false)
    }

    fun sendRealtimeAudioStreamEnd(): Boolean {
        if (!isConnected) return false
        val ws = activeWebSocket ?: return false
        val payload = JSONObject()
            .put("realtimeInput", JSONObject().put("audioStreamEnd", true))
            .toString()
        return runCatching { ws.send(payload) }.getOrDefault(false)
    }

    fun disconnect() {
        isSocketReady = false
        isConnectingFlag = false
        serverGoAwayRequested = false
        isToolResponseInFlight = false
        toolResponseInFlightSinceMs = 0L
        val cur = activeWebSocket
        val stg = stagedWebSocket
        activeWebSocket = null
        stagedWebSocket = null
        closeSocketOnlyLocked(cur)
        closeSocketOnlyLocked(stg)
        notifyConnection(connected = false, connecting = false, model = "", latency = 0L)
    }

    fun destroy() {
        destroyed.set(true)
        disconnect()
        scope.cancel()
        runCatching { client.dispatcher.executorService.shutdown() }
    }

    private fun closeSocketOnlyLocked(ws: WebSocket?) {
        runCatching { ws?.close(1000, "Normal Gemini Live closed") }
    }

    private fun notifyConnection(connected: Boolean, connecting: Boolean, model: String, latency: Long) {
        AgentRuntimeState.update {
            it.copy(
                isNormalLiveWsConnected = connected,
                isNormalLiveWsConnecting = connecting,
                normalLiveWsModel = model,
                normalLiveWsLatencyMs = latency
            )
        }
        onConnectionStateChanged?.invoke(connected, connecting, model, latency)
    }

    companion object {
        private const val TAG = "NormalGeminiLiveWS"
        private const val SETUP_TIMEOUT_MS = 14_000L
        private const val TOOL_RESPONSE_GUARD_TIMEOUT_MS = 25_000L
        private const val TOOL_EXECUTION_TIMEOUT_MS = 28_000L

        internal const val NORMAL_LIVE_VOICE_HEADER = """
REAL-TIME NORMAL MODE VOICE SESSION (STRICT):
- You are running in TapMind Normal Mode on a live low-latency audio WebSocket.
- Respond directly in natural, conversational spoken Devanagari Hindi (or user's English/Hinglish).
- Keep normal replies crisp (1-3 spoken sentences) unless user asks for detailed explanation or Deep Research.
- ZERO markdown symbols (*, #, backticks), ZERO fake tool results, ZERO mention of Gemini/Google/models.
- You have FULL access to ALL Normal Mode tools (`web_search_live`, `deep_research`, `set_thinking_level`, `music_control`, `app_control`, `phone_utility`, `save_memory`). Call them silently and immediately whenever needed.
- Your audio is streamed directly to the user's speaker — NEVER repeat system status messages or retry chatter.
"""

        internal fun buildSetupPayloadJson(
            baseSystemPrompt: String,
            useSpeechConfig: Boolean = true,
            useInputTranscription: Boolean = true,
            useExtendedSetup: Boolean = true,
            resumptionHandle: String? = null,
            useZeroThinking: Boolean = true,
            useFastVad: Boolean = true
        ): String {
            val fullSystemText = NORMAL_LIVE_VOICE_HEADER.trim() + "\n\n" + baseSystemPrompt.trim()
            val generationConfig = JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("temperature", 0.35)
            if (useZeroThinking) {
                generationConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
            if (useSpeechConfig) {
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
                JSONObject().put("functionDeclarations", buildGeminiNormalFunctionDeclarations())
            )
            val setupObj = JSONObject()
                .put("model", "models/${AiProviderConfig.GEMINI_TASK_LIVE_MODEL}")
                .put("generationConfig", generationConfig)
                .put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", fullSystemText)))
                )
                .put("tools", tools)
                .put("outputAudioTranscription", JSONObject())
            if (useInputTranscription) {
                setupObj.put("inputAudioTranscription", JSONObject())
            }
            if (useFastVad) {
                setupObj.put(
                    "realtimeInputConfig",
                    JSONObject().put(
                        "automaticActivityDetection",
                        JSONObject()
                            .put("disabled", false)
                            .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                            .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                            .put("prefixPaddingMs", 100)
                            .put("silenceDurationMs", 280)
                    )
                )
            }
            if (useExtendedSetup) {
                setupObj.put(
                    "contextWindowCompression",
                    JSONObject()
                        .put("triggerTokens", 24000)
                        .put("slidingWindow", JSONObject().put("targetTokens", 12000))
                )
                val resumptionObj = JSONObject()
                if (!resumptionHandle.isNullOrBlank()) {
                    resumptionObj.put("handle", resumptionHandle.trim())
                }
                setupObj.put("sessionResumption", resumptionObj)
            }
            return JSONObject().put("setup", setupObj).toString()
        }

        /**
         * Converts all Normal Mode OpenAI-style tool schemas from [NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray]
         * into Gemini Live `functionDeclarations` so Normal Mode tool parity is 100% identical with zero duplication.
         */
        internal fun buildGeminiNormalFunctionDeclarations(): JSONArray {
            val openAiTools = NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray()
            val out = JSONArray()
            for (i in 0 until openAiTools.length()) {
                val wrapper = openAiTools.optJSONObject(i) ?: continue
                val fn = wrapper.optJSONObject("function") ?: continue
                val name = fn.optString("name").trim()
                if (name.isBlank()) continue
                val decl = JSONObject()
                    .put("name", name)
                    .put("description", fn.optString("description").trim())
                val params = fn.optJSONObject("parameters")
                if (params != null) {
                    decl.put("parameters", convertSchemaTypesToGeminiUppercase(params))
                }
                out.put(decl)
            }
            return out
        }

        private fun convertSchemaTypesToGeminiUppercase(node: JSONObject): JSONObject {
            val res = JSONObject()
            val keys = node.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = node.opt(key)
                when {
                    key == "type" && value is String -> res.put(key, value.uppercase(Locale.ROOT))
                    value is JSONObject -> res.put(key, convertSchemaTypesToGeminiUppercase(value))
                    value is JSONArray -> {
                        val copy = JSONArray()
                        for (idx in 0 until value.length()) {
                            val item = value.opt(idx)
                            if (item is JSONObject) {
                                copy.put(convertSchemaTypesToGeminiUppercase(item))
                            } else {
                                copy.put(item)
                            }
                        }
                        res.put(key, copy)
                    }
                    else -> res.put(key, value)
                }
            }
            return res
        }

        internal fun buildTextTurnPayloadJson(userText: String): String {
            return JSONObject().put(
                "clientContent",
                JSONObject()
                    .put(
                        "turns",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", userText)))
                        )
                    )
                    .put("turnComplete", true)
            ).toString()
        }

        internal fun buildRealtimeAudioPayloadJson(
            base64Pcm: String,
            useAudioField: Boolean = true
        ): String {
            val chunk = JSONObject()
                .put("mimeType", "audio/pcm;rate=16000")
                .put("data", base64Pcm)
            val realtime = if (useAudioField) {
                JSONObject().put("audio", chunk)
            } else {
                JSONObject().put("mediaChunks", JSONArray().put(chunk))
            }
            return JSONObject().put("realtimeInput", realtime).toString()
        }

        internal fun isRealtimeAudioFieldRejected(code: Int, reason: String): Boolean {
            if (reason.isBlank()) return false
            val lower = reason.lowercase(Locale.ROOT)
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
            return isFieldError && (
                lower.contains("realtimeinput.audio") ||
                    lower.contains("realtime_input.audio") ||
                    ((lower.contains("realtimeinput") || lower.contains("realtime_input")) && lower.contains("audio"))
                )
        }

        internal fun parsePcmRateFromMime(mimeType: String): Int {
            val m = Regex("""rate=(\d+)""").find(mimeType)
            return m?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(8000, 48000) ?: 24000
        }

        private fun buildOrderedKeyIndices(size: Int, preferred: Int): List<Int> {
            if (size <= 0) return emptyList()
            val safe = preferred.coerceIn(0, size - 1)
            return buildList {
                add(safe)
                for (i in 0 until size) {
                    if (i != safe) add(i)
                }
            }
        }
    }
}
