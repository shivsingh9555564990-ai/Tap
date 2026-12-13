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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException

data class NormalLiveConnectInfo(
    val connected: Boolean,
    val modelName: String,
    val latencyMs: Long,
    val googleSearchEnabled: Boolean,
    val fallbackNote: String = ""
)

/**
 * Persistent single-connect Gemini Live Bidirectional WebSocket Engine for Normal AI Mode.
 *
 * Connects ONCE via Firebase AI Logic `liveModel` (`LiveSession`) with:
 *  - Guaranteed Live Google & Web Search via non-reserved `web_search_live(query)` tool
 *    backed by Dual-Tier `TapMindLiveGoogleSearchEngine` (Firebase `Tool.googleSearch()` +
 *    direct real-time Google News RSS & DuckDuckGo Web Search fallback!)
 *  - Zero-Hardcoding AI Live-Search Rescue Gate: if the Live WS model ever replies that live info
 *    is unavailable without calling the tool, automatically fetches real-time web results and answers!
 *  - Long-Term Personal Memory injection + `[MEMORY_SAVE: Key=Value]` extraction
 *  - Continuous multi-turn session kept open until user explicitly taps Disconnect
 *  - Transparent `LiveServerGoAway` auto-reconnect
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

    @Volatile
    private var liveSession: LiveSession? = null

    @Volatile
    private var receiverJob: Job? = null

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

    val isConnected: Boolean
        get() = isConnectedFlag && liveSession != null && !(liveSession?.isClosed() ?: true)

    val connectedModel: String
        get() = activeModelName

    val connectLatencyMs: Long
        get() = lastConnectLatencyMs

    val isGoogleSearchActive: Boolean
        get() = activeGoogleSearchEnabled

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
     * Opens a single persistent Gemini Live WebSocket session that remains active across all turns
     * until `disconnect()` is explicitly called.
     */
    suspend fun connect(forceReconnect: Boolean = false): NormalLiveConnectInfo = withContext(Dispatchers.IO) {
        sessionMutex.withLock {
            if (!forceReconnect && isConnected && !goAwayPending) {
                return@withContext NormalLiveConnectInfo(
                    connected = true,
                    modelName = activeModelName,
                    latencyMs = lastConnectLatencyMs,
                    googleSearchEnabled = activeGoogleSearchEnabled
                )
            }

            closeInternal()
            if (TapMindDirectAiFallback.shouldPreferDirectUserKey(context)) {
                return@withContext NormalLiveConnectInfo(
                    connected = false,
                    modelName = AiProviderConfigStore.current().shortBadgeLabel(),
                    latencyMs = 0L,
                    googleSearchEnabled = true,
                    fallbackNote = if (TapMindDirectAiFallback.hasUserDirectApiKey()) {
                        "Direct API Key active (instant HTTPS mode)"
                    } else {
                        TapMindDirectAiFallback.missingSetupGuidanceHindi()
                    }
                )
            }
            val memoryContext = runCatching { chatRepository.getFormattedPersonalMemories(30) }.getOrDefault("")
            val recentHistory = runCatching { chatRepository.getRecentNormalConversationForAi(8) }.getOrDefault("")
            val systemPrompt = buildSystemPrompt(memoryContext, recentHistory)

            val errors = mutableListOf<String>()
            for (candidateModel in LIVE_CANDIDATE_MODELS) {
                // Prioritize non-reserved `web_search_live` tool first (backed by Dual-Tier Firebase + Live Web!),
                // followed by built-in `Tool.googleSearch()`, then plain Live WS (which still has the AI rescue gate!).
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
                        activeGoogleSearchEnabled = true // Guaranteed via tool + live rescue gate
                        goAwayPending = false
                        startReceiveLoop(session)

                        // Firebase SDK already awaits setupComplete inside connect(); wait only 450ms
                        // to catch immediate server rejection/close frames without wasting 7.5 seconds!
                        val ready = runCatching {
                            withTimeout(450L) { setupDeferred.await() }
                        }.getOrDefault(!session.isClosed())

                        if (ready && !session.isClosed()) {
                            val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                            lastConnectLatencyMs = latency
                            isConnectedFlag = true
                            Log.i(TAG, "Normal Live WS connected: $candidateModel ($probeLabel) in ${latency}ms")
                            return@withContext NormalLiveConnectInfo(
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
                        Log.w(TAG, "Normal Live WS probe failed ($candidateModel/$probeLabel): $msg")
                        closeInternal()
                        if (msg.contains("not found", ignoreCase = true) || msg.contains("404")) {
                            break
                        }
                    }
                }
            }

            Log.w(TAG, "All Live WS models unavailable, will use Firebase AI Stream fallback: ${errors.takeLast(3)}")
            NormalLiveConnectInfo(
                connected = false,
                modelName = "Firebase AI Live Stream",
                latencyMs = 0L,
                googleSearchEnabled = true,
                fallbackNote = errors.lastOrNull().orEmpty().take(120)
            )
        }
    }

    /**
     * Sends a user turn (voice transcript or typed message) through the open persistent WebSocket
     * and streams partial text live to the UI until `turnComplete`.
     * Automatically intercepts `web_search_live` tool calls AND runs a zero-hardcoding AI rescue gate
     * if the Live model ever fails to answer a live/real-time query!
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
            if (!isConnected || goAwayPending) {
                val info = connect(forceReconnect = goAwayPending)
                if (!info.connected) {
                    return@withContext fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
                }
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

                // Generous 45s timeout to allow mid-turn live web search tool round-trip cleanly
                var rawReply = withTimeout(45_000L) { deferred.await() }.trim()
                activeTurnDeferred = null
                activeTurnPartialCallback = null
                onLiveSearchStatus?.invoke("")

                if (rawReply.isBlank()) {
                    return@withContext fallbackNormalEngine.respondToUser(cleanInput, translatorDirection)
                }

                // GUARANTEED ZERO-HARDCODING LIVE WEB SEARCH RESCUE GATE:
                // If Live WS did not ground via search (or search returned empty) AND the draft reply
                // failed/refused to provide requested live/real-time info, immediately fetch real-time
                // live web results (Tier-1 Google Search + Tier-2 Google News RSS & DuckDuckGo Web)
                // and synthesize the verified live answer while keeping the Live WebSocket open!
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

                return@withContext NormalAiTurnResult(
                    displayText = finalReply,
                    spokenText = finalReply,
                    spokenLanguageTag = spokenLang,
                    savedMemories = extractedMemories,
                    modelUsed = "⚡ Live WS ($activeModelName$searchTag)",
                    usedLiveSearch = activeTurnSearchSucceeded
                )
            } catch (e: CancellationException) {
                activeTurnDeferred = null
                activeTurnPartialCallback = null
                onLiveSearchStatus?.invoke("")
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Live WS turn error (${e.message}), falling back smoothly to Firebase AI stream")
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
            Log.i(TAG, "Normal Live WS explicitly disconnected by user.")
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
    }

    fun destroy() {
        runCatching { engineScope.cancel() }
    }

    companion object {
        private const val TAG = "NormalLiveWsEngine"

        val LIVE_CANDIDATE_MODELS = listOf(
            "gemini-4-live",
            "gemini-3.1-flash-live-preview",
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-live-2.5-flash-preview"
        )

        private fun isPredominantlyAsciiEnglish(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            if (letters.isEmpty()) return false
            val devanagariCount = letters.count { it in '\u0900'..'\u097F' }
            return devanagariCount == 0
        }
    }
}
