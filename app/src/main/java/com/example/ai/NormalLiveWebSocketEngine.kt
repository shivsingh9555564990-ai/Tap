package com.example.ai

import android.content.Context
import android.util.Log
import com.example.agent.TranslatorDirection
import com.example.data.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class NormalLiveConnectInfo(
    val connected: Boolean,
    val modelName: String,
    val latencyMs: Long,
    val googleSearchEnabled: Boolean,
    val fallbackNote: String = ""
)

/**
 * Dedicated Persistent Bidirectional Live WebSocket Tunnel for **Normal AI Mode**.
 *
 * Strictly locked to:
 * - Direct Gemini API Key (`AIza...` / `AQ....`) — ZERO Firebase, ZERO Groq, ZERO REST chat!
 * - Single Model: `gemini-4-live` over `BidiGenerateContent` WebSocket.
 * - Independent & Always-On: Connects on tap OR auto-pairs on first Normal Mode message, stays open
 *   permanently across all replies, auto-reconnects transparently on `goAway` / socket drop, and
 *   never disconnects unless the user explicitly taps Disconnect / Stop.
 */
class NormalLiveWebSocketEngine(
    private val context: Context,
    private val chatRepository: ChatRepository
) {
    private val sessionMutex = Mutex()
    private val turnMutex = Mutex()
    private var engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var directBidiWs: WebSocket? = null

    @Volatile
    private var directBidiChannel: Channel<String>? = null

    @Volatile
    private var directBidiCloseError: Throwable? = null

    @Volatile
    private var activeProviderFingerprint: String = ""

    @Volatile
    private var activeModelName: String = AiProviderConfig.LIVE_MODEL_ID

    @Volatile
    private var activeGoogleSearchEnabled: Boolean = true

    @Volatile
    private var lastConnectLatencyMs: Long = 0L

    @Volatile
    private var isConnectedFlag: Boolean = false

    @Volatile
    private var goAwayPending: Boolean = false

    @Volatile
    private var activeTurnUsedGoogleSearch: Boolean = false

    @Volatile
    private var activeTurnSearchSucceeded: Boolean = false

    @Volatile
    var onLiveSearchStatus: ((String) -> Unit)? = null

    @Volatile
    var onPhoneUtilityCall: (suspend (action: String, minutes: Int?, label: String?, direction: String?) -> String)? = null

    @Volatile
    var onSaveMemoryCall: (suspend (key: String, value: String) -> Unit)? = null

    private val isDirectBidiAlive: Boolean
        get() = directBidiWs != null && directBidiCloseError == null

    val isConnected: Boolean
        get() = isConnectedFlag && isDirectBidiAlive

    val connectedModel: String
        get() = activeModelName

    val connectLatencyMs: Long
        get() = lastConnectLatencyMs

    val isGoogleSearchActive: Boolean
        get() = activeGoogleSearchEnabled

    private fun computeEndpointFingerprint(endpoint: ResolvedProviderEndpoint): String {
        return "${endpoint.primaryApiKey.takeLast(8)}|${AiProviderConfig.LIVE_MODEL_ID}"
    }

    private fun buildSystemPrompt(memoryContext: String, recentHistory: String): String {
        return buildString {
            appendLine("You are TapMind Live AI — a fast, natural, real-time Indian voice & chat AI companion on the user's TapMind Smart Band and phone.")
            appendLine("LIVE SESSION RULES:")
            appendLine("1. Respond naturally and helpfully in clean Devanagari Hindi (or fluent English/Hinglish matching the user's language). Adapt response length freely to the user's need — keep casual chat natural, and provide COMPLETE, thorough, full-detail answers (entire schedules, complete lists, full explanations, step-by-step guides) whenever the user asks for details or complete information! Never artificially shorten or refuse details.")
            appendLine("2. Keep text clean without cluttered markdown symbols (*, **, #, backticks) so voice output sounds completely natural.")
            appendLine("3. MANDATORY LIVE WEB & GOOGLE SEARCH TOOL (`${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}`): You have a real-time live web search tool `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)` connected directly to Live Google Search & Google News! Whenever the user asks about today's live matches/cricket/sports scores, exam timetables/datesheets, live news, today's weather, current prices, recent events, or ANY real-time/external fact, ALWAYS call `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)` FIRST using a complete English query.")
            appendLine("4. LONG-TERM PERSONAL MEMORY TOOL (`save_memory(key, value)`): Whenever the user shares a lasting personal fact (name, exam/class, goal, city, school/college, preferences, or asks you to remember something), call `save_memory(key, value)` directly (you may also emit [MEMORY_SAVE: Key=Value] if needed).")
            appendLine("5. PHONE UTILITIES TOOL (`phone_utility(action, minutes, label, direction)`): You have live phone utilities via `phone_utility`: use `get_time_date_battery_band` for current clock time/date/phone battery/Bluetooth band status, `set_study_timer` / `cancel_study_timer` for timers & alarms, `stop_alarm` to stop a ringing alarm, `trigger_sos` for emergency SOS alerts to saved contacts, `switch_translator` (`HI_TO_EN`, `EN_TO_HI`, `OFF`), and `start_lecture_recording` / `stop_lecture_recording` for lecture notes recording. Only call `phone_utility` when the user actually wants that device utility — NEVER misfire on general knowledge questions like 'what is battery chemistry' or 'what is time travel'!")
            appendLine("6. PHONE & APP AUTOMATION TASKS (REDIRECT TO TASK MODE): You are Normal AI for free chat, questions, advice, study help, live web search, and phone utilities — you do NOT automate phone screens, open external apps, send WhatsApp/SMS messages, dial phone calls, or change device settings directly. Whenever the user asks you to perform a real mobile/app/call/UI task, politely tell them in their language (Hindi/Hinglish/English) to switch to Task Mode (the Task tab) so TapMind can execute that phone task for them. Answer everything else normally and completely!")
            if (memoryContext.isNotBlank()) {
                appendLine("\nSAVED LONG-TERM PERSONAL MEMORIES:")
                appendLine(memoryContext)
            }
            if (recentHistory.isNotBlank()) {
                appendLine("\nRECENT NORMAL AI CONVERSATION CONTEXT:")
                appendLine(recentHistory.take(4000))
            }
        }
    }

    /**
     * Opens the persistent `gemini-4-live` Bidirectional WebSocket tunnel for Normal Mode.
     */
    suspend fun connect(
        forceReconnect: Boolean = false,
        @Suppress("UNUSED_PARAMETER") forceLiveWebSocket: Boolean = true
    ): NormalLiveConnectInfo = withContext(Dispatchers.IO) {
        sessionMutex.withLock {
            val endpoint = AiProviderConfigStore.resolveEndpoint()
            val fingerprint = computeEndpointFingerprint(endpoint)

            if (!forceReconnect && isConnected && !goAwayPending && activeProviderFingerprint == fingerprint) {
                return@withLock NormalLiveConnectInfo(
                    connected = true,
                    modelName = activeModelName,
                    latencyMs = lastConnectLatencyMs,
                    googleSearchEnabled = activeGoogleSearchEnabled
                )
            }

            closeInternal()

            if (endpoint.apiKeys.isEmpty()) {
                return@withLock NormalLiveConnectInfo(
                    connected = false,
                    modelName = AiProviderConfig.LIVE_MODEL_ID,
                    latencyMs = 0L,
                    googleSearchEnabled = true,
                    fallbackNote = TapMindDirectAiFallback.missingSetupGuidanceHindi()
                )
            }

            return@withLock connectDirectGemini4LiveWsLocked(endpoint, fingerprint)
        }
    }

    private suspend fun connectDirectGemini4LiveWsLocked(
        endpoint: ResolvedProviderEndpoint,
        fingerprint: String
    ): NormalLiveConnectInfo {
        val activeIdx = endpoint.selectedKeyIndex.coerceIn(0, endpoint.apiKeys.lastIndex)
        val orderedKeys = buildList {
            add(endpoint.apiKeys[activeIdx])
            endpoint.apiKeys.forEachIndexed { idx, k -> if (idx != activeIdx) add(k) }
        }

        val memoryContext = runCatching { chatRepository.getFormattedPersonalMemories(30) }.getOrDefault("")
        val recentHistory = runCatching { chatRepository.getRecentNormalConversationForAi(8) }.getOrDefault("")
        val systemPrompt = buildSystemPrompt(memoryContext, recentHistory)

        val modelId = AiProviderConfig.LIVE_MODEL_ID
        val modalities = listOf("AUDIO", "TEXT")
        val errors = mutableListOf<String>()

        for (apiKey in orderedKeys) {
            val wsUrls = TapMindDirectAiFallback.buildBidiWebSocketUrls(apiKey)
            for (wsUrl in wsUrls) {
                for (modality in modalities) {
                    for (includeCompression in listOf(true, false)) {
                        val startMs = System.currentTimeMillis()
                        try {
                            val ok = openSingleDirectBidiSocketLocked(
                                apiKey = apiKey,
                                wsUrl = wsUrl,
                                modelId = modelId,
                                modality = modality,
                                includeCompression = includeCompression,
                                systemPrompt = systemPrompt
                            )
                            if (ok) {
                                val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                                lastConnectLatencyMs = latency
                                activeModelName = modelId
                                activeProviderFingerprint = fingerprint
                                activeGoogleSearchEnabled = true
                                isConnectedFlag = true
                                goAwayPending = false
                                Log.i(TAG, "Normal Mode $modelId Live WS CONNECTED ($modality, comp=$includeCompression) in ${latency}ms")
                                return NormalLiveConnectInfo(
                                    connected = true,
                                    modelName = modelId,
                                    latencyMs = latency,
                                    googleSearchEnabled = true
                                )
                            }
                        } catch (ce: CancellationException) {
                            closeInternal()
                            throw ce
                        } catch (t: Throwable) {
                            val msg = t.message.orEmpty().take(120)
                            errors.add("$modelId[$modality]: $msg")
                            Log.w(TAG, "Normal Mode $modelId Live WS probe failed ($modality/comp=$includeCompression): $msg")
                            closeInternal()
                            if (msg.contains("401") || msg.contains("api key not valid", ignoreCase = true)) {
                                break
                            }
                        }
                    }
                }
            }
        }

        activeModelName = modelId
        activeProviderFingerprint = fingerprint
        return NormalLiveConnectInfo(
            connected = false,
            modelName = modelId,
            latencyMs = 0L,
            googleSearchEnabled = true,
            fallbackNote = errors.lastOrNull().orEmpty().ifBlank {
                "Gemini 4 Live WebSocket connect nahi ho paya — Settings mein Gemini API key check karein."
            }
        )
    }

    private suspend fun openSingleDirectBidiSocketLocked(
        apiKey: String,
        wsUrl: String,
        modelId: String,
        modality: String,
        includeCompression: Boolean,
        systemPrompt: String
    ): Boolean {
        closeInternal()
        val channel = Channel<String>(Channel.UNLIMITED)
        val openDeferred = CompletableDeferred<Boolean>()
        directBidiCloseError = null
        directBidiChannel = channel

        val request = Request.Builder()
            .url(wsUrl)
            .header("x-goog-api-key", apiKey)
            .build()

        val ws = directWsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openDeferred.complete(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                channel.trySend(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                channel.trySend(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code ?: 0
                val err = IOException("Bidi WS failure${if (code > 0) " ($code)" else ""}: ${t.message ?: response?.message ?: "closed"}", t)
                directBidiCloseError = err
                if (!openDeferred.isCompleted) openDeferred.completeExceptionally(err)
                channel.close(err)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                val err = IOException("Bidi WS closing ($code): $reason")
                directBidiCloseError = err
                if (!openDeferred.isCompleted) openDeferred.completeExceptionally(err)
                channel.close(err)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val err = IOException("Bidi WS closed ($code): $reason")
                directBidiCloseError = err
                if (!openDeferred.isCompleted) openDeferred.completeExceptionally(err)
                channel.close(err)
            }
        })
        directBidiWs = ws

        withTimeout(8_000L) { openDeferred.await() }

        val setupJson = buildJsonObject {
            put(
                "setup",
                buildJsonObject {
                    put("model", "models/${modelId.removePrefix("models/")}")
                    put(
                        "generationConfig",
                        buildJsonObject {
                            put("temperature", 0.45)
                            put("responseModalities", buildJsonArray { add(JsonPrimitive(modality)) })
                        }
                    )
                    if (modality == "AUDIO") {
                        put("outputAudioTranscription", buildJsonObject {})
                    }
                    if (includeCompression) {
                        put(
                            "contextWindowCompression",
                            buildJsonObject {
                                put("triggerTokens", 104_857)
                                put(
                                    "slidingWindow",
                                    buildJsonObject { put("targetTokens", 52_428) }
                                )
                            }
                        )
                    }
                    put(
                        "systemInstruction",
                        buildJsonObject {
                            put("parts", buildJsonArray { add(buildJsonObject { put("text", systemPrompt) }) })
                        }
                    )
                    put(
                        "tools",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put(
                                        "functionDeclarations",
                                        buildJsonArray {
                                            add(
                                                buildJsonObject {
                                                    put("name", TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
                                                    put(
                                                        "description",
                                                        "Search live Google Search & News for real-time facts, matches, schedules, weather, news, or prices."
                                                    )
                                                    put(
                                                        "parameters",
                                                        buildJsonObject {
                                                            put("type", "OBJECT")
                                                            put(
                                                                "properties",
                                                                buildJsonObject {
                                                                    put(
                                                                        "query",
                                                                        buildJsonObject {
                                                                            put("type", "STRING")
                                                                            put("description", "Complete English search query")
                                                                        }
                                                                    )
                                                                }
                                                            )
                                                            put(
                                                                "required",
                                                                buildJsonArray { add(JsonPrimitive("query")) }
                                                            )
                                                        }
                                                    )
                                                }
                                            )
                                            add(
                                                buildJsonObject {
                                                    put("name", "phone_utility")
                                                    put(
                                                        "description",
                                                        "Run phone/band utilities: get_time_date_battery_band, set_study_timer, cancel_study_timer, stop_alarm, trigger_sos, switch_translator, start_lecture_recording, stop_lecture_recording."
                                                    )
                                                    put(
                                                        "parameters",
                                                        buildJsonObject {
                                                            put("type", "OBJECT")
                                                            put(
                                                                "properties",
                                                                buildJsonObject {
                                                                    put(
                                                                        "action",
                                                                        buildJsonObject {
                                                                            put("type", "STRING")
                                                                            put(
                                                                                "enum",
                                                                                buildJsonArray {
                                                                                    listOf(
                                                                                        "get_time_date_battery_band",
                                                                                        "set_study_timer",
                                                                                        "cancel_study_timer",
                                                                                        "stop_alarm",
                                                                                        "trigger_sos",
                                                                                        "switch_translator",
                                                                                        "start_lecture_recording",
                                                                                        "stop_lecture_recording"
                                                                                    ).forEach { add(JsonPrimitive(it)) }
                                                                                }
                                                                            )
                                                                        }
                                                                    )
                                                                    put("minutes", buildJsonObject { put("type", "INTEGER") })
                                                                    put("label", buildJsonObject { put("type", "STRING") })
                                                                    put("direction", buildJsonObject { put("type", "STRING") })
                                                                }
                                                            )
                                                            put("required", buildJsonArray { add(JsonPrimitive("action")) })
                                                        }
                                                    )
                                                }
                                            )
                                            add(
                                                buildJsonObject {
                                                    put("name", "save_memory")
                                                    put(
                                                        "description",
                                                        "Save a lasting personal user fact (name, exam, goal, city, preference) to long-term memory."
                                                    )
                                                    put(
                                                        "parameters",
                                                        buildJsonObject {
                                                            put("type", "OBJECT")
                                                            put(
                                                                "properties",
                                                                buildJsonObject {
                                                                    put("key", buildJsonObject { put("type", "STRING") })
                                                                    put("value", buildJsonObject { put("type", "STRING") })
                                                                }
                                                            )
                                                            put(
                                                                "required",
                                                                buildJsonArray {
                                                                    add(JsonPrimitive("key"))
                                                                    add(JsonPrimitive("value"))
                                                                }
                                                            )
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                    )
                                }
                            )
                        }
                    )
                }
            )
        }

        if (!ws.send(setupJson.toString())) {
            throw IOException("Failed sending Bidi setup frame")
        }

        val setupOk = withTimeout(8_000L) {
            while (true) {
                val raw = channel.receiveCatching()
                if (raw.isClosed) {
                    throw raw.exceptionOrNull() ?: directBidiCloseError ?: IOException("Bidi setup rejected")
                }
                val msg = raw.getOrNull().orEmpty()
                if (msg.contains("setupComplete", ignoreCase = true)) {
                    return@withTimeout true
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        return setupOk && directBidiCloseError == null
    }

    /**
     * Sends a user turn strictly through Normal Mode's persistent `gemini-4-live` WebSocket tunnel.
     * Auto-pairs immediately on the first message and auto-reconnects transparently if needed!
     */
    suspend fun sendTurnAndAwaitReply(
        userMessage: String,
        translatorDirection: TranslatorDirection = TranslatorDirection.OFF,
        onPartialText: (String) -> Unit = {}
    ): NormalAiTurnResult = withContext(Dispatchers.IO) {
        val cleanInput = userMessage.trim()
        if (cleanInput.isBlank()) {
            return@withContext NormalAiTurnResult(
                displayText = "कृपया कुछ बोलिए या लिखिए।",
                spokenText = "कृपया कुछ बोलिए या लिखिए।"
            )
        }

        val effectivePrompt = when (translatorDirection) {
            TranslatorDirection.HI_TO_EN ->
                "TRANSLATE STRICTLY TO NATURAL ENGLISH (output ONLY the English translation with zero extra notes):\n$cleanInput"
            TranslatorDirection.EN_TO_HI ->
                "TRANSLATE STRICTLY TO NATURAL DEVANAGARI HINDI (output ONLY the Hindi translation with zero extra notes):\n$cleanInput"
            TranslatorDirection.OFF -> cleanInput
        }

        turnMutex.withLock {
            val endpoint = AiProviderConfigStore.resolveEndpoint()
            if (endpoint.apiKeys.isEmpty()) {
                throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
            }
            val fingerprint = computeEndpointFingerprint(endpoint)

            if (isConnected && activeProviderFingerprint != fingerprint) {
                sessionMutex.withLock { closeInternal() }
            }

            if (!isConnected || goAwayPending) {
                val info = connect(forceReconnect = goAwayPending, forceLiveWebSocket = true)
                if (!info.connected) {
                    throw IllegalStateException(
                        info.fallbackNote.ifBlank { TapMindDirectAiFallback.missingSetupGuidanceHindi() }
                    )
                }
            }

            var lastErr: Throwable? = null
            for (attempt in 1..2) {
                try {
                    return@withContext sendTurnViaDirectBidiWsLocked(
                        rawUserInput = cleanInput,
                        wirePrompt = effectivePrompt,
                        translatorDirection = translatorDirection,
                        onPartialText = onPartialText
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Normal Mode ${AiProviderConfig.LIVE_MODEL_ID} WS turn attempt $attempt failed (${t.message}); re-pairing tunnel...")
                    val info = connect(forceReconnect = true, forceLiveWebSocket = true)
                    if (!info.connected) break
                }
            }
            throw IllegalStateException(
                "Gemini 4 Live WebSocket error: ${lastErr?.message ?: "Connection failed"}",
                lastErr
            )
        }
    }

    private suspend fun sendTurnViaDirectBidiWsLocked(
        rawUserInput: String,
        wirePrompt: String,
        translatorDirection: TranslatorDirection,
        onPartialText: (String) -> Unit
    ): NormalAiTurnResult {
        val ws = directBidiWs ?: throw IOException("Normal Bidi WS not connected")
        val channel = directBidiChannel ?: throw IOException("Normal Bidi WS channel missing")
        if (directBidiCloseError != null) {
            isConnectedFlag = false
            throw directBidiCloseError!!
        }

        // Drain any stale idle frames before sending the new turn
        while (channel.tryReceive().isSuccess) {
            // discard stale heartbeat/idle frames
        }

        activeTurnUsedGoogleSearch = false
        activeTurnSearchSucceeded = false
        val turnBuffer = StringBuilder()

        val userMsgJson = buildJsonObject {
            put(
                "clientContent",
                buildJsonObject {
                    put(
                        "turns",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put("parts", buildJsonArray { add(buildJsonObject { put("text", wirePrompt) }) })
                                }
                            )
                        }
                    )
                    put("turnComplete", true)
                }
            )
        }
        if (!ws.send(userMsgJson.toString())) {
            throw IOException("Direct Bidi WS send failed")
        }

        val rawReply = try {
            withTimeout(45_000L) {
                while (true) {
                    val recv = channel.receiveCatching()
                    if (recv.isClosed) {
                        val partial = turnBuffer.toString().trim()
                        if (partial.isNotBlank()) return@withTimeout partial
                        throw recv.exceptionOrNull() ?: directBidiCloseError ?: IOException("Direct Bidi WS closed")
                    }
                    val frame = recv.getOrNull().orEmpty()
                    if (frame.isBlank()) continue
                    val root = runCatching { jsonParser.parseToJsonElement(frame).jsonObject }.getOrNull() ?: continue

                    if (root.containsKey("goAway")) {
                        goAwayPending = true
                    }

                    val toolCallObj = root["toolCall"]?.jsonObject
                    val functionCalls = toolCallObj?.get("functionCalls")?.jsonArray
                    if (!functionCalls.isNullOrEmpty()) {
                        val responseArr = buildJsonArray {
                            for (fcEl in functionCalls) {
                                val fc = fcEl.jsonObject
                                val callId = fc["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                val callName = fc["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                val argsObj = fc["args"]?.jsonObject
                                if (callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                    callName == "google_search"
                                ) {
                                    val query = argsObj?.get("query")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                                        .ifBlank { rawUserInput }
                                    activeTurnUsedGoogleSearch = true
                                    onLiveSearchStatus?.invoke("🌐 Live Google Search: $query...")
                                    runCatching { onPartialText("🌐 Google Search कर रहा हूँ: \"$query\"...") }
                                    val searchRes = TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                                    activeTurnSearchSucceeded = searchRes.succeeded && searchRes.groundedViaWeb
                                    onLiveSearchStatus?.invoke("")
                                    add(
                                        buildJsonObject {
                                            if (callId.isNotBlank()) put("id", callId)
                                            put("name", callName)
                                            put(
                                                "response",
                                                buildJsonObject {
                                                    put("status", if (searchRes.succeeded) "ok" else "error")
                                                    put("query", query)
                                                    put("results", searchRes.toToolPayloadText())
                                                }
                                            )
                                        }
                                    )
                                } else if (callName == "phone_utility") {
                                    val utilAction = argsObj?.get("action")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                                    val minutesArg = argsObj?.get("minutes")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toInt()
                                    val labelArg = argsObj?.get("label")?.jsonPrimitive?.contentOrNull?.trim()
                                    val dirArg = argsObj?.get("direction")?.jsonPrimitive?.contentOrNull?.trim()
                                    val utilOutcome = runCatching {
                                        onPhoneUtilityCall?.invoke(utilAction, minutesArg, labelArg, dirArg)
                                            ?: "Utility handler unavailable"
                                    }.getOrElse { "Error: ${it.message}" }
                                    add(
                                        buildJsonObject {
                                            if (callId.isNotBlank()) put("id", callId)
                                            put("name", callName)
                                            put(
                                                "response",
                                                buildJsonObject {
                                                    put("status", "ok")
                                                    put("action", utilAction)
                                                    put("result", utilOutcome)
                                                }
                                            )
                                        }
                                    )
                                } else if (callName == "save_memory") {
                                    val memKey = argsObj?.get("key")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                                    val memVal = argsObj?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                                    if (memKey.isNotBlank() && memVal.isNotBlank()) {
                                        runCatching { onSaveMemoryCall?.invoke(memKey, memVal) }
                                    }
                                    add(
                                        buildJsonObject {
                                            if (callId.isNotBlank()) put("id", callId)
                                            put("name", callName)
                                            put(
                                                "response",
                                                buildJsonObject {
                                                    put("status", "saved")
                                                    put("key", memKey)
                                                    put("value", memVal)
                                                }
                                            )
                                        }
                                    )
                                } else {
                                    add(
                                        buildJsonObject {
                                            if (callId.isNotBlank()) put("id", callId)
                                            put("name", callName)
                                            put("response", buildJsonObject { put("status", "unsupported_tool") })
                                        }
                                    )
                                }
                            }
                        }
                        turnBuffer.setLength(0)
                        val toolRespFrame = buildJsonObject {
                            put(
                                "toolResponse",
                                buildJsonObject {
                                    put("functionResponses", responseArr)
                                }
                            )
                        }
                        ws.send(toolRespFrame.toString())
                        continue
                    }

                    val serverContent = root["serverContent"]?.jsonObject ?: continue
                    val outTrans = serverContent["outputTranscription"]?.jsonObject
                        ?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (outTrans.isNotEmpty()) {
                        turnBuffer.append(outTrans)
                        val preview = TapMindNormalAiEngine.extractAndStripMemoryDirectives(turnBuffer.toString()).first
                        runCatching { onPartialText(preview) }
                    } else {
                        val parts = serverContent["modelTurn"]?.jsonObject?.get("parts")?.jsonArray
                        var appended = false
                        parts?.forEach { p ->
                            val txt = p.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            if (txt.isNotEmpty()) {
                                turnBuffer.append(txt)
                                appended = true
                            }
                        }
                        if (appended) {
                            val preview = TapMindNormalAiEngine.extractAndStripMemoryDirectives(turnBuffer.toString()).first
                            runCatching { onPartialText(preview) }
                        }
                    }

                    val turnComplete = serverContent["turnComplete"]?.jsonPrimitive?.booleanOrNull == true
                    if (turnComplete) {
                        val done = turnBuffer.toString().trim()
                        if (done.isNotBlank()) return@withTimeout done
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                ""
            }
        } finally {
            onLiveSearchStatus?.invoke("")
        }

        if (rawReply.isBlank()) {
            throw IOException("Empty response from ${AiProviderConfig.LIVE_MODEL_ID} WebSocket")
        }

        if (translatorDirection != TranslatorDirection.OFF) {
            val cleanTranslation = rawReply.trim()
            val spokenLang = if (translatorDirection == TranslatorDirection.HI_TO_EN) "en-IN" else "hi-IN"
            return NormalAiTurnResult(
                displayText = "🌐 ${translatorDirection.label}\n$cleanTranslation",
                spokenText = cleanTranslation,
                spokenLanguageTag = spokenLang,
                modelUsed = "⚡ ${AiProviderConfig.LIVE_MODEL_ID} WS • Translator"
            )
        }

        return finalizeLiveWsReply(rawUserInput, rawReply, onPartialText)
    }

    private suspend fun finalizeLiveWsReply(
        cleanInput: String,
        initialRawReply: String,
        onPartialText: (String) -> Unit
    ): NormalAiTurnResult {
        var rawReply = initialRawReply
        if (!activeTurnSearchSucceeded) {
            val recentChatCtx = runCatching {
                chatRepository.getRecentNormalConversationForAi(8)
            }.getOrDefault("")
            val rescueEval = TapMindLiveGoogleSearchEngine.evaluateIfReplyNeedsLiveWebRescue(
                userMessage = cleanInput,
                draftReply = rawReply,
                recentConversation = recentChatCtx
            )
            if (rescueEval.needsLiveSearch) {
                val rescueQuery = rescueEval.searchQuery.ifBlank { cleanInput }
                Log.i(TAG, "Live Web Rescue triggered for '$cleanInput' -> query='$rescueQuery' (${rescueEval.reason})")
                onLiveSearchStatus?.invoke("🌐 Live Google Search: $rescueQuery...")
                runCatching { onPartialText("🌐 लाइव जानकारी खोज रहा हूँ: \"$rescueQuery\"...") }
                val liveSearchRes = TapMindLiveGoogleSearchEngine.searchLiveGoogle(rescueQuery)
                onLiveSearchStatus?.invoke("")
                if (liveSearchRes.succeeded && liveSearchRes.summaryText.isNotBlank()) {
                    val rescuedReply = TapMindLiveGoogleSearchEngine.synthesizeLiveReplyForUser(
                        userMessage = cleanInput,
                        searchResult = liveSearchRes,
                        recentConversation = recentChatCtx
                    ).trim()
                    if (rescuedReply.isNotBlank()) {
                        rawReply = rescuedReply
                        activeTurnUsedGoogleSearch = true
                        activeTurnSearchSucceeded = true
                    }
                }
            }
        }

        val (cleanedReply, extractedMemories) = TapMindNormalAiEngine.extractAndStripMemoryDirectives(rawReply)
        for ((k, v) in extractedMemories) {
            runCatching {
                chatRepository.savePersonalMemory(factKey = k, factValue = v, category = "Live AI")
            }
        }

        val finalReply = cleanedReply.ifBlank { rawReply }
        val spokenLang = if (isPredominantlyAsciiEnglish(finalReply)) "en-IN" else "hi-IN"
        val searchTag = when {
            activeTurnSearchSucceeded -> " • 🌐 Live Search ✓"
            activeGoogleSearchEnabled -> " • Live Search Ready"
            else -> ""
        }

        return NormalAiTurnResult(
            displayText = finalReply,
            spokenText = finalReply,
            spokenLanguageTag = spokenLang,
            savedMemories = extractedMemories,
            modelUsed = "⚡ ${AiProviderConfig.LIVE_MODEL_ID} WS ($searchTag)",
            usedLiveSearch = activeTurnSearchSucceeded
        )
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        sessionMutex.withLock {
            closeInternal()
            Log.i(TAG, "Normal Mode Gemini 4 Live WS explicitly disconnected.")
        }
    }

    fun disconnectAsync() {
        engineScope.launch {
            runCatching { disconnect() }
        }
    }

    private fun closeInternal() {
        isConnectedFlag = false
        goAwayPending = false
        onLiveSearchStatus?.invoke("")
        val ws = directBidiWs
        directBidiWs = null
        if (ws != null) {
            runCatching { ws.close(1000, "Normal disconnect") }
        }
        runCatching { directBidiChannel?.close() }
        directBidiChannel = null
        directBidiCloseError = null
    }

    fun destroy() {
        closeInternal()
        runCatching { engineScope.cancel() }
    }

    companion object {
        private const val TAG = "NormalLiveWsEngine"

        private val jsonParser = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private val directWsClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        val LIVE_CANDIDATE_MODELS = listOf(AiProviderConfig.LIVE_MODEL_ID)
        val DIRECT_LIVE_CANDIDATE_MODELS = listOf(AiProviderConfig.LIVE_MODEL_ID)

        private fun isPredominantlyAsciiEnglish(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            if (letters.isEmpty()) return false
            val devanagariCount = letters.count { it in '\u0900'..'\u097F' }
            return devanagariCount == 0
        }
    }
}
