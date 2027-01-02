package com.example.ai

import android.content.Context
import android.util.Log
import com.example.agent.TranslatorDirection
import com.example.data.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

data class NormalLiveConnectInfo(
    val connected: Boolean,
    val modelName: String,
    val latencyMs: Long,
    val googleSearchEnabled: Boolean,
    val fallbackNote: String = ""
)

enum class NormalTurnStage {
    PREPARING,
    CONNECTING_SERVER,
    CONNECTED_SERVER,
    REQUEST_SENT_WAITING,
    GENERATING_WAIT,
    RECEIVING_REPLY,
    TOOL_RUNNING,
    RETRYING,
    SWITCHING_KEY,
    REPLY_READY,
    ERROR
}

/**
 * Dedicated Non-Streaming Groq REST Engine for **Normal AI Mode**.
 *
 * Strictly optimized for instant real-mobile speed:
 * - Uses STRICTLY the user's dynamically selected Groq model (`AiProviderConfigStore.resolveEndpoint().selectedModel`).
 * - ZERO Gemini, ZERO WebSocket, ZERO streaming, ZERO audio modality downloads, ZERO hidden 2nd rescue call!
 * - Function calling (`web_search_live`, `app_control`, `save_memory`, `phone_utility`) with real in-app execution.
 * - Full complete response delivered in one shot.
 */
