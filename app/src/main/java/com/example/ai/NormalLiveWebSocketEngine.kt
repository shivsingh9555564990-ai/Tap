package com.example.ai

import android.content.Context
import android.util.Log
import com.example.agent.TranslatorDirection
import com.example.data.ChatRepository
import com.google.firebase.Firebase
import com.google.firebase.ai.LiveGenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AudioTranscriptionConfig
import com.google.firebase.ai.type.ContextWindowCompressionConfig
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.LiveServerContent
import com.google.firebase.ai.type.LiveServerGoAway
import com.google.firebase.ai.type.LiveServerMessage
import com.google.firebase.ai.type.LiveServerSetupComplete
import com.google.firebase.ai.type.LiveServerToolCall
import com.google.firebase.ai.type.LiveServerToolCallCancellation
import com.google.firebase.ai.type.LiveSession
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.SlidingWindow
import com.google.firebase.ai.type.TextPart
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.liveGenerationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
import java.io.IOException
import java.util.concurrent.TimeUnit

data class NormalLiveConnectInfo(
    val connected: Boolean,
    val modelName: String,
    val latencyMs: Long,
    val googleSearchEnabled: Boolean,
    val fallbackNote: String = ""
)

/**
 * Persistent single-connect Live Bidirectional WebSocket Engine for Normal AI Mode.
 *
 * Strictly honors the 3 isolated provider roots with ZERO cross-mixing:
 *  1. Firebase Free 🔥: Opens ONE persistent Firebase AI Logic LiveSession WebSocket ONLY when
 *     Auto/Live model is active or user taps Connect Live WS. Standard non-live models use fast HTTPS.
 *  2. My Gemini Key 🔑: Opens ONE real OkHttp BidiGenerateContent WebSocket directly against
 *     `generativelanguage.googleapis.com` when a Live/Bidi model is active or user taps Connect Live WS.
 *     Standard non-live Gemini models (e.g. `gemini-2.5-flash`, `gemini-2.5-pro`, `gemini-3.5-*`) use
 *     direct HTTPS without forcing WebSocket!
 *  3. My Groq Key ⚡: Never forces WebSocket; routes directly over fast Groq HTTP/2 pipe.
 *
 * Includes `web_search_live(query)` real-time Google Search tool + Zero-Hardcoding Live-Search Rescue Gate
 * + Long-Term Personal Memory injection (`[MEMORY_SAVE: Key=Value]`).
 */
