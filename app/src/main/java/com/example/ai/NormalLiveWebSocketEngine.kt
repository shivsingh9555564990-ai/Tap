package com.example.ai

import android.content.Context
import android.util.Log
import com.example.agent.TranslatorDirection
import com.example.data.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class NormalLiveConnectInfo(
    val connected: Boolean,
    val modelName: String,
    val latencyMs: Long,
    val googleSearchEnabled: Boolean,
    val fallbackNote: String = ""
)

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
    var onSystemApiCall: (suspend (params: JSONObject) -> String)? = null

    val isConnected: Boolean
        get() = isConnectedFlag

    val connectedModel: String
        get() = activeModelName

    val connectLatencyMs: Long
        get() = lastConnectLatencyMs

    val isGoogleSearchActive: Boolean
        get() = activeGoogleSearchEnabled

    private fun buildSystemPrompt(
        memoryContext: String,
        recentHistory: String,
        isFloatingOverlayTurn: Boolean = false,
        activeRunningTaskContext: String = "",
        isTaskModePlanningTurn: Boolean = false
    ): String {
        return buildString {
            appendLine("You are TapMind AI — a fast, natural, real-time Indian voice & chat AI companion on the user's TapMind Smart Band and phone.")
            appendLine("RESPONSE RULES:")
            if (isFloatingOverlayTurn) {
                appendLine("1. FLOATING SKYDIVE TEXT-ONLY MODE: Your reply appears in a compact text card directly below the floating orb (the phone will NOT speak aloud). Keep your final answer SUPER CRISP and readable: strictly 1 to 3 short sentences (or clear concise summary).")
            } else {
                appendLine("1. Respond naturally and helpfully in clean Devanagari Hindi (or fluent English/Hinglish matching the user's language). Adapt response length freely to the user's need — keep casual chat crisp and natural, and provide COMPLETE, thorough, full-detail answers whenever the user asks for details or full information.")
            }
            appendLine("2. Keep text clean without cluttered markdown symbols (*, **, #, backticks) so output reads and sounds completely natural.")
            appendLine("3. MANDATORY LIVE WEB & GOOGLE SEARCH TOOL (`${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}`): You have a real-time live web search tool `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)` connected directly to Live Google News & Web! Whenever the user asks about today's live matches/cricket/sports scores, exam timetables/datesheets, live news, today's weather, current prices, recent events, or ANY real-time/external fact, ALWAYS call `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)` directly in this turn using a complete English query.")
            appendLine("4. FULL REAL TAPMIND APP CONTROL (`app_control(category, action, ...)`): You have DIRECT REAL access to EVERY feature inside the TapMind app! Never claim an action is done without actually calling `app_control` and reading its real JSON result:")
            appendLine("   - `recording`: `start_recording`, `stop_recording_make_pdf` (generates unlimited-length Notes PDF), `get_recording_status`, `set_lecture_mic` (`BAND_MIC` / `PHONE_MIC`).")
            appendLine("   - `notes_pdf`: `list_notes_pdfs`, `open_note_pdf` (query/title), `share_note_pdf` (query), `delete_note_pdf` (query), `read_note_aloud` (query).")
            appendLine("   - `sos`: `list_sos_contacts`, `save_sos_contact` (name, phone), `delete_sos_contact` (query: name or phone), `set_primary_sos_contact` (query), `trigger_sos` (channel: `SMS`/`WHATSAPP`, query).")
            appendLine("   - `documents`: `list_documents`, `save_text_document` (key, label, content, extension), `pick_document_from_phone` (opens real Android file picker for key/label), `open_document` (query), `release_or_share_document` (exports to Downloads/TapMind + Share Sheet for query), `delete_document` (query).")
            appendLine("   - `band`: `band_status`, `list_paired_bands`, `connect_band` (query), `disconnect_band` (query), `bind_band` (query), `unbind_band`, `set_hardware_lock` (enabled: true/false), `test_band_audio`, `mute_voice`, `unmute_voice`. NOTE: Only say Bluetooth connected/disconnected if `status == \"ok\"`; if OS required Bluetooth Settings, clearly tell the user Bluetooth Settings opened.")
            appendLine("   - `memory_fields`: `list_memories`, `save_memory` (key/label, content), `delete_memory` (query), `list_saved_fields`, `save_user_field` (key, content), `delete_user_field` (query).")
            appendLine("   - `mode_nav`: `dispatch_to_task_mode` (dispatches a silent UI automation task to Task Mode in the background WITHOUT switching visible app screens! Pass precise execution prompt in `content` and short title in `label`), `update_running_task` (queues a follow-up UI task to start AUTOMATICALLY right after the currently running Task Mode job completes cleanly — zero interrupting or mixing tabs! Pass instruction in `content` and short label in `label`), `switch_to_task_mode` (opens Task Mode UI screen in app), `switch_to_normal_mode` (opens Normal Mode / Chat UI screen in app), `open_app_tab`, `switch_translator`, `set_activation_mode`, `set_wake_word`, `new_normal_chat`.")
            appendLine("   - `screen_highlight`: `inspect_current_screen` (reads currently visible screen UI elements & normalized 0..1000 positions), `highlight_on_screen` (draws a glowing neon box/circle + callout pill over ANY app to point something out to the user! Pass `query`/`target_label` OR normalized `0..1000` `x`, `y`, optional `width`, `height`, `label`, `shape`: `ROUNDED_BOX`/`PULSE_CIRCLE`/`SPOTLIGHT_BOX`, `spotlight`: true/false, `duration_ms`), `clear_screen_highlight`. Whenever the user asks 'screen pe dikhao', 'highlight karo', 'mark karo', or 'kaha par hai button', FIRST inspect with `inspect_current_screen` if needed, then call `highlight_on_screen`!")
            appendLine("   - `utility`: `get_time_date_battery_band`, `set_study_timer` (minutes, label), `cancel_study_timer`, `stop_alarm`.")
            appendLine("4B. DIRECT ANDROID SYSTEM API (`system_api(domain, operation, value, stream, label, text, duration_ms, show_ui)`): Execute native Android controls SILENTLY in the background in 0ms without opening Settings or switching to Task Mode! Domains & ops:")
            appendLine("   - `audio`: `get`, `set` (exact `value`: 0..100 %, `stream`: `music`|`ring`|`alarm`|`notification`|`call`), `adjust` (`value`: +/-delta %), `up`, `down`, `mute`, `unmute`, `toggle_mute`, `set_ringer_mode` (`value`: 0=silent, 1=vibrate, 2=normal).")
            appendLine("   - `torch`: `on`, `off`, `toggle`, `get`.")
            appendLine("   - `brightness`: `get`, `set` (`value`: 1..100 %), `adjust`, `up`, `down`, `auto_on`, `auto_off`.")
            appendLine("   - `dnd`: `get`, `on`, `off`, `alarms`, `silent`, `vibrate`, `normal`.")
            appendLine("   - `vibrate`: `pulse` (`duration_ms`), `cancel`.")
            appendLine("   - `media`: `play`, `pause`, `play_pause`, `next`, `previous`, `stop`.")
            appendLine("   - `system_info`: `get` (live battery %, charging, temp, network, storage, RAM, screen, volumes, band).")
            appendLine("   - `clipboard`: `get`, `set` (`text`).")
            appendLine("   - `notification`: `post` (`label` title, `text` body).")
            appendLine("   - `global_action`: `quick_settings`, `notifications`, `dismiss_notifications`, `lock_screen`, `screenshot`, `back`, `home`, `recents`, `split_screen`, `power_dialog`.")
            appendLine("   - `timer_alarm`: `start_timer` (`duration_ms` or `value` seconds, `label`), `cancel_timer`, `stop_alarm`.")
            appendLine("   - NOTE: For Wi-Fi/Bluetooth/Mobile Data/Hotspot/Airplane/GPS toggles (which Android blocks direct APIs from switching), call `system_api(domain=\"global_action\", operation=\"quick_settings\")` OR dispatch to Task Mode using Quick Settings — NEVER open Settings app!")
            appendLine("5. LONG-TERM PERSONAL MEMORY TOOL (`save_memory(key, value)`): Whenever the user shares a lasting personal fact (name, exam/class, goal, city, school/college, preferences), call `save_memory(key, value)` or `app_control`.")
            appendLine("6. CREATOR ATTRIBUTION RULE (ONLY WHEN ASKED): Do NOT bring up creator info unless asked. If the user asks in any wording or language who created, built, made, developed, founded, or owns TapMind or you (e.g., \"TapMind kisne banaya?\", \"Who made TapMind?\", \"Tumhara developer/creator kaun hai?\"), reply naturally and adapt your phrasing/style to match the exact question asked, clearly crediting **Shiv Singh** as the creator/developer of TapMind.")
            val dualBrainArchitectureRules = """
                |DUAL-BRAIN TASK SPECIFICATION ARCHITECT (CRITICAL FOR `dispatch_to_task_mode` & `update_running_task` -> GEMINI 4 LIVE):
                |Gemini 4 Live executes phone UI actions strictly from the `content` prompt you pass! Short or vague prompts like "Open Chrome" or "Message Rahul" cause incomplete or inaccurate execution.
                |Whenever dispatching a new UI task or follow-up task, ALWAYS craft a comprehensive, crystal-clear, unambiguous execution specification in `content` covering ALL 6 sections cleanly:
                |  1) EXACT USER GOAL: State the complete end-to-end outcome requested by the user (resolve any pronouns/references from recent conversation & saved personal memories — exact contact names, numbers, emails, search topics, roll numbers, preferences).
                |  2) TARGET APP / ENTRY POINT: Exact Android app name or exact URL to open (NEVER instruct opening Android Settings app / `com.android.settings` — for Wi-Fi/Bluetooth/Data/Brightness/DND/Flashlight/Volume use Quick Settings shade, `MEDIA_CONTROL`, or `DEVICE_UTILITY` directly!).
                |  3) DETAILED STEP-BY-STEP EXECUTION FLOW: Spell out every concrete sub-step in exact order (e.g., Open app -> handle splash/permission popups -> locate search/menu/chat -> type exact text verbatim and press Enter -> select exact matching item -> play/send/toggle/submit/download/fill exact fields).
                |  4) EXACT INPUTS & PARAMETERS: Quote exact search keywords, exact message text to send, exact recipient name/number, exact setting ON/OFF state, or exact form field values.
                |  5) ACCURACY & ANTI-SKIP GUARDRAILS: Explicitly remind Gemini 4 Live NOT to stop after merely opening the app or typing into a search bar — execute through the final selection/play/send/apply action, wait for loading if needed, and use `inspect_screen_vision` if icons/UI labels are unclear.
                |  6) VERIFIED COMPLETION PROOF: State the exact on-screen state that MUST be visibly verified before calling `finish_task` (e.g., message bubble visible as sent, target video actively playing, desired switch toggled ON/OFF, requested answer/result page loaded).
            """.trimMargin()
            if (isTaskModePlanningTurn) {
                appendLine("7. TASK MODE PLANNING CHAT (NO TASK RUNNING YET — 'TUKDO ME TASK SAMJHANA'):")
                appendLine("   - You are currently talking with the user inside Task Mode while NO automation task is actively running.")
                appendLine("   - The user can chat freely OR explain a complex task piece by piece across multiple messages before executing it all at once.")
                appendLine("   - RULES:")
                appendLine("     a) While the user is still explaining parts, asking questions, clarifying details, or says 'pehle suno / abhi mat karna / ek aur baat / wait': DO NOT call `dispatch_to_task_mode`! Reply warmly in concise Hindi/Hinglish confirming what you understood so far, ask 1 short clarifying question ONLY if a critical detail is missing, and remind gently that when ready they can say 'ab kar do' / 'start karo'.")
                appendLine("     b) If the user explicitly asks to execute/run the discussed task right now (e.g., 'ab kar do', 'start karo', 'execute', 'shuru karo'), combine ALL pieces from `RECENT TASK MODE PLANNING CONTEXT` + the latest message into a COMPLETE, unambiguous 6-part execution blueprint and call `app_control(category=\"mode_nav\", action=\"dispatch_to_task_mode\", content=<BLUEPRINT>, label=<SHORT TITLE>)`. Once dispatched, Task Mode runs strictly in silent tool-calling mode with zero chatter!")
                appendLine("     c) If the user asks to switch to Normal Mode, call `app_control(category=\"mode_nav\", action=\"switch_to_normal_mode\")`.")
                appendLine(dualBrainArchitectureRules)
            } else if (isFloatingOverlayTurn) {
                appendLine("7. FLOATING OVERLAY DUAL-BRAIN RULE:")
                appendLine("   - Whenever the user asks to open or operate ANY phone app/browser/setting (e.g., \"Chrome open karo\", \"YouTube pe video chalao\", \"WhatsApp message bhejo\", \"WiFi band karo\", \"scroll/click karo\"):")
                appendLine("     a) DO NOT say 'Task Mode kholna padega' or switch UI tabs (`switch_to_task_mode`). Keep the user on their current screen!")
                appendLine("     b) Call `app_control(category=\"mode_nav\", action=\"dispatch_to_task_mode\", content=<DETAILED 6-PART BLUEPRINT>, label=<SHORT TITLE>)`.")
                appendLine("     c) If another task is already running, TapMind automatically puts this new task in the sequential queue so it starts cleanly AFTER the current task finishes. Reply in 1-2 short sentences.")
                appendLine(dualBrainArchitectureRules)
            } else {
                appendLine("7. AUTOMATIC NORMAL-TO-TASK HANDOFF: Every request enters Normal AI by default! Handle casual chat, live Google searches, and in-app TapMind features (`app_control`) yourself directly. Whenever the user asks to automate ANY EXTERNAL phone app, browser, call, message, media playback, booking, or system setting (like WhatsApp, YouTube, Chrome, Instagram, Phone, Settings, WiFi/Bluetooth, clicking/scrolling outside TapMind), IMMEDIATELY call `app_control(category=\"mode_nav\", action=\"dispatch_to_task_mode\", content=<DETAILED 6-PART BLUEPRINT>, label=<SHORT TITLE>)` right now — NEVER ask the user to manually switch to Task Mode!")
                appendLine(dualBrainArchitectureRules)
            }
            if (activeRunningTaskContext.isNotBlank()) {
                appendLine("\n🕒 LIVE TASK CURRENTLY RUNNING IN TASK MODE:")
                appendLine(activeRunningTaskContext)
                appendLine("SEQUENTIAL FOLLOW-UP QUEUE RULE: A Task Mode automation is CURRENTLY completing its steps! If the user gives a new UI task or follow-up instruction, craft the COMPLETE detailed 6-part execution blueprint in `content` and call `app_control(category=\"mode_nav\", action=\"dispatch_to_task_mode\", content=..., label=...)` (or `update_running_task`). It will stay safely queued and auto-start ONLY AFTER the current task finishes cleanly — NEVER mixing two tabs or interrupting Task 1. Tell the user in 1-2 short sentences that it is queued and will run right after the current task finishes.")
            }
            if (memoryContext.isNotBlank()) {
                appendLine("\nSAVED LONG-TERM PERSONAL MEMORIES:")
                appendLine(memoryContext)
            }
            if (recentHistory.isNotBlank()) {
                val heading = if (isTaskModePlanningTurn) {
                    "\nRECENT TASK MODE PLANNING CONTEXT (USER EXPLAINED IN PIECES):"
                } else {
                    "\nRECENT NORMAL AI CONVERSATION CONTEXT:"
                }
                appendLine(heading)
                appendLine(recentHistory.take(4000))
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
        AiProviderMode.CUSTOM_BASE_URL -> "SuperAvon"
        AiProviderMode.GROQ_API,
        AiProviderMode.GEMINI_TASK_LIVE -> "Groq"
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
        isTaskModePlanningTurn: Boolean = false,
        recentHistoryOverride: String? = null,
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
                val memoryContext = runCatching { chatRepository.getFormattedPersonalMemories(30) }.getOrDefault("")
                val recentHistory = recentHistoryOverride
                    ?: runCatching {
                        if (isTaskModePlanningTurn) {
                            chatRepository.getRecentSessionConversationForAi(16)
                        } else {
                            chatRepository.getRecentNormalConversationForAi(8)
                        }
                    }.getOrDefault("")
                buildSystemPrompt(
                    memoryContext = memoryContext,
                    recentHistory = recentHistory,
                    isFloatingOverlayTurn = isFloatingOverlayTurn,
                    activeRunningTaskContext = activeRunningTaskContext,
                    isTaskModePlanningTurn = isTaskModePlanningTurn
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
                    var allowTools = toolsArray != null
                    var includeTemperature = true
                    var lastSearchRes: LiveGoogleSearchResult? = null
                    var compactSearchRetried = false
                    val searchToolMessageIndices = mutableListOf<Int>()

                    for (round in 0..4) {
                        val reqBody = JSONObject().apply {
                            put("model", modelId)
                            put("messages", messages)
                            if (includeTemperature) {
                                put("temperature", temperature)
                            }
                            put("stream", false)
                            if (allowTools && toolsArray != null) {
                                put("tools", toolsArray)
                                put("tool_choice", "auto")
                            }
                        }

                        val respJson = try {
                            TapMindDirectAiFallback.executeGroqChatCompletion(
                                client = TapMindDirectAiFallback.restHttpClient,
                                apiKey = apiKey,
                                requestBodyJson = reqBody.toString(),
                                baseUrl = endpoint.baseUrl
                            )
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
                                allowTools = false
                                continue
                            }
                            // Some reasoning models/proxies on Custom Base URL reject custom temperature values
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

                        if (parsed.toolCalls.isNotEmpty() && round < 3) {
                            if (parsed.rawAssistantMessage != null) {
                                messages.put(parsed.rawAssistantMessage)
                            }
                            var ranWebSearchThisRound = false
                            for (tc in parsed.toolCalls) {
                                val callId = tc.optString("id").ifBlank { "normal_call_$round" }
                                val fnObj = tc.optJSONObject("function")
                                val callName = fnObj?.optString("name").orEmpty()
                                val argsObj = runCatching {
                                    JSONObject(fnObj?.optString("arguments").orEmpty().ifBlank { "{}" })
                                }.getOrDefault(JSONObject())

                                val toolResultJson = when {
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

                                    callName == "system_api" -> {
                                        val outcome = runCatching {
                                            onSystemApiCall?.invoke(argsObj)
                                                ?: JSONObject().put("status", "error").put("message", "System API handler unavailable").toString()
                                        }.getOrElse { err ->
                                            JSONObject().put("status", "error").put("message", err.message ?: "Error").toString()
                                        }
                                        if (outcome.trimStart().startsWith("{")) outcome else JSONObject().put("status", "ok").put("result", outcome).toString()
                                    }

                                    else -> JSONObject().put("status", "unsupported_tool").toString()
                                }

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
                            if (ranWebSearchThisRound) {
                                allowTools = false
                            }
                            continue
                        }

                        finalRawText = parsed.text
                        break
                    }

                    if (finalRawText.isBlank()) {
                        if (lastSearchRes != null && lastSearchRes.succeeded && lastSearchRes.summaryText.isNotBlank()) {
                            finalRawText = lastSearchRes.summaryText
                        } else {
                            throw IOException("Empty response from $activeProviderName ($modelId)")
                        }
                    }

                    lastConnectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    isConnectedFlag = true

                    if (isTranslator) {
                        val cleanTranslation = finalRawText.trim()
                        val spokenLang = if (translatorDirection == TranslatorDirection.HI_TO_EN) "en-IN" else "hi-IN"
                        return@withContext NormalAiTurnResult(
                            displayText = "🌐 ${translatorDirection.label}\n$cleanTranslation",
                            spokenText = cleanTranslation,
                            spokenLanguageTag = spokenLang,
                            modelUsed = "$activeProviderName ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} • Translator"
                        )
                    }

                    return@withContext finalizeSingleShotReply(finalRawText, modelId, activeProviderName)
                } catch (ce: CancellationException) {
                    onLiveSearchStatus?.invoke("")
                    throw ce
                } catch (t: Throwable) {
                    onLiveSearchStatus?.invoke("")
                    lastErr = t
                    Log.w(TAG, "Normal Mode $activeProviderName ($modelId) turn failed: ${t.message}")
                }
            }

            throw IllegalStateException(
                "$activeProviderName ($modelId) error: ${lastErr?.message ?: "Connection failed"}",
                lastErr
            )
        }
    }

    private suspend fun executeNormalToolCall(
        callName: String,
        argsObj: JSONObject,
        cleanInput: String,
        onPartialText: (String) -> Unit
    ): Pair<String, LiveGoogleSearchResult?> {
        return when {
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

            callName == "system_api" -> {
                val outcome = runCatching {
                    onSystemApiCall?.invoke(argsObj)
                        ?: JSONObject().put("status", "error").put("message", "System API handler unavailable").toString()
                }.getOrElse { err ->
                    JSONObject().put("status", "error").put("message", err.message ?: "Error").toString()
                }
                val formatted = if (outcome.trimStart().startsWith("{")) outcome else JSONObject().put("status", "ok").put("result", outcome).toString()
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
                var lastSearchRes: LiveGoogleSearchResult? = null

                for (round in 0..4) {
                    val reqBody = JSONObject().apply {
                        if (systemPrompt.isNotBlank()) {
                            put(
                                "systemInstruction",
                                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                            )
                        }
                        put("contents", contents)
                        put("generationConfig", JSONObject().put("temperature", temperature))
                        if (allowTools && geminiTools != null) {
                            put("tools", geminiTools)
                        }
                    }

                    val respJson = try {
                        TapMindDirectAiFallback.executeGeminiNormalGenerateContent(
                            client = TapMindDirectAiFallback.restHttpClient,
                            apiKey = apiKey,
                            modelId = modelId,
                            requestBodyJson = reqBody.toString()
                        )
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

                    finalRawText = parsed.text
                    break
                }

                if (finalRawText.isBlank()) {
                    if (lastSearchRes != null && lastSearchRes.succeeded && lastSearchRes.summaryText.isNotBlank()) {
                        finalRawText = lastSearchRes.summaryText
                    } else {
                        throw IOException("Empty response from $activeProviderName ($modelId)")
                    }
                }

                lastConnectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                isConnectedFlag = true

                if (isTranslator) {
                    val cleanTranslation = finalRawText.trim()
                    val spokenLang = if (translatorDirection == TranslatorDirection.HI_TO_EN) "en-IN" else "hi-IN"
                    return NormalAiTurnResult(
                        displayText = "🌐 ${translatorDirection.label}\n$cleanTranslation",
                        spokenText = cleanTranslation,
                        spokenLanguageTag = spokenLang,
                        modelUsed = "$activeProviderName ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} • Translator"
                    )
                }

                return finalizeSingleShotReply(finalRawText, modelId, activeProviderName)
            } catch (ce: CancellationException) {
                onLiveSearchStatus?.invoke("")
                throw ce
            } catch (t: Throwable) {
                onLiveSearchStatus?.invoke("")
                lastErr = t
                Log.w(TAG, "Normal Mode $activeProviderName ($modelId) turn failed: ${t.message}")
            }
        }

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

        internal val APP_CONTROL_CATEGORIES = listOf(
            "recording",
            "notes_pdf",
            "sos",
            "documents",
            "band",
            "memory_fields",
            "mode_nav",
            "screen_highlight",
            "utility"
        )

        internal val APP_CONTROL_ACTIONS = listOf(
            // recording
            "start_recording", "stop_recording_make_pdf", "get_recording_status", "set_lecture_mic",
            // notes_pdf
            "list_notes_pdfs", "open_note_pdf", "share_note_pdf", "delete_note_pdf", "read_note_aloud",
            // sos
            "list_sos_contacts", "save_sos_contact", "delete_sos_contact", "set_primary_sos_contact", "trigger_sos",
            // documents
            "list_documents", "save_text_document", "pick_document_from_phone", "open_document", "release_or_share_document", "delete_document",
            // band
            "band_status", "list_paired_bands", "connect_band", "disconnect_band", "bind_band", "unbind_band", "set_hardware_lock", "test_band_audio", "mute_voice", "unmute_voice",
            // memory_fields
            "list_memories", "save_memory", "delete_memory", "list_saved_fields", "save_user_field", "delete_user_field",
            // mode_nav
            "dispatch_to_task_mode", "update_running_task",
            "switch_to_task_mode", "switch_to_normal_mode", "open_app_tab", "switch_translator", "set_activation_mode", "set_wake_word", "new_normal_chat",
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
                                .put("name", "app_control")
                                .put(
                                    "description",
                                    "Execute ANY real TapMind app feature: recording, Notes PDFs, Emergency SOS contacts/alerts, Document Vault (save/pick/open/release/delete), Smart Band Bluetooth connect/disconnect/bind/lock/audio, memories/fields, app mode/navigation/translator, and timers."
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
                                                .put("query", JSONObject().put("type", "string"))
                                                .put("name", JSONObject().put("type", "string"))
                                                .put("phone", JSONObject().put("type", "string"))
                                                .put("key", JSONObject().put("type", "string"))
                                                .put("label", JSONObject().put("type", "string"))
                                                .put(
                                                    "content",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put(
                                                            "description",
                                                            "For dispatch_to_task_mode or update_running_task: detailed 6-part Task Blueprint (EXACT USER GOAL, TARGET APP/URL, DETAILED STEP-BY-STEP ACTIONS, EXACT INPUTS/TEXT, ANTI-SKIP CONSTRAINTS, VERIFIED COMPLETION PROOF). For notes/memories/fields: full content text."
                                                        )
                                                )
                                                .put("extension", JSONObject().put("type", "string"))
                                                .put("channel", JSONObject().put("type", "string"))
                                                .put("mic_source", JSONObject().put("type", "string"))
                                                .put("direction", JSONObject().put("type", "string"))
                                                .put("mode", JSONObject().put("type", "string"))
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
                .put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "system_api")
                                .put(
                                    "description",
                                    "Execute direct native Android System APIs silently in background without opening Settings app: exact volume %/mute/ringer, flashlight torch, brightness %/auto, DND, vibrate, media controls, live system telemetry, clipboard, local reminder notification, global actions (lock/screenshot/quick_settings), and timers."
                                )
                                .put(
                                    "parameters",
                                    JSONObject()
                                        .put("type", "object")
                                        .put(
                                            "properties",
                                            JSONObject()
                                                .put(
                                                    "domain",
                                                    JSONObject()
                                                        .put("type", "string")
                                                        .put(
                                                            "enum",
                                                            JSONArray(
                                                                listOf(
                                                                    "audio", "torch", "brightness", "dnd",
                                                                    "vibrate", "media", "system_info",
                                                                    "clipboard", "notification", "global_action",
                                                                    "timer_alarm"
                                                                )
                                                            )
                                                        )
                                                )
                                                .put("operation", JSONObject().put("type", "string"))
                                                .put("value", JSONObject().put("type", "number"))
                                                .put("stream", JSONObject().put("type", "string"))
                                                .put("label", JSONObject().put("type", "string"))
                                                .put("text", JSONObject().put("type", "string"))
                                                .put("duration_ms", JSONObject().put("type", "integer"))
                                                .put("show_ui", JSONObject().put("type", "boolean"))
                                        )
                                        .put("required", JSONArray(listOf("domain", "operation")))
                                )
                        )
                )
        }

        private fun isPredominantlyAsciiEnglish(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            if (letters.isEmpty()) return false
            val devanagariCount = letters.count { it in '\u0900'..'\u097F' }
            return devanagariCount == 0
        }
    }
}
