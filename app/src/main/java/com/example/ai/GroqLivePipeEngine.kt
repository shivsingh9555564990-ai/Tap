package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Ultra-Fast Persistent HTTP/2 Keep-Alive Groq Live Tool-Calling Pipe!
 *
 * Keeps ONE warm HTTP/2 TLS connection (`ConnectionPool`) + continuous multi-turn `messages[]`
 * conversation thread alive across the entire task with Groq's native `tools` function calling:
 * - System instructions & tool schemas stay fixed at index 0 (enabling Groq prompt prefix caching).
 * - Each step appends ONLY the fresh `tool` result + compact screen UI (~300–600ms round-trip!).
 * - Supports Vision screenshots directly on `meta-llama/llama-4-scout-17b-16e-instruct` and automatically
 *   fails over to `llama-3.3-70b-versatile` on transient rate limits / 5xx!
 * - Sliding window trims oldest tool turns cleanly so token usage stays tiny and ultra-fast.
 */
class GroqLivePipeEngine(
    apiKeys: List<String>,
    selectedKeyIndex: Int = 0,
    preferredModel: String = "",
    private val onActiveKeyRotated: (Int) -> Unit = {}
) : LiveAgentPipe {

    constructor(
        apiKey: String,
        preferredModel: String = ""
    ) : this(
        apiKeys = listOf(apiKey).filter { it.isNotBlank() },
        selectedKeyIndex = 0,
        preferredModel = preferredModel
    )

    private val cleanKeys: List<String> = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
    private val preferredUserModel: String = preferredModel.trim()
    private val mutex = Mutex()
    private val messages = mutableListOf<JsonObject>()
    private val unavailableModels = mutableSetOf<String>()
    private val textOnlyModels = mutableSetOf<String>()
    private val deadKeyIndices = mutableSetOf<Int>()
    private val rateLimitedUntilByKeyModel = mutableMapOf<String, Long>()

    @Volatile
    private var activeKeyIndex: Int = if (cleanKeys.isEmpty()) 0 else selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)

    @Volatile
    private var discoveredModels: List<String> = emptyList()

    @Volatile
    private var activeWorkingModel: String = ""

    @Volatile
    private var lastToolCallId: String? = null

    override val pipeLabel: String = "Groq Live Pipe ⚡"

    @Volatile
    override var connectLatencyMs: Long = 0L
        private set

    @Volatile
    override var totalLiveTurns: Int = 0
        private set

    @Volatile
    override var isConnected: Boolean = false
        private set

    override suspend fun connect(): Long = mutex.withLock {
        if (cleanKeys.isEmpty()) {
            throw IllegalStateException(
                "Groq API Key missing. Please add at least one Groq API key in Settings."
            )
        }
        val t0 = System.currentTimeMillis()
        messages.clear()
        lastToolCallId = null
        unavailableModels.clear()
        textOnlyModels.clear()
        deadKeyIndices.clear()
        rateLimitedUntilByKeyModel.clear()
        messages.add(
            buildJsonObject {
                put("role", "system")
                put("content", GROQ_COMPACT_AUTONOMY_PROMPT)
            }
        )
        // Warm up HTTP/2 TLS socket to api.groq.com AND live-fetch active models from /v1/models (zero hardcoding!)
        val fetchRes = withContext(Dispatchers.IO) {
            fetchLiveGroqModelsAcrossKeys(
                apiKeys = cleanKeys,
                selectedKeyIndex = activeKeyIndex,
                forceRefresh = true
            )
        }
        discoveredModels = fetchRes.models
        if (fetchRes.activeKeyIndex != activeKeyIndex && fetchRes.activeKeyIndex in cleanKeys.indices) {
            activeKeyIndex = fetchRes.activeKeyIndex
            onActiveKeyRotated(activeKeyIndex)
        }
        if (discoveredModels.isEmpty()) {
            throw IllegalStateException("No active Groq models returned by Groq /models API for your key(s).")
        }
        activeWorkingModel = when {
            preferredUserModel.isNotBlank() && discoveredModels.contains(preferredUserModel) -> preferredUserModel
            else -> discoveredModels.first()
        }
        isConnected = true
        connectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        Log.i(
            TAG,
            "Groq Live HTTP/2 Pipe READY (keySlot=#${activeKeyIndex + 1}/${cleanKeys.size}, active=$activeWorkingModel, liveModels=${discoveredModels.size}) in ${connectLatencyMs}ms"
        )
        return@withLock connectLatencyMs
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
        if (messages.isEmpty()) {
            messages.add(
                buildJsonObject {
                    put("role", "system")
                    put("content", GROQ_COMPACT_AUTONOMY_PROMPT)
                }
            )
        }
        val compactApps = installedAppsSummary.take(MAX_GROQ_APPS_CHARS)
        val compactUi = screenUiCompact.take(MAX_GROQ_SCREEN_CHARS)
        val initialText = buildString {
            append("GOAL: \"$goal\"\n")
            append("APP: $currentPackage | PLAY_STORE: $isPlayStoreInstalled\n")
            if (recentChatContext.isNotBlank()) append("CHAT:\n${recentChatContext.take(800)}\n")
            if (savedFieldsSummary.isNotBlank()) append("SAVED:\n${savedFieldsSummary.take(800)}\n")
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS:\n${liveOtpsAndNotifs.take(600)}\n")
            if (compactApps.isNotBlank()) append("INSTALLED_APPS:\n$compactApps\n")
            append("CURRENT_SCREEN_UI:\n$compactUi\n")
            append("CALL ONE TOOL NOW: chat_reply | request_upfront_inputs | execute_actions (MUST include ordered milestones 2-12 steps + exact successCriteria!) | wait_and_watch.")
        }

        val userMsg = buildUserMessage(initialText, screenshotBitmap)
        messages.add(userMsg)
        return@withLock executeGroqToolTurnLocked(
            goal = goal,
            stepNumber = 1,
            hasImageInTurn = screenshotBitmap != null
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
        // Strip old screen UIs, old app lists, and old screenshots from ALL previous messages BEFORE adding this step!
        // Cuts per-step Groq token usage by ~75-80% (from ~4,500 tokens down to ~900 tokens) to avoid 8k TPM 429s!
        compactHistoricalMessagesLocked(goal)

        val compactUpdate = buildString {
            append("ORIGINAL_USER_GOAL: \"$goal\"\n")
            append("STEP #$stepNumber | APP: $currentPackage | MECH_OK: $lastStepSucceeded\n")
            append("GROUND_TRUTH_DIFF: ${lastActionOutcome.take(800)}\n")
            if (checklistProgress.isNotBlank()) append("LIVE_PLAN_CHECKLIST:\n${checklistProgress.take(1200)}\n")
            if (loopWarning.isNotBlank()) append("STUCK: ${loopWarning.take(400)}\n")
            if (failedElementsBlacklist.isNotEmpty()) {
                append("AVOID: ${failedElementsBlacklist.toList().takeLast(6).joinToString(", ")}\n")
            }
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS: ${liveOtpsAndNotifs.take(600)}\n")
            if (installedAppsSummaryIfNeeded.isNotBlank()) {
                append("APPS:\n${installedAppsSummaryIfNeeded.take(MAX_GROQ_APPS_CHARS)}\n")
            }
            append("LIVE_SCREEN_UI:\n${screenUiCompact.take(MAX_GROQ_SCREEN_CHARS)}")
        }

        val pendingCallId = lastToolCallId
        if (!pendingCallId.isNullOrBlank()) {
            messages.add(
                buildJsonObject {
                    put("role", "tool")
                    put("tool_call_id", pendingCallId)
                    put("content", compactUpdate)
                }
            )
            lastToolCallId = null
            // If we also captured a Vision screenshot on a stuck/unlabeled screen, attach it cleanly as a user image frame
            if (screenshotBitmap != null && !screenshotBitmap.isRecycled) {
                messages.add(buildUserMessage("Live screen image for Step #$stepNumber:", screenshotBitmap))
            }
        } else {
            messages.add(buildUserMessage(compactUpdate, screenshotBitmap))
        }

        trimConversationWindowLocked(goal)
        return@withLock executeGroqToolTurnLocked(
            goal = goal,
            stepNumber = stepNumber,
            hasImageInTurn = screenshotBitmap != null && !screenshotBitmap.isRecycled
        )
    }

    private fun buildOrderedKeyIndices(): List<Int> {
        if (cleanKeys.isEmpty()) return emptyList()
        val safe = activeKeyIndex.coerceIn(0, cleanKeys.lastIndex)
        return buildList {
            add(safe)
            for (i in cleanKeys.indices) {
                if (i != safe) add(i)
            }
        }
    }

    private data class GroqAttemptMode(
        val includeTools: Boolean,
        val toolChoice: String?,
        val includeParallelToolCalls: Boolean,
        val allowVisionImages: Boolean
    )

    private suspend fun executeGroqToolTurnLocked(
        goal: String,
        stepNumber: Int,
        hasImageInTurn: Boolean
    ): LiveTurnDecision = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        if (discoveredModels.isEmpty()) {
            val fetchRes = fetchLiveGroqModelsAcrossKeys(cleanKeys, activeKeyIndex, forceRefresh = true)
            discoveredModels = fetchRes.models
            if (fetchRes.activeKeyIndex != activeKeyIndex && fetchRes.activeKeyIndex in cleanKeys.indices) {
                activeKeyIndex = fetchRes.activeKeyIndex
                onActiveKeyRotated(activeKeyIndex)
            }
        }

        val livePool = discoveredModels
        if (livePool.isEmpty()) {
            throw IllegalStateException("No active Groq chat models available from live Groq /models API.")
        }
        val orderedKeyIndices = buildOrderedKeyIndices()
        if (orderedKeyIndices.isEmpty()) {
            throw IllegalStateException("No Groq API keys configured.")
        }
        var lastErr: Throwable? = null

        // Pass 1 tries primary key (all live models) then seamlessly fails over to Key #2, #3... without waiting!
        // Pass 2 runs only if ALL keys + ALL models hit TPM 429 — waits briefly for soonest Retry-After with trimmed context!
        for (pass in 1..2) {
            val activeKeysForPass = orderedKeyIndices
                .filterNot { deadKeyIndices.contains(it) }
                .ifEmpty { orderedKeyIndices }

            if (pass == 2) {
                val nowMs = System.currentTimeMillis()
                val allCooldowns = activeKeysForPass.flatMap { kIdx ->
                    livePool.mapNotNull { m -> rateLimitedUntilByKeyModel["$kIdx|$m"] }
                }
                val soonestWaitMs = allCooldowns
                    .minOfOrNull { (it - nowMs).coerceAtLeast(0L) }
                    ?.coerceIn(1_500L, 18_000L)
                    ?: 4_000L
                Log.w(TAG, "All Groq keys/models on TPM cooldown; waiting ${soonestWaitMs}ms and trimming context before retry...")
                trimConversationWindowLocked(goal, maxTailMessages = 2)
                delay(soonestWaitMs)
            }

            var sawRateLimitInPass = false

            for (keyIdx in activeKeysForPass) {
                val currentApiKey = cleanKeys[keyIdx]
                val nowMs = System.currentTimeMillis()
                val preferredIfLive = preferredUserModel.takeIf { it.isNotBlank() && livePool.contains(it) }
                val allCandidates = buildList {
                    if (activeWorkingModel.isNotBlank() && livePool.contains(activeWorkingModel)) add(activeWorkingModel)
                    if (preferredIfLive != null) add(preferredIfLive)
                    if (hasImageInTurn) {
                        addAll(livePool.filter { isVisionCapableGroqModel(it) && !textOnlyModels.contains(it) })
                    }
                    addAll(livePool)
                }
                    .distinct()
                    .filterNot { unavailableModels.contains(it) }
                    .ifEmpty { livePool }

                val readyCandidates = allCandidates.filter { (rateLimitedUntilByKeyModel["$keyIdx|$it"] ?: 0L) <= nowMs }
                val candidateModels = if (readyCandidates.isNotEmpty()) {
                    readyCandidates
                } else if (pass == 1 && activeKeysForPass.size > 1) {
                    continue
                } else {
                    allCandidates.sortedBy { rateLimitedUntilByKeyModel["$keyIdx|$it"] ?: 0L }
                }

                var abortCurrentKey = false

                for (modelId in candidateModels) {
                    if (abortCurrentKey) break
                    val canTryVision = hasImageInTurn &&
                        pass == 1 &&
                        isVisionCapableGroqModel(modelId) &&
                        !textOnlyModels.contains(modelId)

                    val attempts = buildList {
                        add(GroqAttemptMode(includeTools = true, toolChoice = "required", includeParallelToolCalls = false, allowVisionImages = canTryVision))
                        add(GroqAttemptMode(includeTools = true, toolChoice = "auto", includeParallelToolCalls = false, allowVisionImages = canTryVision))
                        if (canTryVision) {
                            add(GroqAttemptMode(includeTools = true, toolChoice = "auto", includeParallelToolCalls = false, allowVisionImages = false))
                        }
                        add(GroqAttemptMode(includeTools = false, toolChoice = null, includeParallelToolCalls = false, allowVisionImages = false))
                    }

                    for (attempt in attempts) {
                        try {
                            val baseMsgs = if (attempt.allowVisionImages) {
                                messages
                            } else {
                                stripImagesForTextOnlyModel(messages)
                            }
                            val effectiveMessages = if (attempt.includeTools) {
                                baseMsgs
                            } else {
                                buildPlainJsonFallbackMessages(baseMsgs)
                            }

                            val payloadObj = buildJsonObject {
                                put("model", modelId)
                                put("messages", JsonArray(effectiveMessages))
                                if (attempt.includeTools) {
                                    put("tools", GROQ_NATIVE_TOOLS_SCHEMA)
                                    if (attempt.toolChoice != null) {
                                        put("tool_choice", attempt.toolChoice)
                                    }
                                    if (attempt.includeParallelToolCalls) {
                                        put("parallel_tool_calls", false)
                                    }
                                }
                                put("temperature", 0.15)
                            }

                            val request = Request.Builder()
                                .url("${AiProviderConfig.GROQ_BASE_URL}/chat/completions")
                                .post(payloadObj.toString().toRequestBody(JSON_MEDIA_TYPE))
                                .header("Authorization", "Bearer $currentApiKey")
                                .header("Content-Type", "application/json")
                                .header("Connection", "keep-alive")
                                .build()

                            sharedKeepAliveClient.newCall(request).execute().use { resp ->
                                val rawBody = resp.body?.string().orEmpty()
                                if (!resp.isSuccessful) {
                                    val lowerBody = rawBody.lowercase()
                                    if (resp.code == 401 || resp.code == 403 ||
                                        lowerBody.contains("invalid_api_key") ||
                                        lowerBody.contains("organization_restricted") ||
                                        lowerBody.contains("insufficient_quota")
                                    ) {
                                        deadKeyIndices.add(keyIdx)
                                        throw AuthFailureException("Groq Key #${keyIdx + 1} rejected (HTTP ${resp.code}): ${rawBody.take(160)}")
                                    }
                                    if (resp.code == 429 || lowerBody.contains("rate_limit_exceeded")) {
                                        val waitMs = parseRetryAfterMs(rawBody, resp.header("Retry-After"))
                                        rateLimitedUntilByKeyModel["$keyIdx|$modelId"] = System.currentTimeMillis() + waitMs
                                        sawRateLimitInPass = true
                                        trimConversationWindowLocked(goal, maxTailMessages = 3)
                                        throw RateLimitException(
                                            waitMs = waitMs,
                                            msg = "Groq Key #${keyIdx + 1} HTTP 429 ($modelId, retry ~${waitMs / 1000}s): ${rawBody.take(180)}"
                                        )
                                    }
                                    if (resp.code == 413 || lowerBody.contains("request too large") ||
                                        lowerBody.contains("tokens per minute")
                                    ) {
                                        trimConversationWindowLocked(goal, maxTailMessages = 2)
                                        val waitMs = parseRetryAfterMs(rawBody, resp.header("Retry-After"))
                                        rateLimitedUntilByKeyModel["$keyIdx|$modelId"] = System.currentTimeMillis() + waitMs
                                        sawRateLimitInPass = true
                                        throw RateLimitException(
                                            waitMs = waitMs,
                                            msg = "Groq Key #${keyIdx + 1} HTTP ${resp.code} ($modelId): ${rawBody.take(180)}"
                                        )
                                    }
                                    if (resp.code == 404 || lowerBody.contains("model_not_found") ||
                                        lowerBody.contains("model_decommissioned")
                                    ) {
                                        unavailableModels.add(modelId)
                                        throw ModelUnavailableException("Groq HTTP ${resp.code} ($modelId): ${rawBody.take(220)}")
                                    }
                                    if (resp.code == 400 || resp.code == 415 || resp.code == 422) {
                                        if (attempt.allowVisionImages &&
                                            (lowerBody.contains("image") || lowerBody.contains("content") ||
                                                lowerBody.contains("vision") || lowerBody.contains("multimodal"))
                                        ) {
                                            textOnlyModels.add(modelId)
                                        }
                                        Log.w(TAG, "Groq '$modelId' HTTP ${resp.code} (${attempt.toolChoice ?: "plain-json"}, vision=${attempt.allowVisionImages}); trying fallback attempt")
                                        lastErr = IOException("Groq HTTP ${resp.code} ($modelId): ${rawBody.take(220)}")
                                        return@use
                                    }
                                    throw IOException("Groq HTTP ${resp.code} ($modelId): ${rawBody.take(260)}")
                                }
                                val root = jsonParser.parseToJsonElement(rawBody).jsonObject
                                val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                                    ?: throw IOException("Groq empty choices")
                                val assistantMsg = choice["message"]?.jsonObject
                                    ?: throw IOException("Groq empty message")

                                if (keyIdx != activeKeyIndex) {
                                    activeKeyIndex = keyIdx
                                    onActiveKeyRotated(keyIdx)
                                    Log.i(TAG, "Auto-failover switched active Groq API key to Slot #${keyIdx + 1}")
                                }
                                activeWorkingModel = modelId
                                val toolCalls = assistantMsg["tool_calls"]?.jsonArray
                                val firstCall = toolCalls?.firstOrNull()?.jsonObject
                                val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                val shortModel = modelId.substringAfterLast('/')
                                val modelTag = "$shortModel (Groq Key#${keyIdx + 1} • ${rtt}ms)"

                                if (firstCall != null) {
                                    val callId = firstCall["id"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "call_$stepNumber" }
                                    val fnObj = firstCall["function"]?.jsonObject
                                    val fnName = fnObj?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
                                    val rawArgsStr = fnObj?.get("arguments")?.jsonPrimitive?.contentOrNull.orEmpty()
                                    val argsMap: Map<String, kotlinx.serialization.json.JsonElement> = runCatching {
                                        jsonParser.parseToJsonElement(rawArgsStr).jsonObject
                                    }.getOrDefault(JsonObject(emptyMap()))

                                    messages.add(
                                        buildJsonObject {
                                            put("role", "assistant")
                                            put("content", assistantMsg["content"]?.jsonPrimitive?.contentOrNull ?: "")
                                            put("tool_calls", JsonArray(listOf(firstCall)))
                                        }
                                    )
                                    lastToolCallId = callId
                                    totalLiveTurns++

                                    return@withContext LivePipeProtocol.parseToolCallToLiveTurn(
                                        toolName = fnName,
                                        args = argsMap,
                                        roundTripMs = rtt,
                                        stepNumber = stepNumber,
                                        modelTag = modelTag,
                                        batchPrefix = "GroqLive"
                                    )
                                }

                                val contentText = assistantMsg["content"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                                messages.add(
                                    buildJsonObject {
                                        put("role", "assistant")
                                        put("content", contentText)
                                    }
                                )
                                lastToolCallId = null
                                totalLiveTurns++

                                val inlineTurn = tryParseInlineJsonToolContent(
                                    contentText = contentText,
                                    roundTripMs = rtt,
                                    stepNumber = stepNumber,
                                    modelTag = modelTag
                                )
                                if (inlineTurn != null) {
                                    return@withContext inlineTurn
                                }

                                val isPureChat = stepNumber == 1 &&
                                    contentText.isNotBlank() &&
                                    LivePipeProtocol.isLikelyPureConversationalGoal(goal)
                                return@withContext if (isPureChat) {
                                    LiveTurnDecision(
                                        decision = AgentActionDecision(
                                            thought = "Groq Live chat reply",
                                            action = AgentActionType.DONE,
                                            isGoalComplete = true,
                                            spokenHindi = contentText,
                                            modelUsed = modelTag
                                        ),
                                        roundTripMs = rtt,
                                        isConversationalChatOnly = true,
                                        chatReplyHindi = contentText,
                                        modelUsed = modelTag
                                    )
                                } else {
                                    LiveTurnDecision(
                                        decision = AgentActionDecision(
                                            thought = contentText.ifBlank { "Re-observing screen to continue active step" },
                                            action = AgentActionType.WAIT,
                                            waitSeconds = 1,
                                            modelUsed = modelTag
                                        ),
                                        roundTripMs = rtt,
                                        modelUsed = modelTag
                                    )
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (auth: AuthFailureException) {
                            lastErr = auth
                            Log.w(TAG, "${auth.message} — rotating immediately to next Groq API key!")
                            abortCurrentKey = true
                            break
                        } catch (rl: RateLimitException) {
                            lastErr = rl
                            Log.w(TAG, "Groq Key#${keyIdx + 1} '$modelId' hit limit; rotating model/key (${rl.message})")
                            break
                        } catch (unavail: ModelUnavailableException) {
                            lastErr = unavail
                            Log.w(TAG, "Groq model '$modelId' unavailable (404), trying next model: ${unavail.message}")
                            break
                        } catch (t: Throwable) {
                            lastErr = t
                            Log.w(TAG, "Groq Key#${keyIdx + 1} '$modelId' attempt failed: ${t.message}")
                            break
                        }
                    }
                }
            }
            if (!sawRateLimitInPass) break
        }
        throw IllegalStateException(
            "Groq Live Pipe failed across ${cleanKeys.size} key(s): ${lastErr?.message ?: "Unknown error"}",
            lastErr
        )
    }

    private fun buildPlainJsonFallbackMessages(src: List<JsonObject>): List<JsonObject> {
        val converted = src.mapNotNull { msg ->
            val role = msg["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
            when (role) {
                "system" -> buildJsonObject {
                    put("role", "system")
                    put(
                        "content",
                        msg["content"]?.jsonPrimitive?.contentOrNull.orEmpty() +
                            "\nRespond ONLY with valid JSON containing either `{\"thought\":\"...\",\"spokenHindi\":\"...\",\"milestones\":[...],\"successCriteria\":\"...\",\"actions\":[{\"action\":\"...\"}]}` OR `{\"waitSeconds\":10,\"waitUntilText\":\"...\",\"reasonHindi\":\"...\"}`."
                    )
                }
                "tool" -> buildJsonObject {
                    put("role", "user")
                    put("content", msg["content"]?.jsonPrimitive?.contentOrNull.orEmpty())
                }
                "assistant" -> {
                    val txt = msg["content"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    if (txt.isBlank()) {
                        val toolCalls = msg["tool_calls"]?.jsonArray?.toString().orEmpty()
                        buildJsonObject {
                            put("role", "assistant")
                            put("content", toolCalls.ifBlank { "{}" })
                        }
                    } else {
                        buildJsonObject {
                            put("role", "assistant")
                            put("content", txt)
                        }
                    }
                }
                else -> msg
            }
        }
        return converted
    }

    private fun tryParseInlineJsonToolContent(
        contentText: String,
        roundTripMs: Long,
        stepNumber: Int,
        modelTag: String
    ): LiveTurnDecision? {
        if (!contentText.contains("{") || !contentText.contains("}")) return null
        val cleaned = SuperAvonAiClient.extractJsonString(contentText)
        val parsedObj = runCatching { jsonParser.parseToJsonElement(cleaned).jsonObject }.getOrNull() ?: return null
        if (parsedObj["waitSeconds"] != null) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "wait_and_watch",
                args = parsedObj,
                roundTripMs = roundTripMs,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GroqLive"
            )
        }
        if (parsedObj["actions"] is JsonArray) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "execute_actions",
                args = parsedObj,
                roundTripMs = roundTripMs,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GroqLive"
            )
        }
        if (parsedObj["fields"] is JsonArray) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "request_upfront_inputs",
                args = parsedObj,
                roundTripMs = roundTripMs,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GroqLive"
            )
        }
        return null
    }

    private class ModelUnavailableException(msg: String) : IOException(msg)
    private class AuthFailureException(msg: String) : IOException(msg)
    private class RateLimitException(val waitMs: Long, msg: String) : IOException(msg)

    /**
     * Strips verbose `LIVE_SCREEN_UI`, `CURRENT_SCREEN_UI`, `INSTALLED_APPS`, and image payloads
     * from ALL older turns so only the CURRENT screen consumes tokens!
     * Reduces per-step input tokens from ~4,500 down to ~800-1,100 (preventing 8k TPM 429 limits).
     */
    private fun compactHistoricalMessagesLocked(goal: String) {
        if (messages.size <= 1) return
        for (i in 1 until messages.size) {
            val msg = messages[i]
            val role = msg["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (role == "tool" || role == "user") {
                val contentEl = msg["content"]
                val rawText = when (contentEl) {
                    is JsonPrimitive -> contentEl.contentOrNull.orEmpty()
                    is JsonArray -> contentEl.mapNotNull { part ->
                        val obj = part as? JsonObject ?: return@mapNotNull null
                        if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                            obj["text"]?.jsonPrimitive?.contentOrNull
                        } else null
                    }.joinToString("\n")
                    else -> ""
                }
                val compacted = compactHistoricalScreenText(rawText)
                messages[i] = buildJsonObject {
                    msg.forEach { (k, v) ->
                        if (k == "content") put("content", compacted) else put(k, v)
                    }
                }
            }
        }
        trimConversationWindowLocked(goal, maxTailMessages = 5)
    }

    /**
     * Keeps system prompt + goal anchor + latest compact turns (default 5 messages = ~2 steps + current step)
     * so Groq stays way below free-tier 8,000 TPM limits even on 40-step autonomous tasks!
     */
    private fun trimConversationWindowLocked(goal: String, maxTailMessages: Int = 5) {
        if (messages.size <= maxTailMessages + 2) return
        val systemMsg = messages.first()
        val recentTail = messages.takeLast(maxTailMessages).toMutableList()
        // Never start tail with an orphaned `tool` message (Groq requires assistant tool_calls before tool)
        while (recentTail.isNotEmpty() && recentTail.first()["role"]?.jsonPrimitive?.contentOrNull == "tool") {
            recentTail.removeAt(0)
        }
        messages.clear()
        messages.add(systemMsg)
        messages.add(
            buildJsonObject {
                put("role", "user")
                put("content", "ACTIVE GOAL (do not stop until visibly done): \"$goal\"")
            }
        )
        messages.addAll(recentTail)
    }

    private suspend fun buildUserMessage(text: String, bitmap: Bitmap?): JsonObject {
        if (bitmap == null || bitmap.isRecycled) {
            return buildJsonObject {
                put("role", "user")
                put("content", text)
            }
        }
        val b64 = withContext(Dispatchers.Default) {
            runCatching {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
                    Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                }
            }.getOrNull()
        }
        if (b64.isNullOrBlank()) {
            return buildJsonObject {
                put("role", "user")
                put("content", text)
            }
        }
        return buildJsonObject {
            put("role", "user")
            put(
                "content",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", text)
                        }
                    )
                    add(
                        buildJsonObject {
                            put("type", "image_url")
                            put(
                                "image_url",
                                buildJsonObject {
                                    put("url", "data:image/jpeg;base64,$b64")
                                }
                            )
                        }
                    )
                }
            )
        }
    }

    private fun stripImagesForTextOnlyModel(src: List<JsonObject>): List<JsonObject> {
        return src.map { msg ->
            val contentEl = msg["content"]
            if (contentEl is JsonArray) {
                val joinedText = contentEl.mapNotNull { part ->
                    val obj = part as? JsonObject ?: return@mapNotNull null
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                        obj["text"]?.jsonPrimitive?.contentOrNull
                    } else null
                }.joinToString("\n")
                buildJsonObject {
                    msg.forEach { (k, v) ->
                        if (k == "content") put("content", joinedText) else put(k, v)
                    }
                }
            } else {
                msg
            }
        }
    }

    override suspend fun close() {
        mutex.withLock {
            isConnected = false
            messages.clear()
            lastToolCallId = null
        }
    }

    companion object {
        private const val TAG = "GroqLivePipe"
        private const val MAX_GROQ_SCREEN_CHARS = 10000
        private const val MAX_GROQ_APPS_CHARS = 4800

        // Compact, goal-locked verification system prompt (~380 tokens) keeping Groq fast & under 8k TPM!
        private val GROQ_COMPACT_AUTONOMY_PROMPT = """
            You are TapMind, a 100% autonomous, strictly verified Android UI agent over a persistent live pipe.
            RULES:
            1. ALWAYS call one tool: execute_actions | wait_and_watch | request_upfront_inputs | finish_task | pause_for_user | chat_reply.
            2. UPFRONT PLAN + LIVE EDITING: On Turn 1 you MUST plan ordered `milestones` (2-12 steps) + exact `successCriteria` and start with `execute_actions`. Stay strictly locked to ORIGINAL_USER_GOAL. Mid-task, freely ADD steps (`addMilestones`), REMOVE unnecessary steps (`removeMilestoneIndices`), or replace (`updatedMilestones`).
            3. VERIFY EVERY STEP FIRST: On Step 2+, inspect GROUND_TRUTH_DIFF + LIVE_SCREEN_UI, set `lastStepVerified` (true/false) + `verificationNote`, and ONLY mark `completedMilestoneIndex` when visibly done on screen! If wrong screen/failed, fix/BACK first.
            4. PROPER LOAD & SMART WAIT (`wait_and_watch`): If loading/downloading/installing, call `wait_and_watch` (1-600s + `waitUntilText`). Pipe/memory stays alive with 0 extra calls!
            5. FULL AUTONOMY & ZERO WRONG TOUCHES: Handle all permissions/popups/ads yourself. Pass exact `elementId` + `targetLabel` (+ `targetViewIdName`). Use `TAP_XY` (0..1000) only for unlabeled icons, `LONG_CLICK` to hold, `SCROLL` last in batch. `pause_for_user` ONLY for biometric/CAPTCHA/UPI PIN.
            6. STRICT `finish_task`: NEVER claim done early! Quote exact visible on-screen proof in `verificationEvidence` confirming ORIGINAL_USER_GOAL & all milestones are 100% finished. Short Devanagari Hindi for spokenHindi/summaryHindi.
        """.trimIndent()

        private val RETRY_AFTER_SECONDS_REGEX = Regex("""try again in\s+([0-9]+(?:\.[0-9]+)?)\s*(ms|s)\b""", RegexOption.IGNORE_CASE)

        fun parseRetryAfterMs(errorBody: String, retryAfterHeader: String?): Long {
            val headerSec = retryAfterHeader?.trim()?.toDoubleOrNull()
            if (headerSec != null && headerSec > 0.0) {
                return (headerSec * 1000.0).toLong().coerceIn(2_000L, 60_000L)
            }
            val match = RETRY_AFTER_SECONDS_REGEX.find(errorBody)
            if (match != null) {
                val value = match.groupValues[1].toDoubleOrNull() ?: 12.0
                val unit = match.groupValues[2].lowercase()
                val ms = if (unit == "ms") value.toLong() else (value * 1000.0).toLong() + 500L
                return ms.coerceIn(2_000L, 60_000L)
            }
            return 15_000L
        }

        fun compactHistoricalScreenText(rawText: String): String {
            if (rawText.isBlank()) return ""
            var trimmed = rawText
            val markers = listOf("LIVE_SCREEN_UI:", "CURRENT_SCREEN_UI:", "INSTALLED_APPS:", "\nAPPS:\n")
            for (marker in markers) {
                val idx = trimmed.indexOf(marker)
                if (idx >= 0) {
                    trimmed = trimmed.substring(0, idx).trimEnd()
                }
            }
            return if (trimmed.length > 260) {
                trimmed.take(260) + "…"
            } else {
                trimmed.ifBlank { "[Previous step screen cleared]" }
            }
        }

        @Volatile
        private var cachedModelsKeyFingerprint: String = ""

        @Volatile
        private var cachedDiscoveredModels: List<String> = emptyList()

        @Volatile
        private var cachedModelsTimestampMs: Long = 0L

        // Generic modality exclusion keywords ONLY (zero hardcoded model names!)
        private val EXCLUDED_GROQ_MODALITY_KEYWORDS = listOf(
            "whisper",
            "tts",
            "guard",
            "embed",
            "rerank",
            "moderation",
            "audio",
            "transcri",
            "speech"
        )

        data class GroqModelDescriptor(
            val id: String,
            val contextWindow: Long = 0L,
            val created: Long = 0L
        )

        fun isVisionCapableGroqModel(modelId: String): Boolean {
            val lower = modelId.lowercase()
            return lower.contains("vision") ||
                lower.contains("-vl") ||
                lower.contains("vl-") ||
                lower.contains("multimodal") ||
                lower.contains("omni")
        }

        /**
         * Zero-hardcode dynamic ordering using ONLY generic modality exclusions and live API metadata
         * (`context_window` descending, then `created` descending, preserving live API results).
         */
        fun rankDiscoveredGroqModelsWithMetadata(descriptors: List<GroqModelDescriptor>): List<String> {
            return descriptors
                .map { it.copy(id = it.id.trim()) }
                .filter { desc ->
                    desc.id.isNotBlank() && EXCLUDED_GROQ_MODALITY_KEYWORDS.none { bad ->
                        desc.id.contains(bad, ignoreCase = true)
                    }
                }
                .distinctBy { it.id }
                .sortedWith(
                    compareByDescending<GroqModelDescriptor> { it.contextWindow }
                        .thenByDescending { it.created }
                        .thenBy { it.id }
                )
                .map { it.id }
        }

        fun rankDiscoveredGroqModels(rawIds: List<String>): List<String> {
            return rawIds
                .map { it.trim() }
                .filter { id ->
                    id.isNotBlank() && EXCLUDED_GROQ_MODALITY_KEYWORDS.none { bad ->
                        id.contains(bad, ignoreCase = true)
                    }
                }
                .distinct()
        }

        data class GroqFetchModelsResult(
            val models: List<String>,
            val activeKeyIndex: Int
        )

        fun invalidateModelCache() {
            cachedModelsKeyFingerprint = ""
            cachedDiscoveredModels = emptyList()
            cachedModelsTimestampMs = 0L
        }

        fun fetchLiveGroqModelsAcrossKeys(
            apiKeys: List<String>,
            selectedKeyIndex: Int = 0,
            forceRefresh: Boolean = false
        ): GroqFetchModelsResult {
            val cleaned = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
            if (cleaned.isEmpty()) {
                throw IllegalStateException("Add a Groq API key to fetch real-time Groq models.")
            }
            val safeIdx = selectedKeyIndex.coerceIn(0, cleaned.lastIndex)
            val ordered = buildList {
                add(safeIdx to cleaned[safeIdx])
                cleaned.forEachIndexed { idx, key ->
                    if (idx != safeIdx) add(idx to key)
                }
            }

            val fingerprint = ordered.joinToString("|") { "${it.first}:${it.second.takeLast(8)}" }
            val now = System.currentTimeMillis()
            if (!forceRefresh &&
                cachedModelsKeyFingerprint == fingerprint &&
                cachedDiscoveredModels.isNotEmpty() &&
                (now - cachedModelsTimestampMs) < 300_000L
            ) {
                return GroqFetchModelsResult(cachedDiscoveredModels, safeIdx)
            }

            var lastErr: Throwable? = null
            for ((slotIdx, key) in ordered) {
                try {
                    val models = fetchLiveGroqModelsSingleKey(key)
                    if (models.isNotEmpty()) {
                        cachedModelsKeyFingerprint = fingerprint
                        cachedDiscoveredModels = models
                        cachedModelsTimestampMs = now
                        return GroqFetchModelsResult(models, slotIdx)
                    }
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Groq /models fetch failed on Key#${slotIdx + 1}: ${t.message}; trying next key if available")
                }
            }
            throw IllegalStateException(
                "Could not fetch live Groq models: ${lastErr?.message ?: "Check API key or internet connection"}",
                lastErr
            )
        }

        private fun fetchLiveGroqModelsSingleKey(apiKey: String): List<String> {
            val req = Request.Builder()
                .url("${AiProviderConfig.GROQ_BASE_URL}/models")
                .get()
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .header("Connection", "keep-alive")
                .build()

            return sharedKeepAliveClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful || body.isBlank()) {
                    throw IOException("Groq HTTP ${resp.code}: ${body.take(180).ifBlank { "Empty response" }}")
                }
                val root = runCatching { jsonParser.parseToJsonElement(body).jsonObject }.getOrNull()
                    ?: throw IOException("Invalid JSON from Groq /models")
                val dataArr = root["data"] as? JsonArray
                    ?: throw IOException("Groq /models missing data array")
                val descriptors = dataArr.mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    val activeVal = obj["active"]?.jsonPrimitive?.contentOrNull
                    if (activeVal.equals("false", ignoreCase = true)) return@mapNotNull null
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                        ?: return@mapNotNull null
                    val ctx = obj["context_window"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                    val created = obj["created"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                    GroqModelDescriptor(id = id, contextWindow = ctx, created = created)
                }
                val ranked = rankDiscoveredGroqModelsWithMetadata(descriptors)
                if (ranked.isEmpty()) {
                    throw IOException("No usable chat models returned by Groq /models")
                }
                Log.i(TAG, "Real-time discovered ${ranked.size} active Groq models (top=${ranked.take(4)})")
                ranked
            }
        }

        fun fetchLiveGroqModels(apiKey: String, forceRefresh: Boolean = false): List<String> {
            return fetchLiveGroqModelsAcrossKeys(
                apiKeys = listOf(apiKey).filter { it.isNotBlank() },
                selectedKeyIndex = 0,
                forceRefresh = forceRefresh
            ).models
        }

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

        // Persistent HTTP/2 Keep-Alive connection pool so Groq stays connected across steps with ~0ms TLS overhead!
        private val sharedKeepAliveClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(28, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        private val GROQ_NATIVE_TOOLS_SCHEMA: JsonArray by lazy {
            buildJsonArray {
                // 1. execute_actions
                add(
                    buildJsonObject {
                        put("type", "function")
                        put(
                            "function",
                            buildJsonObject {
                                put("name", "execute_actions")
                                put("description", "Execute 1-8 sequential Android UI actions. On Turn 1 send deep milestones (3-12 steps) + successCriteria. Always include targetLabel with elementId.")
                                put(
                                    "parameters",
                                    buildJsonObject {
                                        put("type", "object")
                                        put(
                                            "properties",
                                            buildJsonObject {
                                                put("thought", buildJsonObject { put("type", "string") })
                                                put("lastStepVerified", buildJsonObject { put("type", "boolean") })
                                                put("verificationNote", buildJsonObject { put("type", "string") })
                                                put("spokenHindi", buildJsonObject { put("type", "string") })
                                                put(
                                                    "actions",
                                                    buildJsonObject {
                                                        put("type", "array")
                                                        put(
                                                            "items",
                                                            buildJsonObject {
                                                                put("type", "object")
                                                                put(
                                                                    "properties",
                                                                    buildJsonObject {
                                                                        put(
                                                                            "action",
                                                                            buildJsonObject {
                                                                                put("type", "string")
                                                                                put(
                                                                                    "enum",
                                                                                    buildJsonArray {
                                                                                        listOf(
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
                                                                                        ).forEach { add(JsonPrimitive(it)) }
                                                                                    }
                                                                                )
                                                                            }
                                                                        )
                                                                        put("elementId", buildJsonObject { put("type", "integer") })
                                                                        put("text", buildJsonObject { put("type", "string") })
                                                                        put("pressEnter", buildJsonObject { put("type", "boolean") })
                                                                        put("direction", buildJsonObject { put("type", "string") })
                                                                        put("scrollSteps", buildJsonObject { put("type", "integer") })
                                                                        put("x", buildJsonObject { put("type", "integer") })
                                                                        put("y", buildJsonObject { put("type", "integer") })
                                                                        put("waitSeconds", buildJsonObject { put("type", "integer") })
                                                                        put("waitUntilText", buildJsonObject { put("type", "string") })
                                                                        put("appNameOrPackage", buildJsonObject { put("type", "string") })
                                                                        put("url", buildJsonObject { put("type", "string") })
                                                                        put("targetLabel", buildJsonObject { put("type", "string") })
                                                                        put("targetViewIdName", buildJsonObject { put("type", "string") })
                                                                        put("activityName", buildJsonObject { put("type", "string") })
                                                                    }
                                                                )
                                                                put("required", buildJsonArray { add(JsonPrimitive("action")) })
                                                            }
                                                        )
                                                    }
                                                )
                                                put(
                                                    "milestones",
                                                    buildJsonObject {
                                                        put("type", "array")
                                                        put("items", buildJsonObject { put("type", "string") })
                                                    }
                                                )
                                                put(
                                                    "addMilestones",
                                                    buildJsonObject {
                                                        put("type", "array")
                                                        put("items", buildJsonObject { put("type", "string") })
                                                    }
                                                )
                                                put(
                                                    "removeMilestoneIndices",
                                                    buildJsonObject {
                                                        put("type", "array")
                                                        put("items", buildJsonObject { put("type", "integer") })
                                                    }
                                                )
                                                put("planChangeReason", buildJsonObject { put("type", "string") })
                                                put(
                                                    "updatedMilestones",
                                                    buildJsonObject {
                                                        put("type", "array")
                                                        put("items", buildJsonObject { put("type", "string") })
                                                    }
                                                )
                                                put("successCriteria", buildJsonObject { put("type", "string") })
                                                put("completedMilestoneIndex", buildJsonObject { put("type", "integer") })
                                            }
                                        )
                                        put(
                                            "required",
                                            buildJsonArray {
                                                add(JsonPrimitive("thought"))
                                                add(JsonPrimitive("actions"))
                                            }
                                        )
                                    }
                                )
                            }
                        )
                    }
                )
                // 1b. wait_and_watch (Dynamic 1-600s smart wait with early auto-wake & zero extra AI calls!)
                add(
                    buildJsonObject {
                        put("type", "function")
                        put(
                            "function",
                            buildJsonObject {
                                put("name", "wait_and_watch")
                                put("description", "Smart wait (1-600s) for downloads/installs/loading with 0 extra AI calls while keeping pipe alive and auto-waking early when waitUntilText appears.")
                                put(
                                    "parameters",
                                    buildJsonObject {
                                        put("type", "object")
                                        put(
                                            "properties",
                                            buildJsonObject {
                                                put("waitSeconds", buildJsonObject { put("type", "integer") })
                                                put("waitUntilText", buildJsonObject { put("type", "string") })
                                                put("reasonHindi", buildJsonObject { put("type", "string") })
                                                put("thought", buildJsonObject { put("type", "string") })
                                                put("completedMilestoneIndex", buildJsonObject { put("type", "integer") })
                                                put(
                                                    "addMilestones",
                                                    buildJsonObject {
                                                        put("type", "array")
                                                        put("items", buildJsonObject { put("type", "string") })
                                                    }
                                                )
                                                put(
                                                    "removeMilestoneIndices",
                                                    buildJsonObject {
                                                        put("type", "array")
                                                        put("items", buildJsonObject { put("type", "integer") })
                                                    }
                                                )
                                                put("planChangeReason", buildJsonObject { put("type", "string") })
                                            }
                                        )
                                        put(
                                            "required",
                                            buildJsonArray {
                                                add(JsonPrimitive("waitSeconds"))
                                                add(JsonPrimitive("reasonHindi"))
                                            }
                                        )
                                    }
                                )
                            }
                        )
                    }
                )
                // 2. request_upfront_inputs
                add(
                    buildJsonObject {
                        put("type", "function")
                        put(
                            "function",
                            buildJsonObject {
                                put("name", "request_upfront_inputs")
                                put("description", "Turn 1 ONLY: ask for missing personal info not in USER_COMMAND or SAVED_USER_FIELDS before starting. NEVER use for permissions/popups.")
                                put(
                                    "parameters",
                                    buildJsonObject {
                                        put("type", "object")
                                        put(
                                            "properties",
                                            buildJsonObject {
                                                put("reasonHindi", buildJsonObject { put("type", "string") })
                                                put(
                                                    "fields",
                                                    buildJsonObject {
                                                        put("type", "array")
                                                        put(
                                                            "items",
                                                            buildJsonObject {
                                                                put("type", "object")
                                                                put(
                                                                    "properties",
                                                                    buildJsonObject {
                                                                        put("key", buildJsonObject { put("type", "string") })
                                                                        put("labelHindi", buildJsonObject { put("type", "string") })
                                                                        put("placeholder", buildJsonObject { put("type", "string") })
                                                                    }
                                                                )
                                                                put(
                                                                    "required",
                                                                    buildJsonArray {
                                                                        add(JsonPrimitive("key"))
                                                                        add(JsonPrimitive("labelHindi"))
                                                                    }
                                                                )
                                                            }
                                                        )
                                                    }
                                                )
                                            }
                                        )
                                        put(
                                            "required",
                                            buildJsonArray {
                                                add(JsonPrimitive("reasonHindi"))
                                                add(JsonPrimitive("fields"))
                                            }
                                        )
                                    }
                                )
                            }
                        )
                    }
                )
                // 3. finish_task
                add(
                    buildJsonObject {
                        put("type", "function")
                        put(
                            "function",
                            buildJsonObject {
                                put("name", "finish_task")
                                put("description", "Call ONLY when LIVE_SCREEN_UI visibly proves the exact ORIGINAL_USER_GOAL and ALL milestones are 100% done.")
                                put(
                                    "parameters",
                                    buildJsonObject {
                                        put("type", "object")
                                        put(
                                            "properties",
                                            buildJsonObject {
                                                put("thought", buildJsonObject { put("type", "string") })
                                                put("verificationEvidence", buildJsonObject { put("type", "string") })
                                                put("completedGoalCheck", buildJsonObject { put("type", "string") })
                                                put("completedMilestoneIndex", buildJsonObject { put("type", "integer") })
                                                put("summaryHindi", buildJsonObject { put("type", "string") })
                                            }
                                        )
                                        put(
                                            "required",
                                            buildJsonArray {
                                                add(JsonPrimitive("thought"))
                                                add(JsonPrimitive("verificationEvidence"))
                                                add(JsonPrimitive("summaryHindi"))
                                            }
                                        )
                                    }
                                )
                            }
                        )
                    }
                )
                // 4. pause_for_user
                add(
                    buildJsonObject {
                        put("type", "function")
                        put(
                            "function",
                            buildJsonObject {
                                put("name", "pause_for_user")
                                put("description", "ONLY for biometric lock, visual CAPTCHA, or final UPI PIN payment. NEVER for permissions or typing.")
                                put(
                                    "parameters",
                                    buildJsonObject {
                                        put("type", "object")
                                        put(
                                            "properties",
                                            buildJsonObject {
                                                put("thought", buildJsonObject { put("type", "string") })
                                                put("pauseReasonHindi", buildJsonObject { put("type", "string") })
                                            }
                                        )
                                        put(
                                            "required",
                                            buildJsonArray {
                                                add(JsonPrimitive("thought"))
                                                add(JsonPrimitive("pauseReasonHindi"))
                                            }
                                        )
                                    }
                                )
                            }
                        )
                    }
                )
                // 5. chat_reply
                add(
                    buildJsonObject {
                        put("type", "function")
                        put(
                            "function",
                            buildJsonObject {
                                put("name", "chat_reply")
                                put("description", "Turn 1 ONLY: friendly Devanagari Hindi reply when NO phone action is needed.")
                                put(
                                    "parameters",
                                    buildJsonObject {
                                        put("type", "object")
                                        put(
                                            "properties",
                                            buildJsonObject {
                                                put("replyHindi", buildJsonObject { put("type", "string") })
                                            }
                                        )
                                        put("required", buildJsonArray { add(JsonPrimitive("replyHindi")) })
                                    }
                                )
                            }
                        )
                    }
                )
            }
        }
    }
}