@OptIn(PublicPreviewAPI::class)
class NormalLiveWebSocketEngine(
    private val context: Context,
    private val chatRepository: ChatRepository
) {
    private val fallbackNormalEngine by lazy { TapMindNormalAiEngine(context, chatRepository) }

    private val sessionMutex = Mutex()
    private val turnMutex = Mutex()
    private var engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Backend A: Firebase AI Logic LiveSession (STRICTLY for FIREBASE_FREE mode)
    @Volatile
    private var liveSession: LiveSession? = null

    @Volatile
    private var receiverJob: Job? = null

    // Backend B: Direct Gemini API Key OkHttp Bidi WebSocket (STRICTLY for GEMINI_LIVE_WEBSOCKET mode)
    @Volatile
    private var directBidiWs: WebSocket? = null

    @Volatile
    private var directBidiChannel: Channel<String>? = null

    @Volatile
    private var directBidiCloseError: Throwable? = null

    @Volatile
    private var activeProviderFingerprint: String = ""

    @Volatile
    private var activeModelName: String = LIVE_CANDIDATE_MODELS.first()

    @Volatile
    private var activeGoogleSearchEnabled: Boolean = true

    @Volatile
    private var lastConnectLatencyMs: Long = 0L

    @Volatile
    private var isConnectedFlag: Boolean = false

    @Volatile
    private var goAwayPending: Boolean = false

    @Volatile
    private var setupCompleteDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var activeTurnDeferred: CompletableDeferred<String>? = null

    @Volatile
    private var activeTurnPartialCallback: ((String) -> Unit)? = null

    @Volatile
    private var activeTurnUsedGoogleSearch: Boolean = false

    @Volatile
    private var activeTurnSearchSucceeded: Boolean = false

    @Volatile
    var onLiveSearchStatus: ((String) -> Unit)? = null

    private val activeTurnBuffer = StringBuilder()

    private val isFirebaseSessionAlive: Boolean
        get() = liveSession != null && !(liveSession?.isClosed() ?: true)

    private val isDirectBidiAlive: Boolean
        get() = directBidiWs != null && directBidiCloseError == null

    val isConnected: Boolean
        get() = isConnectedFlag && (isFirebaseSessionAlive || isDirectBidiAlive)

    val connectedModel: String
        get() = activeModelName

    val connectLatencyMs: Long
        get() = lastConnectLatencyMs

    val isGoogleSearchActive: Boolean
        get() = activeGoogleSearchEnabled

    private fun computeEndpointFingerprint(endpoint: ResolvedProviderEndpoint): String {
        return "${endpoint.mode.name}|${endpoint.primaryApiKey.takeLast(8)}|${endpoint.selectedModel}"
    }

    private fun buildSystemPrompt(memoryContext: String, recentHistory: String): String {
        return buildString {
            appendLine("You are TapMind Live AI — a fast, natural, real-time Indian voice & chat AI companion on the user's TapMind Smart Band and phone.")
            appendLine("LIVE SESSION RULES:")
            appendLine("1. Respond naturally and helpfully in clean Devanagari Hindi (or fluent English/Hinglish matching the user's language). Adapt response length freely to the user's need — keep casual chat natural, and provide COMPLETE, thorough, full-detail answers (entire schedules, complete lists, full explanations, step-by-step guides) whenever the user asks for details or complete information! Never artificially shorten or refuse details.")
            appendLine("2. Keep text clean without cluttered markdown symbols (*, **, #, backticks) so voice output sounds completely natural.")
            appendLine("3. MANDATORY LIVE WEB & GOOGLE SEARCH TOOL (`${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}`): You have a real-time live web search tool `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)` connected directly to Live Google Search & Google News! Whenever the user asks about today's live matches/cricket/sports scores, exam timetables/datesheets, live news, today's weather, current prices, recent events, or ANY real-time/external fact (including follow-ups like 'tum btao' or 'poora btao'), ALWAYS call `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)` FIRST using a complete English query. NEVER tell the user to check another website without searching first!")
            appendLine("4. LONG-TERM PERSONAL MEMORY: Whenever the user shares a lasting personal fact (name, exam/class, goal, city, school/college, preferences, or says remember this), emit a tag on a new line at the very end: [MEMORY_SAVE: Key=Value].")
            if (memoryContext.isNotBlank()) {
                appendLine("\nSAVED LONG-TERM PERSONAL MEMORIES:")
                appendLine(memoryContext)
            }
            if (recentHistory.isNotBlank()) {
                appendLine("\nRECENT NORMAL AI CONVERSATION CONTEXT:")
                appendLine(recentHistory.take(900))
            }
        }
    }

    private enum class ToolProbeMode {
        FUNCTION_WEB_SEARCH,
        BUILTIN_GOOGLE_SEARCH,
        NONE
    }

    private fun buildLiveModel(
        modelId: String,
        modality: ResponseModality,
        toolMode: ToolProbeMode,
        systemPrompt: String
    ): LiveGenerativeModel {
        val toolsList = when (toolMode) {
            ToolProbeMode.FUNCTION_WEB_SEARCH -> listOf(
                Tool.functionDeclarations(listOf(TapMindLiveGoogleSearchEngine.buildWebSearchToolDeclaration()))
            )
            ToolProbeMode.BUILTIN_GOOGLE_SEARCH -> listOf(Tool.googleSearch())
            ToolProbeMode.NONE -> null
        }
        return Firebase.ai(backend = GenerativeBackend.googleAI()).liveModel(
            modelName = modelId,
            generationConfig = liveGenerationConfig {
                temperature = 0.45f
                responseModality = modality
                if (modality == ResponseModality.AUDIO) {
                    outputAudioTranscription = AudioTranscriptionConfig()
                }
                contextWindowCompression = ContextWindowCompressionConfig(
                    slidingWindow = SlidingWindow()
                )
            },
            tools = toolsList,
            systemInstruction = content("system") {
                text(systemPrompt)
            }
        )
    }

    /**
     * Opens ONE persistent Live WebSocket session strictly for the active provider root.
     * When `forceLiveWebSocket = true` (user tapped Connect Live WS), auto-selects the highest
     * available Live model for that root! When `forceLiveWebSocket = false` and user chose a
     * standard non-live model (e.g. `gemini-2.5-flash`, `gemini-2.5-pro`, Groq), does NOT force WS.
     */
    suspend fun connect(
        forceReconnect: Boolean = false,
        forceLiveWebSocket: Boolean = false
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

            when (endpoint.mode) {
                AiProviderMode.GROQ_LIVE_PIPE -> {
                    val label = endpoint.selectedModel.ifBlank { "Groq Fast Pipe ⚡" }
                    activeModelName = label
                    activeProviderFingerprint = fingerprint
                    return@withLock NormalLiveConnectInfo(
                        connected = false,
                        modelName = label,
                        latencyMs = 0L,
                        googleSearchEnabled = true,
                        fallbackNote = if (endpoint.apiKeys.isNotEmpty()) {
                            "Groq Fast HTTP/2 Pipe active (no WebSocket required)"
                        } else {
                            TapMindDirectAiFallback.missingSetupGuidanceHindi()
                        }
                    )
                }

                AiProviderMode.GEMINI_LIVE_WEBSOCKET -> {
                    if (endpoint.apiKeys.isEmpty()) {
                        return@withLock NormalLiveConnectInfo(
                            connected = false,
                            modelName = "Gemini Key Missing",
                            latencyMs = 0L,
                            googleSearchEnabled = true,
                            fallbackNote = TapMindDirectAiFallback.missingSetupGuidanceHindi()
                        )
                    }
                    val wantLiveWs = forceLiveWebSocket || endpoint.useGeminiLiveWebSocket
                    if (!wantLiveWs) {
                        val stdModel = endpoint.selectedModel.ifBlank { "Gemini Direct API" }
                        activeModelName = stdModel
                        activeProviderFingerprint = fingerprint
                        return@withLock NormalLiveConnectInfo(
                            connected = false,
                            modelName = stdModel,
                            latencyMs = 0L,
                            googleSearchEnabled = true,
                            fallbackNote = "Standard Gemini model ($stdModel) active via fast HTTPS"
                        )
                    }
                    return@withLock connectDirectGeminiKeyBidiWsLocked(endpoint, fingerprint)
                }

                AiProviderMode.FIREBASE_FREE -> {
                    if (!TapMindDirectAiFallback.isFirebaseReady()) {
                        return@withLock NormalLiveConnectInfo(
                            connected = false,
                            modelName = "Firebase Offline",
                            latencyMs = 0L,
                            googleSearchEnabled = true,
                            fallbackNote = TapMindDirectAiFallback.missingSetupGuidanceHindi()
                        )
                    }
                    val wantLiveWs = forceLiveWebSocket || endpoint.useGeminiLiveWebSocket
                    if (!wantLiveWs) {
                        val stdModel = endpoint.selectedModel.ifBlank { "Firebase Gemini" }
                        activeModelName = stdModel
                        activeProviderFingerprint = fingerprint
                        return@withLock NormalLiveConnectInfo(
                            connected = false,
                            modelName = stdModel,
                            latencyMs = 0L,
                            googleSearchEnabled = true,
                            fallbackNote = "Standard Firebase model ($stdModel) active"
                        )
                    }
                    return@withLock connectFirebaseLiveWsLocked(endpoint, fingerprint)
                }
            }
        }
    }

    private suspend fun connectFirebaseLiveWsLocked(
        endpoint: ResolvedProviderEndpoint,
        fingerprint: String
    ): NormalLiveConnectInfo {
        val memoryContext = runCatching { chatRepository.getFormattedPersonalMemories(30) }.getOrDefault("")
        val recentHistory = runCatching { chatRepository.getRecentNormalConversationForAi(8) }.getOrDefault("")
        val systemPrompt = buildSystemPrompt(memoryContext, recentHistory)

        val candidates = buildList {
            val chosen = endpoint.selectedModel.trim()
            if (chosen.isNotBlank() && GeminiDirectKeyLiveEngine.isBidiOnlyModel(chosen)) {
                add(chosen)
            }
            addAll(LIVE_CANDIDATE_MODELS)
        }.distinct()

        val errors = mutableListOf<String>()
        for (candidateModel in candidates) {
            val probes = listOf(
                Triple(ResponseModality.TEXT, ToolProbeMode.FUNCTION_WEB_SEARCH, "TEXT+WebSearchLive"),
                Triple(ResponseModality.AUDIO, ToolProbeMode.FUNCTION_WEB_SEARCH, "AUDIO+WebSearchLive"),
                Triple(ResponseModality.TEXT, ToolProbeMode.BUILTIN_GOOGLE_SEARCH, "TEXT+BuiltinSearch"),
                Triple(ResponseModality.AUDIO, ToolProbeMode.BUILTIN_GOOGLE_SEARCH, "AUDIO+BuiltinSearch"),
                Triple(ResponseModality.TEXT, ToolProbeMode.NONE, "TEXT"),
                Triple(ResponseModality.AUDIO, ToolProbeMode.NONE, "AUDIO")
            )
            for ((modality, toolMode, probeLabel) in probes) {
                val startMs = System.currentTimeMillis()
                try {
                    val model = buildLiveModel(candidateModel, modality, toolMode, systemPrompt)
                    val session = model.connect()
                    val setupDeferred = CompletableDeferred<Boolean>()
                    setupCompleteDeferred = setupDeferred
                    liveSession = session
                    activeModelName = candidateModel
                    activeProviderFingerprint = fingerprint
                    activeGoogleSearchEnabled = true
                    goAwayPending = false
                    startReceiveLoop(session)

                    val ready = runCatching {
                        withTimeout(450L) { setupDeferred.await() }
                    }.getOrDefault(!session.isClosed())

                    if (ready && !session.isClosed()) {
                        val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                        lastConnectLatencyMs = latency
                        isConnectedFlag = true
                        Log.i(TAG, "Firebase Normal Live WS connected: $candidateModel ($probeLabel) in ${latency}ms")
                        return NormalLiveConnectInfo(
                            connected = true,
                            modelName = candidateModel,
                            latencyMs = latency,
                            googleSearchEnabled = true
                        )
                    } else {
                        errors.add("$candidateModel[$probeLabel]: handshake closed")
                        closeInternal()
                    }
                } catch (e: CancellationException) {
                    closeInternal()
                    throw e
                } catch (e: Throwable) {
                    val msg = e.message.orEmpty().take(100)
                    errors.add("$candidateModel[$probeLabel]: $msg")
                    Log.w(TAG, "Firebase Normal Live WS probe failed ($candidateModel/$probeLabel): $msg")
                    closeInternal()
                    if (msg.contains("not found", ignoreCase = true) || msg.contains("404")) {
                        break
                    }
                }
            }
        }

        Log.w(TAG, "Firebase Live WS unavailable, using Firebase AI stream: ${errors.takeLast(3)}")
        return NormalLiveConnectInfo(
            connected = false,
            modelName = endpoint.selectedModel.ifBlank { "Firebase AI Stream" },
            latencyMs = 0L,
            googleSearchEnabled = true,
            fallbackNote = errors.lastOrNull().orEmpty().take(120)
        )
    }

    /**
     * Opens ONE real OkHttp Bidirectional WebSocket (`BidiGenerateContent`) using the user's own
     * Google AI Studio Gemini API Key (`AIza...`) for Live/Native-Audio models!
     */
    private suspend fun connectDirectGeminiKeyBidiWsLocked(
        endpoint: ResolvedProviderEndpoint,
        fingerprint: String
    ): NormalLiveConnectInfo {
        val activeIdx = endpoint.selectedKeyIndex.coerceIn(0, endpoint.apiKeys.lastIndex)
        val orderedKeys = buildList {
            add(endpoint.apiKeys[activeIdx])
            endpoint.apiKeys.forEachIndexed { idx, k -> if (idx != activeIdx) add(k) }
        }.filter { GeminiDirectKeyLiveEngine.supportsGenerativeLanguageBidi(it) }

        if (orderedKeys.isEmpty()) {
            val stdLabel = endpoint.selectedModel.ifBlank { "Vertex Express Gemini" }
            activeModelName = stdLabel
            activeProviderFingerprint = fingerprint
            return NormalLiveConnectInfo(
                connected = false,
                modelName = stdLabel,
                latencyMs = 0L,
                googleSearchEnabled = true,
                fallbackNote = "Express API key uses fast direct HTTPS ($stdLabel)"
            )
        }

        val discovered = runCatching {
            GeminiDirectKeyLiveEngine.fetchLiveGeminiModels(
                apiKeys = endpoint.apiKeys,
                selectedKeyIndex = activeIdx,
                forceRefresh = false
            ).models
        }.getOrDefault(emptyList())

        val candidates = buildList {
            val chosen = endpoint.selectedModel.trim()
            if (chosen.isNotBlank() && GeminiDirectKeyLiveEngine.isBidiOnlyModel(chosen)) {
                add(chosen)
            }
            GeminiDirectKeyLiveEngine.findHighestLiveModel(discovered)?.let { add(it) }
            discovered.filter { GeminiDirectKeyLiveEngine.isBidiOnlyModel(it) }.forEach { add(it) }
            addAll(DIRECT_LIVE_CANDIDATE_MODELS)
        }.distinct()

        val memoryContext = runCatching { chatRepository.getFormattedPersonalMemories(30) }.getOrDefault("")
        val recentHistory = runCatching { chatRepository.getRecentNormalConversationForAi(8) }.getOrDefault("")
        val systemPrompt = buildSystemPrompt(memoryContext, recentHistory)

        val errors = mutableListOf<String>()
        for (apiKey in orderedKeys) {
            for (candidateModel in candidates) {
                val modalitiesToTry = if (candidateModel.contains("native-audio", ignoreCase = true)) {
                    listOf("AUDIO", "TEXT")
                } else {
                    listOf("TEXT", "AUDIO")
                }
                for (modality in modalitiesToTry) {
                    val startMs = System.currentTimeMillis()
                    try {
                        val ok = openSingleDirectBidiSocketLocked(
                            apiKey = apiKey,
                            modelId = candidateModel,
                            modality = modality,
                            systemPrompt = systemPrompt
                        )
                        if (ok) {
                            val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                            lastConnectLatencyMs = latency
                            activeModelName = candidateModel
                            activeProviderFingerprint = fingerprint
                            activeGoogleSearchEnabled = true
                            isConnectedFlag = true
                            goAwayPending = false
                            Log.i(TAG, "Direct Gemini Key Live WS CONNECTED: $candidateModel ($modality) in ${latency}ms")
                            return NormalLiveConnectInfo(
                                connected = true,
                                modelName = candidateModel,
                                latencyMs = latency,
                                googleSearchEnabled = true
                            )
                        }
                    } catch (ce: CancellationException) {
                        closeInternal()
                        throw ce
                    } catch (t: Throwable) {
                        val msg = t.message.orEmpty().take(100)
                        errors.add("$candidateModel[$modality]: $msg")
                        Log.w(TAG, "Direct Gemini Live WS probe failed ($candidateModel/$modality): $msg")
                        closeInternal()
                        if (msg.contains("not found", ignoreCase = true) || msg.contains("404")) {
                            break
                        }
                    }
                }
            }
        }

        val fallbackLabel = endpoint.selectedModel.ifBlank {
            discovered.firstOrNull { !GeminiDirectKeyLiveEngine.isBidiOnlyModel(it) } ?: "Gemini Direct API"
        }
        activeModelName = fallbackLabel
        activeProviderFingerprint = fingerprint
        return NormalLiveConnectInfo(
            connected = false,
            modelName = fallbackLabel,
            latencyMs = 0L,
            googleSearchEnabled = true,
            fallbackNote = errors.lastOrNull().orEmpty().take(120)
        )
    }

    private suspend fun openSingleDirectBidiSocketLocked(
        apiKey: String,
        modelId: String,
        modality: String,
        systemPrompt: String
    ): Boolean {
        closeInternal()
        val channel = Channel<String>(Channel.UNLIMITED)
        val openDeferred = CompletableDeferred<Boolean>()
        directBidiCloseError = null
        directBidiChannel = channel

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(url).build()

        val ws = directWsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openDeferred.complete(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                channel.trySend(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                channel.trySend(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val err = IOException("Bidi WS failure: ${t.message ?: response?.message ?: "closed"}", t)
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

        // Wait for setupComplete frame
        val setupOk = withTimeout(6_000L) {
            val raw = channel.receiveCatching()
            if (raw.isClosed) {
                throw raw.exceptionOrNull() ?: directBidiCloseError ?: IOException("Bidi setup rejected")
            }
            val msg = raw.getOrNull().orEmpty()
            msg.contains("setupComplete", ignoreCase = true)
        }
        return setupOk && directBidiCloseError == null
    }

    /**
     * Sends a user turn through the active Normal Mode tunnel:
     * - If Firebase Live WS or Direct Gemini Key Live WS is connected for the active provider, streams over that single WS!
     * - If the active provider/model is a standard non-live model (e.g. `gemini-2.5-flash`, `gemini-2.5-pro`, Groq),
     *   routes straight to `fallbackNormalEngine.respondToUser(...)` WITHOUT forcing WebSocket!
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

        if (translatorDirection != TranslatorDirection.OFF) {
            return@withContext fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
        }

        turnMutex.withLock {
            val endpoint = AiProviderConfigStore.resolveEndpoint()
            val fingerprint = computeEndpointFingerprint(endpoint)

            // If user changed provider/key/model in Settings, close the old provider's WS cleanly!
            if (isConnected && activeProviderFingerprint != fingerprint) {
                sessionMutex.withLock { closeInternal() }
            }

            // SMART NON-FORCED WS RULE:
            // Only auto-connect WebSocket if the active endpoint actually uses a Live WS model.
            // If user picked a standard model (e.g. gemini-2.5-flash / gemini-2.5-pro / Groq) and did NOT
            // open a Live WS session, go straight to fast HTTPS without wasting time on WebSocket!
            if (!isConnected) {
                if (!endpoint.useGeminiLiveWebSocket) {
                    return@withContext fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
                }
                val info = connect(forceReconnect = false, forceLiveWebSocket = false)
                if (!info.connected) {
                    return@withContext fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
                }
            } else if (goAwayPending) {
                val info = connect(forceReconnect = true, forceLiveWebSocket = true)
                if (!info.connected) {
                    return@withContext fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
                }
            }

            if (isDirectBidiAlive) {
                return@withContext sendTurnViaDirectBidiWsLocked(cleanInput, translatorDirection, onPartialText)
            }

            val session = liveSession
            if (session == null || session.isClosed()) {
                return@withContext fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
            }

            try {
                synchronized(activeTurnBuffer) {
                    activeTurnBuffer.setLength(0)
                }
                activeTurnUsedGoogleSearch = false
                activeTurnSearchSucceeded = false
                val deferred = CompletableDeferred<String>()
                activeTurnDeferred = deferred
                activeTurnPartialCallback = onPartialText

                session.send(
                    content = content("user") { text(cleanInput) },
                    turnComplete = true
                )

                var rawReply = withTimeout(45_000L) { deferred.await() }.trim()
                activeTurnDeferred = null
                activeTurnPartialCallback = null
                onLiveSearchStatus?.invoke("")

                if (rawReply.isBlank()) {
                    return@withContext fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
                }

                return@withContext finalizeLiveWsReply(cleanInput, rawReply, onPartialText)
            } catch (e: CancellationException) {
                activeTurnDeferred = null
                activeTurnPartialCallback = null
                onLiveSearchStatus?.invoke("")
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Firebase Live WS turn error (${e.message}), falling back smoothly")
                activeTurnDeferred = null
                activeTurnPartialCallback = null
                onLiveSearchStatus?.invoke("")
                if (liveSession?.isClosed() == true) {
                    isConnectedFlag = false
                }
                return@withContext fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
            }
        }
    }

    private suspend fun sendTurnViaDirectBidiWsLocked(
        cleanInput: String,
        translatorDirection: TranslatorDirection,
        onPartialText: (String) -> Unit
    ): NormalAiTurnResult {
        val ws = directBidiWs
        val channel = directBidiChannel
        if (ws == null || channel == null || directBidiCloseError != null) {
            isConnectedFlag = false
            return fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
        }
        return try {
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
                                        put("parts", buildJsonArray { add(buildJsonObject { put("text", cleanInput) }) })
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

            val rawReply = withTimeout(45_000L) {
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

                    // Handle real-time `web_search_live` tool calls over Direct Gemini Key Bidi WS!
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
                                        .ifBlank { cleanInput }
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

            onLiveSearchStatus?.invoke("")
            if (rawReply.isBlank()) {
                fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
            } else {
                finalizeLiveWsReply(cleanInput, rawReply, onPartialText)
            }
        } catch (ce: CancellationException) {
            onLiveSearchStatus?.invoke("")
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Direct Gemini Key Live WS turn error (${t.message}), falling back to Direct Gemini REST")
            onLiveSearchStatus?.invoke("")
            isConnectedFlag = false
            fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
        }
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
            modelUsed = "⚡ Live WS ($activeModelName$searchTag)",
            usedLiveSearch = activeTurnSearchSucceeded
        )
    }

    private fun startReceiveLoop(session: LiveSession) {
        receiverJob?.cancel()
        if (!engineScope.coroutineContext[Job]!!.isActive) {
            engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        receiverJob = engineScope.launch {
            try {
                session.receive()
                    .catch { err ->
                        Log.w(TAG, "Normal Live WS receive stream error: ${err.message}")
                        handleDisconnect(err)
                    }
                    .collect { message ->
                        handleServerMessage(session, message)
                    }
                handleDisconnect(IOException("Live WebSocket stream ended"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                handleDisconnect(e)
            }
        }
    }

    private fun handleServerMessage(session: LiveSession, message: LiveServerMessage) {
        when (message) {
            is LiveServerSetupComplete -> {
                setupCompleteDeferred?.complete(true)
            }
            is LiveServerGoAway -> {
                Log.w(TAG, "Normal Live WS GoAway received (${message.timeLeft}); will auto-reconnect next turn.")
                goAwayPending = true
            }
            is LiveServerToolCall -> {
                setupCompleteDeferred?.complete(true)
                val calls = message.functionCalls
                if (calls.isNotEmpty()) {
                    engineScope.launch {
                        val responses = mutableListOf<FunctionResponsePart>()
                        for (call in calls) {
                            if (call.name == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                call.name == "google_search"
                            ) {
                                val query = call.args["query"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                                activeTurnUsedGoogleSearch = true
                                val displayQuery = query.ifBlank { "Live Web" }
                                Log.i(TAG, "Normal Live WS invoked ${call.name}('$displayQuery')")
                                onLiveSearchStatus?.invoke("🌐 Live Google Search: $displayQuery...")
                                runCatching {
                                    activeTurnPartialCallback?.invoke("🌐 Google Search कर रहा हूँ: \"$displayQuery\"...")
                                }
                                val searchResult = TapMindLiveGoogleSearchEngine.searchLiveGoogle(displayQuery)
                                activeTurnSearchSucceeded = searchResult.succeeded && searchResult.groundedViaWeb
                                onLiveSearchStatus?.invoke("")
                                responses.add(
                                    FunctionResponsePart(
                                        name = call.name,
                                        response = JsonObject(
                                            mapOf(
                                                "status" to JsonPrimitive(if (searchResult.succeeded) "ok" else "error"),
                                                "query" to JsonPrimitive(displayQuery),
                                                "results" to JsonPrimitive(searchResult.toToolPayloadText())
                                            )
                                        ),
                                        id = call.id
                                    )
                                )
                            } else {
                                responses.add(
                                    FunctionResponsePart(
                                        name = call.name,
                                        response = JsonObject(mapOf("status" to JsonPrimitive("unsupported_tool"))),
                                        id = call.id
                                    )
                                )
                            }
                        }
                        if (responses.isNotEmpty() && !session.isClosed()) {
                            synchronized(activeTurnBuffer) {
                                activeTurnBuffer.setLength(0)
                            }
                            runCatching {
                                session.sendFunctionResponse(responses)
                            }.onFailure { err ->
                                Log.w(TAG, "Failed sending web_search_live FunctionResponse: ${err.message}")
                            }
                        }
                    }
                }
            }
            is LiveServerToolCallCancellation -> {
                onLiveSearchStatus?.invoke("")
            }
            is LiveServerContent -> {
                setupCompleteDeferred?.complete(true)
                val chunkText = buildString {
                    val transcription = message.outputTranscription?.text.orEmpty()
                    if (transcription.isNotEmpty()) {
                        append(transcription)
                    } else {
                        message.content?.parts?.forEach { part ->
                            if (part is TextPart && part.text.isNotEmpty()) {
                                append(part.text)
                            }
                        }
                    }
                }
                if (chunkText.isNotEmpty()) {
                    val currentSnapshot = synchronized(activeTurnBuffer) {
                        activeTurnBuffer.append(chunkText)
                        activeTurnBuffer.toString()
                    }
                    runCatching {
                        val preview = TapMindNormalAiEngine.extractAndStripMemoryDirectives(currentSnapshot).first
                        activeTurnPartialCallback?.invoke(preview)
                    }
                }
                if (message.turnComplete) {
                    val completedText = synchronized(activeTurnBuffer) {
                        activeTurnBuffer.toString().trim()
                    }
                    if (completedText.isNotBlank()) {
                        activeTurnDeferred?.complete(completedText)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun handleDisconnect(cause: Throwable) {
        isConnectedFlag = false
        setupCompleteDeferred?.complete(false)
        onLiveSearchStatus?.invoke("")
        val partial = synchronized(activeTurnBuffer) { activeTurnBuffer.toString().trim() }
        val deferred = activeTurnDeferred
        if (deferred != null && !deferred.isCompleted) {
            if (partial.isNotBlank()) {
                deferred.complete(partial)
            } else {
                deferred.completeExceptionally(cause)
            }
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        sessionMutex.withLock {
            closeInternal()
            Log.i(TAG, "Normal Live WS explicitly disconnected.")
        }
    }

    fun disconnectAsync() {
        engineScope.launch {
            runCatching { disconnect() }
        }
    }

    private suspend fun closeInternal() {
        isConnectedFlag = false
        goAwayPending = false
        onLiveSearchStatus?.invoke("")
        setupCompleteDeferred?.complete(false)
        setupCompleteDeferred = null
        activeTurnPartialCallback = null
        activeTurnDeferred?.cancel()
        activeTurnDeferred = null
        receiverJob?.cancel()
        receiverJob = null
        val session = liveSession
        liveSession = null
        if (session != null) {
            runCatching { session.stopReceiving() }
            runCatching { session.close() }
        }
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
                .build()
        }

        val LIVE_CANDIDATE_MODELS = listOf(
            "gemini-4-live",
            "gemini-3.1-flash-live-preview",
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-live-2.5-flash-preview"
        )

        val DIRECT_LIVE_CANDIDATE_MODELS = listOf(
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-live-2.5-flash-preview",
            "gemini-2.0-flash-live-001",
            "gemini-3.1-flash-live-preview"
        )

        private fun isPredominantlyAsciiEnglish(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            if (letters.isEmpty()) return false
            val devanagariCount = letters.count { it in '\u0900'..'\u097F' }
            return devanagariCount == 0
        }
    }
}