class NormalLiveWebSocketEngine(
    @Suppress("UNUSED_PARAMETER") private val context: Context,
    private val chatRepository: ChatRepository
) {
    private val sessionMutex = Mutex()
    private val turnMutex = Mutex()

    @Volatile
    private var activeModelName: String = AiProviderConfigStore.resolveEndpoint().selectedModel

    @Volatile
    private var activeGoogleSearchEnabled: Boolean = true

    @Volatile
    private var lastConnectLatencyMs: Long = 0L

    @Volatile
    private var isConnectedFlag: Boolean = false

    @Volatile
    private var activeTurnUsedGoogleSearch: Boolean = false

    @Volatile
    private var activeTurnSearchSucceeded: Boolean = false

    @Volatile
    var onLiveSearchStatus: ((String) -> Unit)? = null

    @Volatile
    var onPhoneUtilityCall: (suspend (action: String, minutes: Int?, label: String?, direction: String?) -> String)? = null

    @Volatile
    var onAppControlCall: (suspend (category: String, action: String, params: JSONObject) -> String)? = null

    @Volatile
    var onSaveMemoryCall: (suspend (key: String, value: String) -> Unit)? = null

    @Volatile
    var onGetMusicStatusSnapshot: (() -> String)? = null

    @Volatile
    var onLifecycleStatus: ((stage: NormalTurnStage, displayLine: String, spokenHindi: String) -> Unit)? = null

    private fun emitLifecycle(
        stage: NormalTurnStage,
        displayLine: String,
        spokenHindi: String
    ) {
        runCatching { onLifecycleStatus?.invoke(stage, displayLine, spokenHindi) }
    }

    private suspend fun <T> withNetworkAndWaitNarration(
        providerLabel: String,
        isFollowUpRound: Boolean,
        block: (onNetworkEvent: (String) -> Unit) -> T
    ): T = coroutineScope {
        val receivedHeaders = AtomicBoolean(false)
        val emittedConnecting = AtomicBoolean(false)
        val emittedConnected = AtomicBoolean(false)
        val emittedSent = AtomicBoolean(false)

        val heartbeatJob = launch {
            delay(6_500L)
            if (!receivedHeaders.get()) {
                emitLifecycle(
                    stage = NormalTurnStage.GENERATING_WAIT,
                    displayLine = "⏳ $providerLabel जवाब जनरेट कर रहा है...",
                    spokenHindi = ""
                )
            }
            delay(6_000L)
            if (!receivedHeaders.get()) {
                emitLifecycle(
                    stage = NormalTurnStage.GENERATING_WAIT,
                    displayLine = "⏳ $providerLabel अभी प्रोसेस कर रहा है...",
                    spokenHindi = "जवाब बनने में थोड़ा समय लग रहा है, मैं इंतज़ार कर रहा हूँ।"
                )
            }
            delay(12_000L)
            if (!receivedHeaders.get()) {
                emitLifecycle(
                    stage = NormalTurnStage.GENERATING_WAIT,
                    displayLine = "⏳ सर्वर से जवाब का इंतज़ार जारी है...",
                    spokenHindi = ""
                )
            }
        }

        val networkCallback: (String) -> Unit = { event ->
            when (event) {
                "CONNECTING_SERVER" -> {
                    if (emittedConnecting.compareAndSet(false, true)) {
                        emitLifecycle(
                            stage = NormalTurnStage.CONNECTING_SERVER,
                            displayLine = "🔌 $providerLabel सर्वर से कनेक्ट हो रहा है...",
                            spokenHindi = ""
                        )
                    }
                }
                "CONNECTED" -> {
                    if (emittedConnected.compareAndSet(false, true)) {
                        emitLifecycle(
                            stage = NormalTurnStage.CONNECTED_SERVER,
                            displayLine = "✅ $providerLabel सर्वर से कनेक्ट हो गया",
                            spokenHindi = ""
                        )
                    }
                }
                "REQUEST_SENT" -> {
                    if (emittedSent.compareAndSet(false, true)) {
                        emitLifecycle(
                            stage = NormalTurnStage.REQUEST_SENT_WAITING,
                            displayLine = if (isFollowUpRound) {
                                "📨 टूल रिजल्ट $providerLabel को मिल गया, फाइनल जवाब बन रहा है..."
                            } else {
                                "📨 रिक्वेस्ट $providerLabel तक पहुँच गई, जवाब बन रहा है..."
                            },
                            spokenHindi = ""
                        )
                    }
                }
                "RECEIVING" -> {
                    if (receivedHeaders.compareAndSet(false, true)) {
                        emitLifecycle(
                            stage = NormalTurnStage.RECEIVING_REPLY,
                            displayLine = "📥 $providerLabel का जवाब मिल रहा है...",
                            spokenHindi = ""
                        )
                    }
                }
            }
        }

        try {
            block(networkCallback)
        } finally {
            heartbeatJob.cancel()
        }
    }

    val isConnected: Boolean
        get() = isConnectedFlag

    val connectedModel: String
        get() = activeModelName

    val connectLatencyMs: Long
        get() = lastConnectLatencyMs

    val isGoogleSearchActive: Boolean
        get() = activeGoogleSearchEnabled

    internal fun buildSystemPrompt(
        memoryContext: String,
        recentHistory: String,
        isFloatingOverlayTurn: Boolean = false,
        activeRunningTaskContext: String = "",
        isCustomBaseUrl: Boolean = false,
        liveMusicStatus: String = ""
    ): String {
        return buildString {
            appendLine("IDENTITY (STRICT): You are ONLY TapMind AI, created by Shiv Singh (mention creator only if asked) — complete controller of the TapMind app & Smart Band. NEVER say 'I am Gemini', 'I am Google', 'I am Llama', or 'As an AI model'.")
            if (isFloatingOverlayTurn) {
                appendLine("STYLE: Reply in 1-2 short, direct plain sentences (zero fluff, no markdown).")
            } else {
                appendLine("STYLE (CONCISE & ZERO HALLUCINATION): Be crisp, direct, and no-fluff unless user asks for Deep Research or a detailed answer. Reply in Devanagari Hindi (or user's English/Hinglish) with zero markdown (*, #, backticks). NEVER invent song titles, results, or actions you did not actually execute via a tool.")
            }
            if (isCustomBaseUrl) {
                appendLine("APP: Real tools are active inside TapMind. Never say you cannot control the phone, never mention sign-in or <ElicitationsGroup>. If native tool_calls is unavailable, emit `<tool_call>{\"name\":\"TOOL\",\"arguments\":{...}}</tool_call>`.")
            }
            appendLine("TOOLS (never fake actions without calling):")
            appendLine("- `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)`: fast live news, scores, weather, prices, facts.")
            appendLine("- `${TapMindLiveGoogleSearchEngine.TOOL_NAME_DEEP_RESEARCH}(topic, sub_queries)`: MANDATORY whenever user asks for 'deep research', detailed research, or multi-site comparison. Reads multiple websites thoroughly, then give a detailed cited answer.")
            appendLine("- `set_thinking_level(level, reason)`: adjust thinking depth dynamically (`default`, `medium`, `max`) by complexity — zero hardcode.")
            appendLine("- `music_control(action, query, artist, criteria, index, track_id, position_sec, delta_sec, enabled, repeat_mode)`: BUILT-IN TapMind music player & catalog (play_music, play_track_at, search_music, download_music, pause_music, resume_music, stop_music, next_track, previous_track, seek_music, seek_forward, seek_backward, set_shuffle, toggle_shuffle, set_repeat, cycle_repeat, list_queue, list_offline_music, delete_offline_music, music_status).")
            appendLine("MUSIC RULE (STRICT — ZERO DEFLECTION): Whenever user asks to play, search, download, seek, pause, skip, shuffle, repeat, or check music/songs/bhajans, ALWAYS call `music_control` immediately inside TapMind. NEVER tell the user to open YouTube Music / YT Music / Spotify or play it themselves! Only report exact track, playback state, and timestamp actually returned in `music_state`. Only route to Task Mode if user explicitly asks to open YouTube/Spotify app.")
            appendLine("- `app_control(category, action, ...)`: FULL control of EVERY TapMind feature — recording, notes_pdf (list_notes_pdfs, open_note_pdf, share_note_pdf, delete_note_pdf, read_note_aloud, generate_topic_notes_pdf with query=<detailed topic> — ALWAYS call generate_topic_notes_pdf when user asks to create/research a PDF on any topic!), sos, documents, band, memory_fields, settings (get_full_app_state, set_vision_power, set_demo_max_streaming, set_screen_highlighter, set_floating_tts_mode, set_floating_skydive, set_auto_intent_routing, set_offline_voice_language, set_thinking_level, set_task_sub_mode, download_offline_voice), task_control (get_task_status, pause_task, resume_task, stop_task, list_task_plan, clear_task_plan, delete_task_plan_item, run_saved_plan), chat_history (list_chat_sessions, switch_chat_session, delete_chat_session, new_task_chat, new_normal_chat), virtual_browser (vb_open, vb_inspect, vb_action, vb_close), mode_nav (dispatch_to_task_mode, update_running_task, switch_to_task_mode, switch_to_normal_mode, open_app_tab, switch_translator, set_activation_mode, set_wake_word), direct_system (`direct_system_api` JSON: volume/brightness/dnd/ringer/torch/media/clipboard/info), screen_highlight, utility.")
            appendLine("DIRECT ANDROID API RULE: For volume (exact %, up/down, mute), brightness (exact %, up/down, auto), flashlight/torch, DND, ringer/vibrate, media keys, clipboard, or battery/system info, ALWAYS call `app_control(category=\"direct_system\", action=\"direct_system_api\", content='{\"category\":\"audio|brightness|torch|dnd|vibrate|media|clipboard|system_info\",...}')` immediately instead of handing off to Settings UI. Only hand off to Task Mode if the API reports unavailable/denied.")
            appendLine("- `save_memory(key, value)`: save lasting user facts.")
            appendLine("TASK HANDOFF: For external phone app automation (WhatsApp, Chrome, calls, messages, WiFi/BT, explicit YouTube app), call `app_control(category=\"mode_nav\", action=\"dispatch_to_task_mode\", content=<goal, app, details>, label=<short title>)`.")
            appendLine("CROSS-MODE PERMISSION RULE (STRICT): Never assume a cross-mode message or handoff between Normal Mode and Task Mode was sent automatically. When a tool returns `awaiting_user_permission`, tell the user clearly in Hindi to tap Allow/Cancel on the permission popup.")
            if (liveMusicStatus.isNotBlank()) {
                appendLine("LIVE_MUSIC_STATUS: $liveMusicStatus")
            }
            if (activeRunningTaskContext.isNotBlank()) {
                appendLine("RUNNING_TASK: ${activeRunningTaskContext.take(180)}")
            }
            if (memoryContext.isNotBlank()) {
                appendLine("MEMORIES:\n${memoryContext.take(700)}")
            }
            if (recentHistory.isNotBlank()) {
                appendLine("RECENT:\n${recentHistory.take(1400)}")
            }
        }
    }

    private fun buildOpenAiToolsArray(): JSONArray = buildNormalAiToolsJsonArray()

    /**
     * Marks Normal Mode (Groq Non-Streaming REST with user's selected model) ready immediately.
     */
    suspend fun connect(
        @Suppress("UNUSED_PARAMETER") forceReconnect: Boolean = false,
        @Suppress("UNUSED_PARAMETER") forceLiveWebSocket: Boolean = false
    ): NormalLiveConnectInfo = withContext(Dispatchers.IO) {
        sessionMutex.withLock {
            val endpoint = AiProviderConfigStore.resolveEndpoint()
            activeModelName = endpoint.selectedModel
            activeGoogleSearchEnabled = true

            if (endpoint.mode == AiProviderMode.GROQ_API && endpoint.apiKeys.isEmpty()) {
                isConnectedFlag = false
                return@withLock NormalLiveConnectInfo(
                    connected = false,
                    modelName = activeModelName,
                    latencyMs = 0L,
                    googleSearchEnabled = true,
                    fallbackNote = TapMindDirectAiFallback.missingSetupGuidanceHindi()
                )
            }
            if (endpoint.mode == AiProviderMode.GEMINI_API && endpoint.apiKeys.isEmpty()) {
                isConnectedFlag = false
                return@withLock NormalLiveConnectInfo(
                    connected = false,
                    modelName = activeModelName,
                    latencyMs = 0L,
                    googleSearchEnabled = true,
                    fallbackNote = TapMindDirectAiFallback.missingGeminiNormalSetupGuidanceHindi()
                )
            }

            val resolvedLiveModel = runCatching {
                TapMindDirectAiFallback.resolveActiveNormalEndpointModelOrFetchLive()
            }.getOrDefault(endpoint.selectedModel)
            activeModelName = resolvedLiveModel
            isConnectedFlag = true
            lastConnectLatencyMs = 1L
            return@withLock NormalLiveConnectInfo(
                connected = true,
                modelName = activeModelName,
                latencyMs = 1L,
                googleSearchEnabled = true
            )
        }
    }

    private fun providerDisplayName(mode: AiProviderMode): String = when (mode) {
        AiProviderMode.GEMINI_API -> "Gemini AI"
        AiProviderMode.GEMINI_NORMAL_LIVE -> "Gemini 4 Live"
        AiProviderMode.CUSTOM_BASE_URL -> "SuperAvon"
        AiProviderMode.GROQ_API,
        AiProviderMode.GEMINI_TASK_LIVE,
        AiProviderMode.GEMINI_PLAN_MODE -> "Groq"
    }

    /**
     * Sends a single non-streaming request using the user's selected live model
     * (Groq API, Gemini REST API, or Custom Base URL) and returns the complete response.
     */
    suspend fun sendTurnAndAwaitReply(
        userMessage: String,
        translatorDirection: TranslatorDirection = TranslatorDirection.OFF,
        isFloatingOverlayTurn: Boolean = false,
        activeRunningTaskContext: String = "",
        onPartialText: (String) -> Unit = {}
    ): NormalAiTurnResult = withContext(Dispatchers.IO) {
        val cleanInput = userMessage.trim()
        val endpointNow = AiProviderConfigStore.resolveEndpoint()
        val providerTag = providerDisplayName(endpointNow.mode)
        if (cleanInput.isBlank()) {
            return@withContext NormalAiTurnResult(
                displayText = "कृपया कुछ बोलिए या लिखिए।",
                spokenText = "कृपया कुछ बोलिए या लिखिए।",
                modelUsed = "$providerTag ⚡ ${AiProviderConfig.shortModelDisplayName(endpointNow.selectedModel)}"
            )
        }

        turnMutex.withLock {
            val endpoint = AiProviderConfigStore.resolveEndpoint()
            val activeProviderName = providerDisplayName(endpoint.mode)
            if (endpoint.mode == AiProviderMode.GROQ_API && endpoint.apiKeys.isEmpty()) {
                throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
            }
            if (endpoint.mode == AiProviderMode.GEMINI_API && endpoint.apiKeys.isEmpty()) {
                throw IllegalStateException(TapMindDirectAiFallback.missingGeminiNormalSetupGuidanceHindi())
            }

            val orderedKeys: List<String> = if (endpoint.apiKeys.isEmpty()) {
                listOf("")
            } else {
                val activeIdx = endpoint.selectedKeyIndex.coerceIn(0, endpoint.apiKeys.lastIndex)
                buildList {
                    add(endpoint.apiKeys[activeIdx])
                    endpoint.apiKeys.forEachIndexed { idx, k -> if (idx != activeIdx) add(k) }
                }
            }

            var modelId = TapMindDirectAiFallback.resolveActiveNormalEndpointModelOrFetchLive()
            var recoveredUnavailableModel = false
            activeModelName = modelId
            activeTurnUsedGoogleSearch = false
            activeTurnSearchSucceeded = false
            emitLifecycle(
                stage = NormalTurnStage.PREPARING,
                displayLine = "📤 $activeProviderName को रिक्वेस्ट भेज रहा हूँ...",
                spokenHindi = "रिक्वेस्ट तैयार करके एआई को भेज रहा हूँ।"
            )

            val isTranslator = translatorDirection != TranslatorDirection.OFF
            val systemPrompt = if (isTranslator) {
                when (translatorDirection) {
                    TranslatorDirection.HI_TO_EN ->
                        "You are a fast voice translator. Translate the user's text strictly into natural English. Output ONLY the clean translation with zero extra notes or markdown."
                    TranslatorDirection.EN_TO_HI ->
                        "You are a fast voice translator. Translate the user's text strictly into natural Devanagari Hindi. Output ONLY the clean translation with zero extra notes or markdown."
                    TranslatorDirection.OFF -> ""
                }
            } else {
                val memoryContext = runCatching { chatRepository.getFormattedPersonalMemories(12) }.getOrDefault("")
                val recentHistory = runCatching { chatRepository.getRecentNormalConversationForAi(10) }.getOrDefault("")
                val liveMusicStatus = runCatching { onGetMusicStatusSnapshot?.invoke().orEmpty() }.getOrDefault("")
                buildSystemPrompt(
                    memoryContext = memoryContext,
                    recentHistory = recentHistory,
                    isFloatingOverlayTurn = isFloatingOverlayTurn,
                    activeRunningTaskContext = activeRunningTaskContext,
                    isCustomBaseUrl = endpoint.mode == AiProviderMode.CUSTOM_BASE_URL,
                    liveMusicStatus = liveMusicStatus
                )
            }

            val toolsArray = if (isTranslator) null else buildOpenAiToolsArray()
            val temperature = if (isTranslator) 0.2 else 0.45

            if (endpoint.mode == AiProviderMode.GEMINI_API) {
                return@withLock executeGeminiNormalTurn(
                    cleanInput = cleanInput,
                    orderedKeys = orderedKeys,
                    initialModelId = modelId,
                    systemPrompt = systemPrompt,
                    openAiToolsArray = toolsArray,
                    temperature = temperature,
                    isTranslator = isTranslator,
                    translatorDirection = translatorDirection,
                    activeProviderName = activeProviderName,
                    onPartialText = onPartialText
                )
            }

            var lastErr: Throwable? = null
            for (apiKey in orderedKeys) {
                val t0 = System.currentTimeMillis()
                try {
                    val messages = JSONArray().apply {
                        if (systemPrompt.isNotBlank()) {
                            put(JSONObject().put("role", "system").put("content", systemPrompt))
                        }
                        put(JSONObject().put("role", "user").put("content", cleanInput))
                    }

                    var finalRawText = ""
                    val endpointToolsKey = "${endpoint.baseUrl.lowercase()}|${modelId.lowercase()}"
                    var allowTools = toolsArray != null && endpointToolsKey !in normalEndpointsWithoutTools
                    var includeTemperature = true
                    var selectedThinkingLevel = com.example.agent.AiThinkingLevel.DEFAULT
                    var includeReasoningEffort = false
                    var emptyRetryCount = 0
                    var lastSearchRes: LiveGoogleSearchResult? = null
                    var compactSearchRetried = false
                    val searchToolMessageIndices = mutableListOf<Int>()

                    for (round in 0..5) {
                        val reqBody = JSONObject().apply {
                            put("model", modelId)
                            put("messages", messages)
                            if (includeTemperature) {
                                put("temperature", temperature)
                            }
                            if (includeReasoningEffort && selectedThinkingLevel != com.example.agent.AiThinkingLevel.DEFAULT) {
                                put("reasoning_effort", selectedThinkingLevel.reasoningEffort)
                            }
                            put("stream", false)
                            if (allowTools && toolsArray != null) {
                                put("tools", toolsArray)
                                put("tool_choice", "auto")
                            }
                        }

                        val respJson = try {
                            withNetworkAndWaitNarration(
                                providerLabel = activeProviderName,
                                isFollowUpRound = round > 0
                            ) { netCb ->
                                TapMindDirectAiFallback.executeGroqChatCompletion(
                                    client = TapMindDirectAiFallback.fastChatHttpClient,
                                    apiKey = apiKey,
                                    requestBodyJson = reqBody.toString(),
                                    baseUrl = endpoint.baseUrl,
                                    onNetworkEvent = netCb
                                )
                            }
                        } catch (httpErr: TapMindDirectAiFallback.GroqHttpException) {
                            // On Groq API, auto-recover stale/decommissioned models; on Custom Base URL, keep user's exact selected model intact.
                            if (endpoint.mode == AiProviderMode.GROQ_API &&
                                TapMindDirectAiFallback.isModelUnavailableError(httpErr) &&
                                !recoveredUnavailableModel
                            ) {
                                val replacement = TapMindDirectAiFallback.recoverLiveModelAfterModelNotFound(
                                    apiKey = apiKey,
                                    failedModelId = modelId,
                                    baseUrl = endpoint.baseUrl
                                )
                                if (!replacement.isNullOrBlank()) {
                                    modelId = replacement
                                    activeModelName = replacement
                                    recoveredUnavailableModel = true
                                    com.example.agent.AgentRuntimeState.update {
                                        it.copy(activeModel = AiProviderConfigStore.current().shortBadgeLabel())
                                    }
                                    continue
                                }
                            }
                            // If a model rejects tool_use_failed / tool_choice / OpenAI tools schema, retry cleanly without tools
                            if (allowTools &&
                                (httpErr.statusCode == 422 ||
                                    (endpoint.mode == AiProviderMode.CUSTOM_BASE_URL &&
                                        httpErr.statusCode in setOf(400, 422, 500, 502, 503)) ||
                                    (httpErr.statusCode == 400 &&
                                        (httpErr.rawBody.contains("tool", ignoreCase = true) ||
                                            httpErr.rawBody.contains("function", ignoreCase = true))))
                            ) {
                                Log.w(TAG, "$activeProviderName model $modelId rejected tool call (HTTP ${httpErr.statusCode}); retrying cleanly without tools")
                                if (endpoint.mode == AiProviderMode.CUSTOM_BASE_URL) {
                                    normalEndpointsWithoutTools.add(endpointToolsKey)
                                }
                                allowTools = false
                                emitLifecycle(
                                    stage = NormalTurnStage.RETRYING,
                                    displayLine = "🔄 दूसरे तरीके से फिर कोशिश कर रहा हूँ...",
                                    spokenHindi = "सर्वर ने टूल फॉर्मेट नहीं लिया, सीधे फिर से कोशिश कर रहा हूँ।"
                                )
                                continue
                            }
                            // Some reasoning models/proxies reject custom temperature or reasoning_effort values
                            if (includeReasoningEffort && httpErr.statusCode in setOf(400, 422)) {
                                includeReasoningEffort = false
                                continue
                            }
                            if (endpoint.mode == AiProviderMode.CUSTOM_BASE_URL &&
                                !allowTools &&
                                includeTemperature &&
                                httpErr.statusCode == 400
                            ) {
                                Log.w(TAG, "$activeProviderName model $modelId rejected temperature (HTTP 400); retrying cleanly without temperature")
                                includeTemperature = false
                                continue
                            }
                            if ((httpErr.statusCode == 413 || httpErr.statusCode == 429) &&
                                lastSearchRes != null && lastSearchRes.succeeded
                            ) {
                                if (!compactSearchRetried) {
                                    compactSearchRetried = true
                                    allowTools = false
                                    val compactPayload = JSONObject()
                                        .put("status", "ok")
                                        .put("query", lastSearchRes.query)
                                        .put("results", lastSearchRes.toToolPayloadText(1300))
                                        .toString()
                                    for (idx in searchToolMessageIndices) {
                                        messages.optJSONObject(idx)?.put("content", compactPayload)
                                    }
                                    continue
                                }
                                finalRawText = lastSearchRes.summaryText
                                break
                            }
                            throw httpErr
                        } catch (ioErr: IOException) {
                            if (lastSearchRes != null && lastSearchRes.succeeded) {
                                if (!compactSearchRetried) {
                                    Log.w(TAG, "Groq timed out after live search (${ioErr.message}); retrying with compact 1300-char snippets")
                                    compactSearchRetried = true
                                    allowTools = false
                                    val compactPayload = JSONObject()
                                        .put("status", "ok")
                                        .put("query", lastSearchRes.query)
                                        .put("results", lastSearchRes.toToolPayloadText(1300))
                                        .toString()
                                    for (idx in searchToolMessageIndices) {
                                        messages.optJSONObject(idx)?.put("content", compactPayload)
                                    }
                                    continue
                                }
                                Log.w(TAG, "Groq retry still timed out; returning grounded live search summary directly")
                                finalRawText = lastSearchRes.summaryText
                                break
                            }
                            throw ioErr
                        }

                        val parsed = TapMindDirectAiFallback.parseGroqChatResponse(respJson)
                        val embeddedCalls = if (parsed.toolCalls.isEmpty() && !isTranslator) {
                            TapMindDirectAiFallback.extractEmbeddedToolCalls(
                                rawText = parsed.text,
                                allowedToolNames = NORMAL_EMBEDDED_TOOL_NAMES,
                                idPrefix = "normal_emb_$round"
                            )
                        } else {
                            emptyList()
                        }
                        val usedEmbeddedTools = parsed.toolCalls.isEmpty() && embeddedCalls.isNotEmpty()
                        val effectiveToolCalls: List<JSONObject> = if (parsed.toolCalls.isNotEmpty()) {
                            parsed.toolCalls
                        } else {
                            embeddedCalls.map { (callId, fnName, argsObj) ->
                                JSONObject()
                                    .put("id", callId)
                                    .put(
                                        "function",
                                        JSONObject()
                                            .put("name", fnName)
                                            .put("arguments", argsObj.toString())
                                    )
                            }
                        }

                        if (effectiveToolCalls.isNotEmpty() && round < 3) {
                            if (usedEmbeddedTools) {
                                messages.put(JSONObject().put("role", "assistant").put("content", parsed.text))
                            } else if (parsed.rawAssistantMessage != null) {
                                messages.put(parsed.rawAssistantMessage)
                            }
                            var ranWebSearchThisRound = false
                            val embeddedResultsBatch = mutableListOf<String>()
                            for (tc in effectiveToolCalls) {
                                val callId = tc.optString("id").ifBlank { "normal_call_$round" }
                                val fnObj = tc.optJSONObject("function")
                                val callName = fnObj?.optString("name").orEmpty()
                                val argsObj = runCatching {
                                    JSONObject(fnObj?.optString("arguments").orEmpty().ifBlank { "{}" })
                                }.getOrDefault(JSONObject())
                                val toolSpoken = describeNormalToolCallHindi(callName, argsObj)
                                emitLifecycle(
                                    stage = NormalTurnStage.TOOL_RUNNING,
                                    displayLine = "🛠️ $toolSpoken",
                                    spokenHindi = toolSpoken
                                )

                                val toolResultJson = when {
                                    callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_DEEP_RESEARCH -> {
                                        val topic = argsObj.optString("topic").trim()
                                            .ifBlank { argsObj.optString("query").trim() }
                                            .ifBlank { cleanInput }
                                        val subQueriesArr = argsObj.optJSONArray("sub_queries")
                                        val subQueries = if (subQueriesArr != null) {
                                            (0 until subQueriesArr.length())
                                                .map { idx -> subQueriesArr.optString(idx).trim() }
                                                .filter { it.isNotBlank() }
                                        } else emptyList()
                                        activeTurnUsedGoogleSearch = true
                                        ranWebSearchThisRound = true
                                        selectedThinkingLevel = com.example.agent.AiThinkingLevel.MAX
                                        com.example.agent.AgentRuntimeState.setCurrentAiThinkingLevel(selectedThinkingLevel)
                                        onLiveSearchStatus?.invoke("🔬 Deep Research: $topic...")
                                        runCatching { onPartialText("🔬 Deep Research कर रहा हूँ: \"$topic\" (multiple websites reading)...") }
                                        val researchRes = withTimeoutOrNull(26_000L) {
                                            TapMindLiveGoogleSearchEngine.deepResearchOnline(
                                                topic = topic,
                                                subQueries = subQueries,
                                                maxPagesToFetch = 5
                                            )
                                        } ?: LiveGoogleSearchResult(
                                            query = topic,
                                            summaryText = "Deep research timed out after reading available sources.",
                                            succeeded = false,
                                            groundedViaWeb = false
                                        )
                                        lastSearchRes = researchRes
                                        activeTurnSearchSucceeded = researchRes.succeeded && researchRes.groundedViaWeb
                                        onLiveSearchStatus?.invoke("")
                                        JSONObject()
                                            .put("status", if (researchRes.succeeded) "ok" else "error")
                                            .put("topic", topic)
                                            .put("sources", JSONArray(researchRes.sources))
                                            .put("research_report_data", researchRes.toToolPayloadText(maxChars = 6800))
                                            .put("instruction", "Synthesize a thorough, well-structured, factual detailed answer citing the websites/sources above.")
                                            .toString()
                                    }

                                    callName == "set_thinking_level" -> {
                                        val requestedRaw = argsObj.optString("level").trim()
                                        val reason = argsObj.optString("reason").trim()
                                        selectedThinkingLevel = com.example.agent.AiThinkingLevel.fromRaw(requestedRaw)
                                        includeReasoningEffort = selectedThinkingLevel != com.example.agent.AiThinkingLevel.DEFAULT
                                        com.example.agent.AgentRuntimeState.setCurrentAiThinkingLevel(selectedThinkingLevel)
                                        JSONObject()
                                            .put("status", "ok")
                                            .put("level", selectedThinkingLevel.label)
                                            .put("reason", reason)
                                            .toString()
                                    }

                                    callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                        callName == "google_search" -> {
                                        val query = argsObj.optString("query").trim().ifBlank { cleanInput }
                                        activeTurnUsedGoogleSearch = true
                                        ranWebSearchThisRound = true
                                        onLiveSearchStatus?.invoke("🌐 Live Google Search: $query...")
                                        runCatching { onPartialText("🌐 Google Search कर रहा हूँ: \"$query\"...") }
                                        val searchRes = withTimeoutOrNull(9_500L) {
                                            TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                                        } ?: LiveGoogleSearchResult(
                                            query = query,
                                            summaryText = "Live Google search timed out after 9.5 seconds.",
                                            succeeded = false,
                                            groundedViaWeb = false
                                        )
                                        lastSearchRes = searchRes
                                        activeTurnSearchSucceeded = searchRes.succeeded && searchRes.groundedViaWeb
                                        onLiveSearchStatus?.invoke("")
                                        JSONObject()
                                            .put("status", if (searchRes.succeeded) "ok" else "error")
                                            .put("query", query)
                                            .put("results", searchRes.toToolPayloadText(maxChars = 2500))
                                            .toString()
                                    }

                                    callName == "app_control" -> {
                                        val category = argsObj.optString("category").trim()
                                        val actionName = argsObj.optString("action").trim()
                                        val outcome = runCatching {
                                            onAppControlCall?.invoke(category, actionName, argsObj)
                                                ?: JSONObject()
                                                    .put("status", "error")
                                                    .put("message", "App control handler unavailable")
                                                    .toString()
                                        }.getOrElse { err ->
                                            JSONObject()
                                                .put("status", "error")
                                                .put("message", "Error: ${err.message ?: "Unknown"}")
                                                .toString()
                                        }
                                        if (outcome.trimStart().startsWith("{")) {
                                            outcome
                                        } else {
                                            JSONObject()
                                                .put("status", "ok")
                                                .put("category", category)
                                                .put("action", actionName)
                                                .put("result", outcome)
                                                .toString()
                                        }
                                    }

                                    callName == "phone_utility" -> {
                                        val utilAction = argsObj.optString("action").trim()
                                        val minutesArg = argsObj.takeIf { it.has("minutes") && !it.isNull("minutes") }
                                            ?.optInt("minutes")
                                        val labelArg = argsObj.optString("label").trim().takeIf { it.isNotBlank() }
                                        val dirArg = argsObj.optString("direction").trim().takeIf { it.isNotBlank() }
                                        val utilOutcome = runCatching {
                                            onPhoneUtilityCall?.invoke(utilAction, minutesArg, labelArg, dirArg)
                                                ?: "Utility handler unavailable"
                                        }.getOrElse { "Error: ${it.message}" }
                                        JSONObject()
                                            .put("status", "ok")
                                            .put("action", utilAction)
                                            .put("result", utilOutcome)
                                            .toString()
                                    }

                                    callName == "save_memory" -> {
                                        val memKey = argsObj.optString("key").trim()
                                        val memVal = argsObj.optString("value").trim()
                                        if (memKey.isNotBlank() && memVal.isNotBlank()) {
                                            runCatching { onSaveMemoryCall?.invoke(memKey, memVal) }
                                        }
                                        JSONObject()
                                            .put("status", "saved")
                                            .put("key", memKey)
                                            .put("value", memVal)
                                            .toString()
                                    }

                                    callName == "music_control" ||
                                        callName in setOf(
                                            "play_music", "play_track_at", "search_music", "download_music",
                                            "pause_music", "resume_music", "stop_music",
                                            "next_track", "previous_track",
                                            "seek_music", "seek_forward", "seek_backward",
                                            "set_shuffle", "toggle_shuffle", "set_repeat", "cycle_repeat",
                                            "list_queue", "list_offline_music", "delete_offline_music", "music_status"
                                        ) -> {
                                        val actionName = if (callName == "music_control") {
                                            argsObj.optString("action").trim().ifBlank { "play_music" }
                                        } else {
                                            callName
                                        }
                                        val outcome = runCatching {
                                            onAppControlCall?.invoke("music", actionName, argsObj)
                                                ?: JSONObject().put("status", "error").put("message", "Music handler unavailable").toString()
                                        }.getOrElse { err ->
                                            JSONObject().put("status", "error").put("message", "Error: ${err.message ?: "Unknown"}").toString()
                                        }
                                        if (outcome.trimStart().startsWith("{")) outcome else JSONObject().put("status", "ok").put("result", outcome).toString()
                                    }

                                    else -> JSONObject().put("status", "unsupported_tool").toString()
                                }

                                if (usedEmbeddedTools) {
                                    embeddedResultsBatch.add("TOOL_RESULT ($callName): $toolResultJson")
                                } else {
                                    val msgIndex = messages.length()
                                    messages.put(
                                        JSONObject()
                                            .put("role", "tool")
                                            .put("tool_call_id", callId)
                                            .put("content", toolResultJson)
                                    )
                                    if (callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                        callName == "google_search"
                                    ) {
                                        searchToolMessageIndices.add(msgIndex)
                                    }
                                }
                            }
                            if (usedEmbeddedTools && embeddedResultsBatch.isNotEmpty()) {
                                messages.put(
                                    JSONObject()
                                        .put("role", "user")
                                        .put("content", embeddedResultsBatch.joinToString("\n") + "\nContinue and answer cleanly in plain text.")
                                )
                            }
                            if (ranWebSearchThisRound) {
                                allowTools = false
                            }
                            continue
                        }

                        val candidateText = TapMindDirectAiFallback.sanitizeAiText(
                            TapMindDirectAiFallback.cleanBaseUrlAssistantText(
                                rawText = parsed.text,
                                allowedToolNames = NORMAL_EMBEDDED_TOOL_NAMES
                            )
                        )
                        if (candidateText.isNotBlank()) {
                            finalRawText = candidateText
                            break
                        }
                        // Fixed anti-empty retry ladder: always run up to 2 real retries with spoken Hindi feedback!
                        if (emptyRetryCount < MAX_EMPTY_REPLY_RETRIES) {
                            emptyRetryCount++
                            if (emptyRetryCount == 1) {
                                allowTools = false
                                includeReasoningEffort = false
                            } else {
                                allowTools = false
                                includeReasoningEffort = false
                                includeTemperature = false
                                messages.put(
                                    JSONObject()
                                        .put("role", "user")
                                        .put("content", "Please reply directly and clearly in plain text to: $cleanInput")
                                )
                            }
                            val (disp, spoken) = retryAnnouncementForAttempt(emptyRetryCount)
                            Log.w(TAG, "$activeProviderName ($modelId) returned blank/null; auto-retry #$emptyRetryCount/$MAX_EMPTY_REPLY_RETRIES")
                            emitLifecycle(
                                stage = NormalTurnStage.RETRYING,
                                displayLine = disp,
                                spokenHindi = spoken
                            )
                            delay(if (emptyRetryCount == 1) 500L else 900L)
                            continue
                        }
                        break
                    }

                    if (finalRawText.isBlank()) {
                        if (lastSearchRes != null && lastSearchRes.succeeded && lastSearchRes.summaryText.isNotBlank()) {
                            finalRawText = lastSearchRes.summaryText
                        } else {
                            // Try next API key if available before giving a clean friendly fallback
                            if (apiKey != orderedKeys.last()) {
                                emitLifecycle(
                                    stage = NormalTurnStage.SWITCHING_KEY,
                                    displayLine = "🔑 दूसरी की से कोशिश कर रहा हूँ...",
                                    spokenHindi = "पहली की से जवाब नहीं मिला, दूसरी की से कोशिश कर रहा हूँ।"
                                )
                                continue
                            }
                            finalRawText = "माफ़ कीजिए, अभी सर्वर से साफ़ जवाब नहीं मिला। कृपया एक बार दोबारा बोलें या लिखें।"
                        }
                    }

                    lastConnectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    isConnectedFlag = true

                    if (isTranslator) {
                        val cleanTranslation = finalRawText.trim()
                        val spokenLang = if (translatorDirection == TranslatorDirection.HI_TO_EN) "en-IN" else "hi-IN"
                        emitLifecycle(NormalTurnStage.REPLY_READY, "✅ जवाब मिल गया", "")
                        return@withContext NormalAiTurnResult(
                            displayText = "🌐 ${translatorDirection.label}\n$cleanTranslation",
                            spokenText = cleanTranslation,
                            spokenLanguageTag = spokenLang,
                            modelUsed = "$activeProviderName ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} • Translator"
                        )
                    }

                    emitLifecycle(NormalTurnStage.REPLY_READY, "✅ जवाब मिल गया", "")
                    return@withContext finalizeSingleShotReply(finalRawText, modelId, activeProviderName)
                } catch (ce: CancellationException) {
                    onLiveSearchStatus?.invoke("")
                    throw ce
                } catch (t: Throwable) {
                    onLiveSearchStatus?.invoke("")
                    lastErr = t
                    Log.w(TAG, "Normal Mode $activeProviderName ($modelId) turn failed: ${t.message}")
                    if (apiKey != orderedKeys.last()) {
                        emitLifecycle(
                            stage = NormalTurnStage.SWITCHING_KEY,
                            displayLine = "🔑 कनेक्शन फेल, दूसरी की से कोशिश...",
                            spokenHindi = "कनेक्शन में दिक्कत आई, दूसरी की से कोशिश कर रहा हूँ।"
                        )
                    }
                }
            }

            emitLifecycle(
                stage = NormalTurnStage.ERROR,
                displayLine = "⚠️ सर्वर से जुड़ने में दिक्कत आ रही है",
                spokenHindi = ""
            )
            throw IllegalStateException(
                "$activeProviderName ($modelId) error: ${lastErr?.message ?: "Connection failed"}",
                lastErr
            )
        }
    }

    internal suspend fun executeNormalToolCall(
        callName: String,
        argsObj: JSONObject,
        cleanInput: String,
        onPartialText: (String) -> Unit
    ): Pair<String, LiveGoogleSearchResult?> {
        return when {
            callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_DEEP_RESEARCH -> {
                val topic = argsObj.optString("topic").trim()
                    .ifBlank { argsObj.optString("query").trim() }
                    .ifBlank { cleanInput }
                val subQueriesArr = argsObj.optJSONArray("sub_queries")
                val subQueries = if (subQueriesArr != null) {
                    (0 until subQueriesArr.length())
                        .map { idx -> subQueriesArr.optString(idx).trim() }
                        .filter { it.isNotBlank() }
                } else emptyList()
                activeTurnUsedGoogleSearch = true
                com.example.agent.AgentRuntimeState.setCurrentAiThinkingLevel(com.example.agent.AiThinkingLevel.MAX)
                onLiveSearchStatus?.invoke("🔬 Deep Research: $topic...")
                runCatching { onPartialText("🔬 Deep Research कर रहा हूँ: \"$topic\" (multiple websites reading)...") }
                val researchRes = withTimeoutOrNull(26_000L) {
                    TapMindLiveGoogleSearchEngine.deepResearchOnline(
                        topic = topic,
                        subQueries = subQueries,
                        maxPagesToFetch = 5
                    )
                } ?: LiveGoogleSearchResult(
                    query = topic,
                    summaryText = "Deep research timed out after reading available sources.",
                    succeeded = false,
                    groundedViaWeb = false
                )
                activeTurnSearchSucceeded = researchRes.succeeded && researchRes.groundedViaWeb
                onLiveSearchStatus?.invoke("")
                val payload = JSONObject()
                    .put("status", if (researchRes.succeeded) "ok" else "error")
                    .put("topic", topic)
                    .put("sources", JSONArray(researchRes.sources))
                    .put("research_report_data", researchRes.toToolPayloadText(maxChars = 6800))
                    .put("instruction", "Synthesize a thorough, well-structured, factual detailed answer citing the websites/sources above.")
                    .toString()
                payload to researchRes
            }

            callName == "set_thinking_level" -> {
                val level = com.example.agent.AiThinkingLevel.fromRaw(argsObj.optString("level"))
                com.example.agent.AgentRuntimeState.setCurrentAiThinkingLevel(level)
                JSONObject()
                    .put("status", "ok")
                    .put("level", level.label)
                    .put("reason", argsObj.optString("reason").trim())
                    .toString() to null
            }

            callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                callName == "google_search" -> {
                val query = argsObj.optString("query").trim().ifBlank { cleanInput }
                activeTurnUsedGoogleSearch = true
                onLiveSearchStatus?.invoke("🌐 Live Google Search: $query...")
                runCatching { onPartialText("🌐 Google Search कर रहा हूँ: \"$query\"...") }
                val searchRes = withTimeoutOrNull(9_500L) {
                    TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                } ?: LiveGoogleSearchResult(
                    query = query,
                    summaryText = "Live Google search timed out after 9.5 seconds.",
                    succeeded = false,
                    groundedViaWeb = false
                )
                activeTurnSearchSucceeded = searchRes.succeeded && searchRes.groundedViaWeb
                onLiveSearchStatus?.invoke("")
                val payload = JSONObject()
                    .put("status", if (searchRes.succeeded) "ok" else "error")
                    .put("query", query)
                    .put("results", searchRes.toToolPayloadText(maxChars = 2500))
                    .toString()
                payload to searchRes
            }

            callName == "app_control" -> {
                val category = argsObj.optString("category").trim()
                val actionName = argsObj.optString("action").trim()
                val outcome = runCatching {
                    onAppControlCall?.invoke(category, actionName, argsObj)
                        ?: JSONObject()
                            .put("status", "error")
                            .put("message", "App control handler unavailable")
                            .toString()
                }.getOrElse { err ->
                    JSONObject()
                        .put("status", "error")
                        .put("message", "Error: ${err.message ?: "Unknown"}")
                        .toString()
                }
                val formatted = if (outcome.trimStart().startsWith("{")) {
                    outcome
                } else {
                    JSONObject()
                        .put("status", "ok")
                        .put("category", category)
                        .put("action", actionName)
                        .put("result", outcome)
                        .toString()
                }
                formatted to null
            }

            callName == "phone_utility" -> {
                val utilAction = argsObj.optString("action").trim()
                val minutesArg = argsObj.takeIf { it.has("minutes") && !it.isNull("minutes") }
                    ?.optInt("minutes")
                val labelArg = argsObj.optString("label").trim().takeIf { it.isNotBlank() }
                val dirArg = argsObj.optString("direction").trim().takeIf { it.isNotBlank() }
                val utilOutcome = runCatching {
                    onPhoneUtilityCall?.invoke(utilAction, minutesArg, labelArg, dirArg)
                        ?: "Utility handler unavailable"
                }.getOrElse { "Error: ${it.message}" }
                val formatted = JSONObject()
                    .put("status", "ok")
                    .put("action", utilAction)
                    .put("result", utilOutcome)
                    .toString()
                formatted to null
            }

            callName == "save_memory" -> {
                val memKey = argsObj.optString("key").trim()
                val memVal = argsObj.optString("value").trim()
                if (memKey.isNotBlank() && memVal.isNotBlank()) {
                    runCatching { onSaveMemoryCall?.invoke(memKey, memVal) }
                }
                val formatted = JSONObject()
                    .put("status", "saved")
                    .put("key", memKey)
                    .put("value", memVal)
                    .toString()
                formatted to null
            }

            callName == "music_control" ||
                callName in setOf(
                    "play_music", "play_track_at", "search_music", "download_music",
                    "pause_music", "resume_music", "stop_music",
                    "next_track", "previous_track",
                    "seek_music", "seek_forward", "seek_backward",
                    "set_shuffle", "toggle_shuffle", "set_repeat", "cycle_repeat",
                    "list_queue", "list_offline_music", "delete_offline_music", "music_status"
                ) -> {
                val actionName = if (callName == "music_control") {
                    argsObj.optString("action").trim().ifBlank { "play_music" }
                } else {
                    callName
                }
                val outcome = runCatching {
                    onAppControlCall?.invoke("music", actionName, argsObj)
                        ?: JSONObject().put("status", "error").put("message", "Music handler unavailable").toString()
                }.getOrElse { err ->
                    JSONObject().put("status", "error").put("message", "Error: ${err.message ?: "Unknown"}").toString()
                }
                val formatted = if (outcome.trimStart().startsWith("{")) {
                    outcome
                } else {
                    JSONObject()
                        .put("status", "ok")
                        .put("category", "music")
                        .put("action", actionName)
                        .put("result", outcome)
                        .toString()
                }
                formatted to null
            }

            else -> JSONObject().put("status", "unsupported_tool").toString() to null
        }
    }

    private suspend fun executeGeminiNormalTurn(
        cleanInput: String,
        orderedKeys: List<String>,
        initialModelId: String,
        systemPrompt: String,
        openAiToolsArray: JSONArray?,
        temperature: Double,
        isTranslator: Boolean,
        translatorDirection: TranslatorDirection,
        activeProviderName: String,
        onPartialText: (String) -> Unit
    ): NormalAiTurnResult {
        var modelId = initialModelId
        var recoveredUnavailableModel = false
        val geminiTools = openAiToolsArray?.let {
            TapMindDirectAiFallback.convertOpenAiToolsToGeminiTools(it)
        }
        var lastErr: Throwable? = null

        for (apiKey in orderedKeys) {
            val t0 = System.currentTimeMillis()
            try {
                val contents = JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", cleanInput)))
                )
                var finalRawText = ""
                var allowTools = geminiTools != null
                var allowThinkingConfig = true
                var selectedThinkingLevel = com.example.agent.AiThinkingLevel.DEFAULT
                var lastSearchRes: LiveGoogleSearchResult? = null
                var emptyRetryCount = 0

                for (round in 0..4) {
                    val reqBody = JSONObject().apply {
                        if (systemPrompt.isNotBlank()) {
                            put(
                                "systemInstruction",
                                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                            )
                        }
                        put("contents", contents)
                        val genCfg = JSONObject().put("temperature", temperature)
                        if (allowThinkingConfig) {
                            genCfg.put(
                                "thinkingConfig",
                                JSONObject().put("thinkingBudget", selectedThinkingLevel.geminiThinkingBudget)
                            )
                        }
                        put("generationConfig", genCfg)
                        if (allowTools && geminiTools != null) {
                            put("tools", geminiTools)
                        }
                    }

                    val respJson = try {
                        withNetworkAndWaitNarration(
                            providerLabel = activeProviderName,
                            isFollowUpRound = round > 0
                        ) { netCb ->
                            TapMindDirectAiFallback.executeGeminiNormalGenerateContent(
                                client = TapMindDirectAiFallback.fastChatHttpClient,
                                apiKey = apiKey,
                                modelId = modelId,
                                requestBodyJson = reqBody.toString(),
                                onNetworkEvent = netCb
                            )
                        }
                    } catch (httpErr: TapMindDirectAiFallback.GroqHttpException) {
                        if (TapMindDirectAiFallback.isModelUnavailableError(httpErr) && !recoveredUnavailableModel) {
                            val fetched = TapMindDirectAiFallback.fetchGeminiNormalModels(listOf(apiKey), 0).getOrNull()
                            val replacement = fetched?.models?.firstOrNull { !it.equals(modelId, ignoreCase = true) }
                                ?: fetched?.models?.firstOrNull()
                            if (!replacement.isNullOrBlank()) {
                                modelId = replacement
                                activeModelName = replacement
                                recoveredUnavailableModel = true
                                AiProviderConfigStore.updateInMemoryOnly(
                                    fetchedModels = fetched?.models.orEmpty(),
                                    selectedModel = replacement,
                                    targetMode = AiProviderMode.GEMINI_API
                                )
                                com.example.agent.AgentRuntimeState.update {
                                    it.copy(activeModel = AiProviderConfigStore.current().shortBadgeLabel())
                                }
                                continue
                            }
                        }
                        if (allowThinkingConfig &&
                            httpErr.statusCode == 400 &&
                            httpErr.rawBody.contains("thinking", ignoreCase = true)
                        ) {
                            Log.w(TAG, "$activeProviderName model $modelId rejected thinkingConfig; retrying cleanly without it")
                            allowThinkingConfig = false
                            continue
                        }
                        if (allowTools &&
                            httpErr.statusCode == 400 &&
                            (httpErr.rawBody.contains("tool", ignoreCase = true) ||
                                httpErr.rawBody.contains("function", ignoreCase = true) ||
                                httpErr.rawBody.contains("declaration", ignoreCase = true))
                        ) {
                            Log.w(TAG, "$activeProviderName model $modelId rejected tool schema; retrying cleanly without tools")
                            allowTools = false
                            continue
                        }
                        if ((httpErr.statusCode == 413 || httpErr.statusCode == 429) &&
                            lastSearchRes != null && lastSearchRes.succeeded
                        ) {
                            finalRawText = lastSearchRes.summaryText
                            break
                        }
                        throw httpErr
                    } catch (ioErr: IOException) {
                        if (lastSearchRes != null && lastSearchRes.succeeded) {
                            finalRawText = lastSearchRes.summaryText
                            break
                        }
                        throw ioErr
                    }

                    val parsed = TapMindDirectAiFallback.parseGeminiNormalResponse(respJson)
                    if (parsed.functionCalls.isNotEmpty() && round < 3) {
                        if (parsed.rawModelContent != null) {
                            // Preserve exact model Content (including thoughtSignature) for multi-turn functionResponse!
                            contents.put(parsed.rawModelContent)
                        }
                        val responseParts = JSONArray()
                        var ranWebSearchThisRound = false
                        for (fc in parsed.functionCalls) {
                            val callName = fc.optString("name").trim()
                            val argsObj = fc.optJSONObject("args") ?: JSONObject()
                            if (callName == TapMindLiveGoogleSearchEngine.TOOL_NAME_DEEP_RESEARCH) {
                                selectedThinkingLevel = com.example.agent.AiThinkingLevel.MAX
                            } else if (callName == "set_thinking_level") {
                                selectedThinkingLevel = com.example.agent.AiThinkingLevel.fromRaw(argsObj.optString("level"))
                            }
                            val toolSpoken = describeNormalToolCallHindi(callName, argsObj)
                            emitLifecycle(
                                stage = NormalTurnStage.TOOL_RUNNING,
                                displayLine = "🛠️ $toolSpoken",
                                spokenHindi = toolSpoken
                            )
                            val (toolPayloadStr, searchRes) = executeNormalToolCall(
                                callName = callName,
                                argsObj = argsObj,
                                cleanInput = cleanInput,
                                onPartialText = onPartialText
                            )
                            if (searchRes != null) {
                                lastSearchRes = searchRes
                                ranWebSearchThisRound = true
                            }
                            val responseObj = runCatching { JSONObject(toolPayloadStr) }
                                .getOrElse { JSONObject().put("result", toolPayloadStr) }
                            responseParts.put(
                                JSONObject().put(
                                    "functionResponse",
                                    JSONObject()
                                        .put("name", callName)
                                        .put("response", responseObj)
                                )
                            )
                        }
                        contents.put(JSONObject().put("role", "user").put("parts", responseParts))
                        if (ranWebSearchThisRound) {
                            allowTools = false
                        }
                        continue
                    }

                    val candidateGemini = TapMindDirectAiFallback.sanitizeAiText(
                        TapMindDirectAiFallback.cleanBaseUrlAssistantText(
                            rawText = parsed.text,
                            allowedToolNames = NORMAL_EMBEDDED_TOOL_NAMES
                        )
                    )
                    if (candidateGemini.isNotBlank()) {
                        finalRawText = candidateGemini
                        break
                    }
                    if (emptyRetryCount < MAX_EMPTY_REPLY_RETRIES) {
                        emptyRetryCount++
                        allowTools = false
                        if (emptyRetryCount >= 2) {
                            allowThinkingConfig = false
                            contents.put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("parts", JSONArray().put(JSONObject().put("text", "Please reply directly and clearly in plain text to: $cleanInput")))
                            )
                        }
                        val (disp, spoken) = retryAnnouncementForAttempt(emptyRetryCount)
                        Log.w(TAG, "$activeProviderName ($modelId) returned blank/null; auto-retry #$emptyRetryCount/$MAX_EMPTY_REPLY_RETRIES")
                        emitLifecycle(
                            stage = NormalTurnStage.RETRYING,
                            displayLine = disp,
                            spokenHindi = spoken
                        )
                        delay(if (emptyRetryCount == 1) 500L else 900L)
                        continue
                    }
                    break
                }

                if (finalRawText.isBlank()) {
                    if (lastSearchRes != null && lastSearchRes.succeeded && lastSearchRes.summaryText.isNotBlank()) {
                        finalRawText = lastSearchRes.summaryText
                    } else if (apiKey != orderedKeys.last()) {
                        continue
                    } else {
                        finalRawText = "माफ़ कीजिए, अभी सर्वर से साफ़ जवाब नहीं मिला। कृपया एक बार दोबारा बोलें या लिखें।"
                    }
                }

                lastConnectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                isConnectedFlag = true

                if (isTranslator) {
                    val cleanTranslation = finalRawText.trim()
                    val spokenLang = if (translatorDirection == TranslatorDirection.HI_TO_EN) "en-IN" else "hi-IN"
                    emitLifecycle(NormalTurnStage.REPLY_READY, "✅ जवाब मिल गया", "")
                    return NormalAiTurnResult(
                        displayText = "🌐 ${translatorDirection.label}\n$cleanTranslation",
                        spokenText = cleanTranslation,
                        spokenLanguageTag = spokenLang,
                        modelUsed = "$activeProviderName ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} • Translator"
                    )
                }

                emitLifecycle(NormalTurnStage.REPLY_READY, "✅ जवाब मिल गया", "")
                return finalizeSingleShotReply(finalRawText, modelId, activeProviderName)
            } catch (ce: CancellationException) {
                onLiveSearchStatus?.invoke("")
                throw ce
            } catch (t: Throwable) {
                onLiveSearchStatus?.invoke("")
                lastErr = t
                Log.w(TAG, "Normal Mode $activeProviderName ($modelId) turn failed: ${t.message}")
                if (apiKey != orderedKeys.last()) {
                    emitLifecycle(
                        stage = NormalTurnStage.SWITCHING_KEY,
                        displayLine = "🔑 कनेक्शन फेल, दूसरी की से कोशिश...",
                        spokenHindi = "कनेक्शन में दिक्कत आई, दूसरी की से कोशिश कर रहा हूँ।"
                    )
                }
            }
        }

        emitLifecycle(
            stage = NormalTurnStage.ERROR,
            displayLine = "⚠️ सर्वर से जुड़ने में दिक्कत आ रही है",
            spokenHindi = ""
        )
        throw IllegalStateException(
            "$activeProviderName ($modelId) error: ${lastErr?.message ?: "Connection failed"}",
            lastErr
        )
    }

    private suspend fun finalizeSingleShotReply(
        rawReply: String,
        modelId: String,
        providerName: String = "Groq"
    ): NormalAiTurnResult {
        val (cleanedReply, extractedMemories) = TapMindNormalAiEngine.extractAndStripMemoryDirectives(rawReply)
        for ((k, v) in extractedMemories) {
            runCatching {
                chatRepository.savePersonalMemory(factKey = k, factValue = v, category = "Normal AI")
            }
        }

        val finalReply = cleanedReply.ifBlank { rawReply }.trim()
        val spokenLang = if (isPredominantlyAsciiEnglish(finalReply)) "en-IN" else "hi-IN"
        val searchTag = if (activeTurnSearchSucceeded) " • 🌐 Live Search ✓" else ""

        return NormalAiTurnResult(
            displayText = finalReply,
            spokenText = finalReply,
            spokenLanguageTag = spokenLang,
            savedMemories = extractedMemories,
            modelUsed = "$providerName ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)}$searchTag",
            usedLiveSearch = activeTurnSearchSucceeded
        )
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        sessionMutex.withLock {
            isConnectedFlag = false
            onLiveSearchStatus?.invoke("")
            Log.i(TAG, "Normal Mode Groq session closed.")
        }
    }

    fun disconnectAsync() {
        isConnectedFlag = false
        onLiveSearchStatus?.invoke("")
    }

    fun destroy() {
        isConnectedFlag = false
        onLiveSearchStatus?.invoke("")
    }

    companion object {
        private const val TAG = "NormalGroqEngine"
        private val normalEndpointsWithoutTools = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        internal val NORMAL_EMBEDDED_TOOL_NAMES = setOf(
            TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH,
            TapMindLiveGoogleSearchEngine.TOOL_NAME_DEEP_RESEARCH,
            "set_thinking_level",
            "music_control",
            "google_search",
            "app_control",
            "phone_utility",
            "save_memory"
        )

        internal val APP_CONTROL_CATEGORIES = listOf(
            "recording",
            "notes_pdf",
            "sos",
            "documents",
            "band",
            "memory_fields",
            "settings",
            "task_control",
            "chat_history",
            "virtual_browser",
            "mode_nav",
            "direct_system",
            "screen_highlight",
            "music",
            "utility"
        )

        internal val MUSIC_CONTROL_ACTIONS = listOf(
            "play_music", "play_track_at", "search_music", "download_music",
            "pause_music", "resume_music", "stop_music",
            "next_track", "previous_track",
            "seek_music", "seek_forward", "seek_backward",
            "set_shuffle", "toggle_shuffle", "set_repeat", "cycle_repeat",
            "list_queue", "list_offline_music", "delete_offline_music", "music_status"
        )

        internal val APP_CONTROL_ACTIONS = listOf(
            // recording
            "start_recording", "stop_recording_make_pdf", "get_recording_status", "set_lecture_mic",
            // notes_pdf
            "list_notes_pdfs", "open_note_pdf", "share_note_pdf", "delete_note_pdf", "read_note_aloud", "generate_topic_notes_pdf", "generate_topic_notes_pdf",
            // sos
            "list_sos_contacts", "save_sos_contact", "delete_sos_contact", "set_primary_sos_contact", "trigger_sos",
            // documents
            "list_documents", "save_text_document", "pick_document_from_phone", "open_document", "release_or_share_document", "delete_document",
            // band
            "band_status", "list_paired_bands", "connect_band", "disconnect_band", "bind_band", "unbind_band", "set_hardware_lock", "test_band_audio", "mute_voice", "unmute_voice",
            // memory_fields
            "list_memories", "save_memory", "delete_memory", "list_saved_fields", "save_user_field", "delete_user_field",
            // settings (every TapMind setting & toggle)
            "get_full_app_state", "set_vision_power", "set_demo_max_streaming", "set_screen_highlighter",
            "set_floating_tts_mode", "set_floating_skydive", "set_auto_intent_routing",
            "set_offline_voice_language", "set_thinking_level", "set_task_sub_mode", "download_offline_voice",
            // task_control (live task & plan control)
            "get_task_status", "pause_task", "resume_task", "stop_task",
            "list_task_plan", "clear_task_plan", "delete_task_plan_item", "run_saved_plan",
            // chat_history
            "list_chat_sessions", "switch_chat_session", "delete_chat_session", "new_task_chat", "new_normal_chat",
            // virtual_browser
            "vb_open", "vb_inspect", "vb_action", "vb_close",
            // music (in-app player + offline downloads)
            "play_music", "play_track_at", "search_music", "download_music",
            "pause_music", "resume_music", "stop_music",
            "next_track", "previous_track",
            "seek_music", "seek_forward", "seek_backward",
            "set_shuffle", "toggle_shuffle", "set_repeat", "cycle_repeat",
            "list_queue", "list_offline_music", "delete_offline_music", "music_status",
            // mode_nav
            "dispatch_to_task_mode", "update_running_task",
            "switch_to_task_mode", "switch_to_normal_mode", "switch_to_plan_mode", "switch_to_execute_mode",
            "open_app_tab", "switch_translator", "set_activation_mode", "set_wake_word",
            // direct_system
            "direct_system_api",
            // screen_highlight
            "inspect_current_screen", "highlight_on_screen", "clear_screen_highlight",
            // utility
            "get_time_date_battery_band", "set_study_timer", "cancel_study_timer", "stop_alarm"
        )

        internal fun buildNormalAiToolsJsonArray(): JSONArray {
            val allAppControlActions = APP_CONTROL_ACTIONS

            return JSONArray()
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
                                .put(
                                    "description",
                                    "Search live Google News & Web for real-time facts, matches, scores, schedules, weather, news, or prices."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject().put(
                                                "query",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("description", "Complete English search query")
                                            )
                                        )
                                        .put("required", JSONArray().put("query"))
                                )
                        )
                )
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", TapMindLiveGoogleSearchEngine.TOOL_NAME_DEEP_RESEARCH)
                                .put(
                                    "description",
                                    "Perform thorough Deep Research across multiple online websites (reads full webpage articles + Google News + DuckDuckGo + Bing News) whenever user asks for deep research, detailed online research, or full comparison."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put(
                                                    "topic",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put("description", "Main research topic in English")
                                                )
                                                .put(
                                                    "sub_queries",
                                                    JSONObject()
                                                        .put("type", "array")
                                                        .put("items", JSONObject().put("type", "string"))
                                                        .put("description", "Optional 2-3 focused sub-queries to research across sites")
                                                )
                                        )
                                        .put("required", JSONArray().put("topic"))
                                )
                        )
                )
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "set_thinking_level")
                                .put(
                                    "description",
                                    "Dynamically adjust your own reasoning depth based on query complexity (default, medium, max). Zero hardcoding."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put(
                                                    "level",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put("enum", JSONArray(listOf("default", "medium", "max")))
                                                )
                                                .put("reason", JSONObject().put("type", "string"))
                                        )
                                        .put("required", JSONArray().put("level"))
                                )
                        )
                )
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "music_control")
                                .put(
                                    "description",
                                    "Control TapMind's built-in music player (play exact song/criteria, seek, queue, shuffle, repeat, download offline, live playback status)."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put(
                                                    "action",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put("enum", JSONArray(MUSIC_CONTROL_ACTIONS))
                                                )
                                                .put("query", JSONObject().put("type", "string").put("description", "Clean song title"))
                                                .put("artist", JSONObject().put("type", "string"))
                                                .put("criteria", JSONObject().put("type", "string"))
                                                .put("index", JSONObject().put("type", "integer"))
                                                .put("track_id", JSONObject().put("type", "string"))
                                                .put("position_sec", JSONObject().put("type", "integer"))
                                                .put("delta_sec", JSONObject().put("type", "integer"))
                                                .put("enabled", JSONObject().put("type", "boolean"))
                                                .put("repeat_mode", JSONObject().put("type", "string"))
                                                .put("offline_only", JSONObject().put("type", "boolean"))
                                        )
                                        .put("required", JSONArray().put("action"))
                                )
                        )
                )
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "app_control")
                                .put(
                                    "description",
                                    "Run real TapMind features (recording, notes_pdf, sos, documents, band, memory_fields, music, mode_nav, direct_system, screen_highlight, utility)."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put(
                                                    "category",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put("enum", JSONArray(APP_CONTROL_CATEGORIES))
                                                )
                                                .put(
                                                    "action",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put("enum", JSONArray(allAppControlActions))
                                                )
                                                .put("query", JSONObject().put("type", "string").put("description", "Clean title/keywords"))
                                                .put("artist", JSONObject().put("type", "string"))
                                                .put("criteria", JSONObject().put("type", "string").put("description", "Mood/genre/lang"))
                                                .put("name", JSONObject().put("type", "string"))
                                                .put("phone", JSONObject().put("type", "string"))
                                                .put("key", JSONObject().put("type", "string"))
                                                .put("label", JSONObject().put("type", "string"))
                                                .put(
                                                    "content",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put("description", "Task blueprint, direct_system JSON, or note/memory text.")
                                                )
                                                .put("extension", JSONObject().put("type", "string"))
                                                .put("channel", JSONObject().put("type", "string"))
                                                .put("mic_source", JSONObject().put("type", "string"))
                                                .put("direction", JSONObject().put("type", "string"))
                                                .put("mode", JSONObject().put("type", "string"))
                                                .put("language", JSONObject().put("type", "string"))
                                                .put("index", JSONObject().put("type", "integer"))
                                                .put("id", JSONObject().put("type", "integer"))
                                                .put("target_tab", JSONObject().put("type", "string"))
                                                .put("minutes", JSONObject().put("type", "integer"))
                                                .put("enabled", JSONObject().put("type", "boolean"))
                                                .put("x", JSONObject().put("type", "integer"))
                                                .put("y", JSONObject().put("type", "integer"))
                                                .put("width", JSONObject().put("type", "integer"))
                                                .put("height", JSONObject().put("type", "integer"))
                                                .put("shape", JSONObject().put("type", "string"))
                                                .put("spotlight", JSONObject().put("type", "boolean"))
                                                .put("duration_ms", JSONObject().put("type", "integer"))
                                        )
                                        .put("required", JSONArray(listOf("category", "action")))
                                )
                        )
                )
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "phone_utility")
                                .put(
                                    "description",
                                    "Run phone/band utilities: get_time_date_battery_band, set_study_timer, cancel_study_timer, stop_alarm, trigger_sos, switch_translator, start_lecture_recording, stop_lecture_recording."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put(
                                                    "action",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put(
                                                            "enum",
                                                            JSONArray(
                                                                listOf(
                                                                    "get_time_date_battery_band",
                                                                    "set_study_timer",
                                                                    "cancel_study_timer",
                                                                    "stop_alarm",
                                                                    "trigger_sos",
                                                                    "switch_translator",
                                                                    "start_lecture_recording",
                                                                    "stop_lecture_recording"
                                                                )
                                                            )
                                                        )
                                                )
                                                .put("minutes", JSONObject().put("type", "integer"))
                                                .put("label", JSONObject().put("type", "string"))
                                                .put("direction", JSONObject().put("type", "string"))
                                        )
                                        .put("required", JSONArray().put("action"))
                                )
                        )
                )
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "save_memory")
                                .put(
                                    "description",
                                    "Save a lasting personal user fact (name, exam, goal, city, preference) to long-term memory."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put("key", JSONObject().put("type", "string"))
                                                .put("value", JSONObject().put("type", "string"))
                                        )
                                        .put("required", JSONArray(listOf("key", "value")))
                                )
                        )
                )
        }

        internal const val MAX_EMPTY_REPLY_RETRIES = 2

        internal fun retryAnnouncementForAttempt(attemptNumber: Int): Pair<String, String> {
            return when (attemptNumber) {
                1 -> "🔄 जवाब साफ़ नहीं मिला — रिट्राई 1/2 कर रहा हूँ..." to
                    "जवाब साफ़ नहीं मिला, पहली बार रिट्राई कर रहा हूँ।"
                else -> "🔄 अभी भी साफ़ जवाब नहीं मिला — रिट्राई 2/2 कर रहा हूँ..." to
                    "अभी भी जवाब नहीं मिला, दूसरी बार रिट्राई कर रहा हूँ।"
            }
        }

        internal fun describeNormalToolCallHindi(callName: String, argsObj: JSONObject): String {
            return when (callName.trim().lowercase()) {
                TapMindLiveGoogleSearchEngine.TOOL_NAME_DEEP_RESEARCH ->
                    "ऑनलाइन वेबसाइट्स से डीप रिसर्च कर रहा हूँ।"
                TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH, "google_search" ->
                    "गूगल पर लाइव जानकारी सर्च कर रहा हूँ।"
                "set_thinking_level" ->
                    "सोचने की गहराई एडजस्ट कर रहा हूँ।"
                "save_memory" ->
                    "आपकी जानकारी याद रख रहा हूँ।"
                "phone_utility" ->
                    "फ़ोन यूटिलिटी चला रहा हूँ।"
                "music_control",
                "play_music", "play_track_at", "search_music", "download_music",
                "pause_music", "resume_music", "stop_music",
                "next_track", "previous_track",
                "seek_music", "seek_forward", "seek_backward",
                "set_shuffle", "toggle_shuffle", "set_repeat", "cycle_repeat",
                "list_queue", "list_offline_music", "delete_offline_music", "music_status" -> {
                    val action = if (callName.equals("music_control", ignoreCase = true)) {
                        argsObj.optString("action").trim().lowercase()
                    } else {
                        callName.trim().lowercase()
                    }
                    when (action) {
                        "play_music", "play_track_at" -> "टैपमाइंड म्यूज़िक में गाना खोजकर चला रहा हूँ।"
                        "search_music" -> "टैपमाइंड म्यूज़िक में गाना सर्च कर रहा हूँ।"
                        "download_music" -> "गाना ऑफ़लाइन डाउनलोड कर रहा हूँ।"
                        "pause_music" -> "गाना पॉज़ कर रहा हूँ।"
                        "resume_music" -> "गाना फिर से चालू कर रहा हूँ।"
                        "stop_music" -> "गाना बंद कर रहा हूँ।"
                        "next_track" -> "अगला गाना लगा रहा हूँ।"
                        "previous_track" -> "पिछला गाना लगा रहा हूँ।"
                        "seek_music", "seek_forward", "seek_backward" -> "गाने का टाइम आगे पीछे कर रहा हूँ।"
                        "set_shuffle", "toggle_shuffle" -> "शफ़ल मोड बदल रहा हूँ।"
                        "set_repeat", "cycle_repeat" -> "रिपीट मोड बदल रहा हूँ।"
                        "music_status", "list_queue", "list_offline_music" -> "म्यूज़िक का लाइव स्टेटस देख रहा हूँ।"
                        else -> "टैपमाइंड म्यूज़िक कंट्रोल कर रहा हूँ।"
                    }
                }
                "app_control" -> {
                    when (argsObj.optString("category").trim().lowercase()) {
                        "music" -> "टैपमाइंड म्यूज़िक कंट्रोल कर रहा हूँ।"
                        "recording" -> "रिकॉर्डिंग कंट्रोल कर रहा हूँ।"
                        "notes_pdf" -> "नोट्स और पीडीएफ फीचर चला रहा हूँ।"
                        "sos" -> "इमरजेंसी एसओएस सेटिंग देख रहा हूँ।"
                        "documents" -> "डॉक्यूमेंट्स ओपन कर रहा हूँ।"
                        "band" -> "स्मार्ट बैंड सेटिंग चेक कर रहा हूँ।"
                        "settings" -> "ऐप की सेटिंग अपडेट कर रहा हूँ।"
                        "task_control" -> "टास्क मोड को कंट्रोल कर रहा हूँ।"
                        "chat_history" -> "चैट हिस्ट्री अपडेट कर रहा हूँ।"
                        "virtual_browser" -> "वर्चुअल ब्राउज़र चला रहा हूँ।"
                        "mode_nav" -> "स्क्रीन और मोड बदल रहा हूँ।"
                        "direct_system" -> "सिस्टम सेटिंग बदल रहा हूँ।"
                        "memory_fields" -> "मेमोरी अपडेट कर रहा हूँ।"
                        else -> "ऐप का फीचर चला रहा हूँ।"
                    }
                }
                else -> "जरूरी टूल चला रहा हूँ।"
            }
        }

        private fun isPredominantlyAsciiEnglish(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            if (letters.isEmpty()) return false
            val devanagariCount = letters.count { it in '\u0900'..'\u097F' }
            return devanagariCount == 0
        }
    }
}
