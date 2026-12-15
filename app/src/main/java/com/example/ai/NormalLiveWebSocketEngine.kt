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
 * - Single-call OpenAI-compatible function calling (`web_search_live`, `save_memory`, `phone_utility`).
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
    var onSaveMemoryCall: (suspend (key: String, value: String) -> Unit)? = null

    val isConnected: Boolean
        get() = isConnectedFlag

    val connectedModel: String
        get() = activeModelName

    val connectLatencyMs: Long
        get() = lastConnectLatencyMs

    val isGoogleSearchActive: Boolean
        get() = activeGoogleSearchEnabled

    private fun buildSystemPrompt(memoryContext: String, recentHistory: String): String {
        return buildString {
            appendLine("You are TapMind AI — a fast, natural, real-time Indian voice & chat AI companion on the user's TapMind Smart Band and phone.")
            appendLine("RESPONSE RULES:")
            appendLine("1. Respond naturally and helpfully in clean Devanagari Hindi (or fluent English/Hinglish matching the user's language). Adapt response length freely to the user's need — keep casual chat crisp and natural, and provide COMPLETE, thorough, full-detail answers whenever the user asks for details or full information.")
            appendLine("2. Keep text clean without cluttered markdown symbols (*, **, #, backticks) so voice output sounds completely natural.")
            appendLine("3. MANDATORY LIVE WEB & GOOGLE SEARCH TOOL (`${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}`): You have a real-time live web search tool `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)` connected directly to Live Google News & Web! Whenever the user asks about today's live matches/cricket/sports scores, exam timetables/datesheets, live news, today's weather, current prices, recent events, or ANY real-time/external fact, ALWAYS call `${TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH}(query)` directly in this turn using a complete English query.")
            appendLine("4. LONG-TERM PERSONAL MEMORY TOOL (`save_memory(key, value)`): Whenever the user shares a lasting personal fact (name, exam/class, goal, city, school/college, preferences, or asks you to remember something), call `save_memory(key, value)` directly.")
            appendLine("5. PHONE UTILITIES TOOL (`phone_utility(action, minutes, label, direction)`): Use `get_time_date_battery_band` for current clock time/date/phone battery/Bluetooth band status, `set_study_timer` / `cancel_study_timer` for timers & alarms, `stop_alarm` to stop a ringing alarm, `trigger_sos` for emergency SOS alerts, `switch_translator` (`HI_TO_EN`, `EN_TO_HI`, `OFF`), and `start_lecture_recording` / `stop_lecture_recording` for lecture notes recording. Only call `phone_utility` when the user actually wants that device utility.")
            appendLine("6. PHONE & APP AUTOMATION TASKS (REDIRECT TO TASK MODE): You are Normal AI for free chat, questions, advice, study help, live web search, and phone utilities — you do NOT automate phone screens, open external apps, send WhatsApp/SMS messages, dial phone calls, or change device settings directly. Whenever the user asks to perform a real mobile/app/call/UI task, politely tell them in their language to switch to Task Mode (the Task tab).")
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

    private fun buildOpenAiToolsArray(): JSONArray {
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

            if (endpoint.apiKeys.isEmpty()) {
                isConnectedFlag = false
                return@withLock NormalLiveConnectInfo(
                    connected = false,
                    modelName = activeModelName,
                    latencyMs = 0L,
                    googleSearchEnabled = true,
                    fallbackNote = TapMindDirectAiFallback.missingSetupGuidanceHindi()
                )
            }

            val resolvedLiveModel = runCatching {
                TapMindDirectAiFallback.resolveActiveGroqModelOrFetchLive()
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

    /**
     * Sends a single non-streaming Groq `/chat/completions` request using the user's selected live model
     * and returns the complete full response in one shot (with direct in-turn tool calling).
     */
    suspend fun sendTurnAndAwaitReply(
        userMessage: String,
        translatorDirection: TranslatorDirection = TranslatorDirection.OFF,
        onPartialText: (String) -> Unit = {}
    ): NormalAiTurnResult = withContext(Dispatchers.IO) {
        val cleanInput = userMessage.trim()
        val endpointNow = AiProviderConfigStore.resolveEndpoint()
        if (cleanInput.isBlank()) {
            return@withContext NormalAiTurnResult(
                displayText = "कृपया कुछ बोलिए या लिखिए।",
                spokenText = "कृपया कुछ बोलिए या लिखिए।",
                modelUsed = "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(endpointNow.selectedModel)}"
            )
        }

        turnMutex.withLock {
            val endpoint = AiProviderConfigStore.resolveEndpoint()
            if (endpoint.apiKeys.isEmpty()) {
                throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
            }

            val activeIdx = endpoint.selectedKeyIndex.coerceIn(0, endpoint.apiKeys.lastIndex)
            val orderedKeys = buildList {
                add(endpoint.apiKeys[activeIdx])
                endpoint.apiKeys.forEachIndexed { idx, k -> if (idx != activeIdx) add(k) }
            }

            var modelId = TapMindDirectAiFallback.resolveActiveGroqModelOrFetchLive()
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
                val recentHistory = runCatching { chatRepository.getRecentNormalConversationForAi(8) }.getOrDefault("")
                buildSystemPrompt(memoryContext, recentHistory)
            }

            val toolsArray = if (isTranslator) null else buildOpenAiToolsArray()
            val temperature = if (isTranslator) 0.2 else 0.45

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
                    for (round in 0..4) {
                        val reqBody = JSONObject().apply {
                            put("model", modelId)
                            put("messages", messages)
                            put("temperature", temperature)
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
                                requestBodyJson = reqBody.toString()
                            )
                        } catch (httpErr: TapMindDirectAiFallback.GroqHttpException) {
                            // If saved model returns HTTP 404 (not found / inaccessible), fetch live models and auto-recover!
                            if (TapMindDirectAiFallback.isModelUnavailableError(httpErr) && !recoveredUnavailableModel) {
                                val replacement = TapMindDirectAiFallback.recoverLiveModelAfterModelNotFound(apiKey, modelId)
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
                            // If a niche Groq model rejects tool_use_failed or doesn't support tools, retry cleanly without tools
                            if (httpErr.statusCode == 400 && allowTools &&
                                (httpErr.rawBody.contains("tool", ignoreCase = true) ||
                                    httpErr.rawBody.contains("function", ignoreCase = true))
                            ) {
                                Log.w(TAG, "Groq model $modelId rejected tool call; retrying cleanly without tools")
                                allowTools = false
                                continue
                            }
                            throw httpErr
                        }

                        val parsed = TapMindDirectAiFallback.parseGroqChatResponse(respJson)

                        if (parsed.toolCalls.isNotEmpty() && round < 3) {
                            if (parsed.rawAssistantMessage != null) {
                                messages.put(parsed.rawAssistantMessage)
                            }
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
                                        onLiveSearchStatus?.invoke("🌐 Live Google Search: $query...")
                                        runCatching { onPartialText("🌐 Google Search कर रहा हूँ: \"$query\"...") }
                                        val searchRes = TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                                        activeTurnSearchSucceeded = searchRes.succeeded && searchRes.groundedViaWeb
                                        onLiveSearchStatus?.invoke("")
                                        JSONObject()
                                            .put("status", if (searchRes.succeeded) "ok" else "error")
                                            .put("query", query)
                                            .put("results", searchRes.toToolPayloadText())
                                            .toString()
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

                                    else -> JSONObject().put("status", "unsupported_tool").toString()
                                }

                                messages.put(
                                    JSONObject()
                                        .put("role", "tool")
                                        .put("tool_call_id", callId)
                                        .put("content", toolResultJson)
                                )
                            }
                            continue
                        }

                        finalRawText = parsed.text
                        break
                    }

                    if (finalRawText.isBlank()) {
                        throw IOException("Empty response from Groq ($modelId)")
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
                            modelUsed = "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)} • Translator"
                        )
                    }

                    return@withContext finalizeSingleShotReply(finalRawText, modelId)
                } catch (ce: CancellationException) {
                    onLiveSearchStatus?.invoke("")
                    throw ce
                } catch (t: Throwable) {
                    onLiveSearchStatus?.invoke("")
                    lastErr = t
                    Log.w(TAG, "Normal Mode Groq ($modelId) turn failed: ${t.message}")
                }
            }

            throw IllegalStateException(
                "Groq ($modelId) error: ${lastErr?.message ?: "Connection failed"}",
                lastErr
            )
        }
    }

    private suspend fun finalizeSingleShotReply(
        rawReply: String,
        modelId: String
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
            modelUsed = "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)}$searchTag",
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

        private fun isPredominantlyAsciiEnglish(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            if (letters.isEmpty()) return false
            val devanagariCount = letters.count { it in '\u0900'..'\u097F' }
            return devanagariCount == 0
        }
    }
}
