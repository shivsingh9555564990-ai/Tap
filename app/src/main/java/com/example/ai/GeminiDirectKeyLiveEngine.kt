package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class GeminiFetchModelsResult(
    val models: List<String>,
    val activeKeyIndex: Int,
    val sourceLabel: String
)

/**
 * Persistent Live Gemini API-Key Engine supporting BOTH:
 * 1. Google AI Studio API keys (`AIza...`):
 *    - Live Free-Tier model discovery (`generativelanguage.googleapis.com/v1beta/models`)
 *    - Native Bidirectional WebSocket (`BidiGenerateContent`) for `bidiGenerateContent` Live models
 *    - Ultra-fast HTTP/2 Keep-Alive `:generateContent` for Flash / Flash-Lite Free-Tier models
 * 2. Vertex AI Express Mode API keys (`AQ....`):
 *    - Strictly Free-Tier Express Flash probing via live `:generateContent` on `aiplatform.googleapis.com`
 *    - HTTP/2 Keep-Alive `:generateContent` across `v1` & `v1beta1` Express endpoints
 *
 * Strictly restricts all discovered, probed, and connected models to **Free-Tier Gemini models ONLY**
 * (no Pro/Ultra/Argon/Deep-Research/Computer-Use/Image-Gen/TTS paid models) and auto-rotates
 * backup API keys + fallback models seamlessly on quota/rate limits or transient failures!
 */
class GeminiDirectKeyLiveEngine(
    apiKeys: List<String>,
    selectedKeyIndex: Int = 0,
    preferredModel: String = "",
    private val preferLiveWebSocket: Boolean = false,
    private val onActiveKeyRotated: (Int) -> Unit = {}
) : LiveAgentPipe {

    private val cleanKeys: List<String> = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
    private val preferredUserModel: String = preferredModel.trim().takeIf {
        it.isNotBlank() && isUsableDirectKeyGeminiModel(it)
    }.orEmpty()
    private val mutex = Mutex()
    private val contentsHistory = mutableListOf<JsonObject>()
    private val deadKeyIndices = mutableSetOf<Int>()
    private val rateLimitedUntilByKeyModel = mutableMapOf<String, Long>()
    private val unavailableModels = mutableSetOf<String>()
    private val textOnlyModels = mutableSetOf<String>()

    @Volatile
    private var activeKeyIndex: Int = if (cleanKeys.isEmpty()) 0 else selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)

    @Volatile
    private var discoveredModels: List<String> = emptyList()

    @Volatile
    private var activeWorkingModel: String = preferredUserModel

    val connectedModel: String
        get() = bidiConnectedModel.ifBlank { activeWorkingModel }

    @Volatile
    private var lastToolCallName: String? = null

    @Volatile
    private var lastUserPromptText: String = ""

    @Volatile
    private var lastTurnObservationText: String = ""

    @Volatile
    private var lastTurnBitmap: Bitmap? = null

    // Persistent OkHttp BidiGenerateContent WebSocket state (used for AIza keys + bidiGenerateContent models)
    @Volatile
    private var bidiWebSocket: WebSocket? = null

    @Volatile
    private var bidiIncoming: Channel<String>? = null

    @Volatile
    private var bidiCloseError: Throwable? = null

    @Volatile
    private var bidiConnectedModel: String = ""

    @Volatile
    private var bidiConnectedKey: String = ""

    @Volatile
    private var bidiPendingCallId: String? = null

    @Volatile
    private var bidiPendingCallName: String? = null

    @Volatile
    private var bidiNeedsReconnect: Boolean = false

    override val pipeLabel: String = "Gemini Live API ⚡"

    @Volatile
    override var connectLatencyMs: Long = 0L
        private set

    @Volatile
    override var totalLiveTurns: Int = 0
        private set

    @Volatile
    override var isConnected: Boolean = false
        private set

    override val supportsLiveVideoStream: Boolean
        get() = isConnected &&
            bidiWebSocket != null &&
            bidiCloseError == null &&
            isBidiOnlyModel(activeWorkingModel)

    override suspend fun pushLiveVideoFrame(jpegBytes: ByteArray) {
        if (jpegBytes.isEmpty()) return
        val ws = bidiWebSocket ?: return
        if (!isConnected || bidiCloseError != null || bidiNeedsReconnect) return
        val b64 = withContext(Dispatchers.Default) {
            runCatching { Base64.encodeToString(jpegBytes, Base64.NO_WRAP) }.getOrNull()
        } ?: return
        val videoFrame = buildJsonObject {
            put(
                "realtimeInput",
                buildJsonObject {
                    put(
                        "video",
                        buildJsonObject {
                            put("mimeType", "image/jpeg")
                            put("data", b64)
                        }
                    )
                }
            )
        }
        runCatching { ws.send(videoFrame.toString()) }
    }

    override suspend fun connect(): Long = mutex.withLock {
        if (cleanKeys.isEmpty()) {
            throw IllegalStateException("Gemini API Key missing. Please add at least one Gemini API key in Settings.")
        }
        val t0 = System.currentTimeMillis()
        contentsHistory.clear()
        lastToolCallName = null
        lastUserPromptText = ""
        lastTurnObservationText = ""
        lastTurnBitmap = null
        closeBidiWebSocketLocked()
        deadKeyIndices.clear()
        rateLimitedUntilByKeyModel.clear()
        unavailableModels.clear()
        textOnlyModels.clear()

        val fetchRes = withContext(Dispatchers.IO) {
            fetchLiveGeminiModels(
                apiKeys = cleanKeys,
                selectedKeyIndex = activeKeyIndex,
                forceRefresh = false
            )
        }
        discoveredModels = fetchRes.models.filter { isUsableDirectKeyGeminiModel(it) }
        if (fetchRes.activeKeyIndex != activeKeyIndex && fetchRes.activeKeyIndex in cleanKeys.indices) {
            activeKeyIndex = fetchRes.activeKeyIndex
            onActiveKeyRotated(activeKeyIndex)
        }

        val currentKey = cleanKeys[activeKeyIndex]
        val isBidiCapableKey = supportsGenerativeLanguageBidi(currentKey)
        val userChosen = preferredUserModel.takeIf { model ->
            model.isNotBlank() &&
                isUsableDirectKeyGeminiModel(model) &&
                (isBidiCapableKey || !isBidiOnlyModel(model))
        }.orEmpty()

        activeWorkingModel = when {
            preferLiveWebSocket && isBidiCapableKey -> {
                if (userChosen.isNotBlank() && isBidiOnlyModel(userChosen)) {
                    userChosen
                } else {
                    findHighestLiveModel(discoveredModels)
                        ?: userChosen.takeIf { it.isNotBlank() }
                        ?: discoveredModels.firstOrNull()
                        ?: throw IllegalStateException("No Gemini models reachable for your API key(s).")
                }
            }
            userChosen.isNotBlank() -> userChosen
            discoveredModels.isNotEmpty() -> {
                // When user did NOT explicitly pick a live model or tap Live WS button, pick highest fast standard model first
                discoveredModels.firstOrNull { !isBidiOnlyModel(it) } ?: discoveredModels.first()
            }
            else -> throw IllegalStateException("No Gemini models reachable for your API key(s).")
        }

        // If the chosen activeWorkingModel IS a Live/Bidi model, open the real Bidi WebSocket tunnel immediately!
        if (isBidiCapableKey && isBidiOnlyModel(activeWorkingModel)) {
            try {
                ensureBidiWebSocketConnectedLocked(currentKey, activeWorkingModel)
            } catch (ce: CancellationException) {
                throw ce
            } catch (wsErr: Throwable) {
                Log.w(TAG, "Direct Bidi WS handshake for '$activeWorkingModel' deferred/fallback: ${wsErr.message}")
            }
        }

        isConnected = true
        connectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        Log.i(
            TAG,
            "Gemini Direct Key Pipe READY (keySlot=#${activeKeyIndex + 1}/${cleanKeys.size}, active=$activeWorkingModel, liveWs=${bidiWebSocket != null}, models=${discoveredModels.size}) in ${connectLatencyMs}ms"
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
        val compactApps = installedAppsSummary.take(MAX_GEMINI_APPS_CHARS)
        val compactUi = screenUiCompact.take(MAX_GEMINI_SCREEN_CHARS)
        val initialText = buildString {
            append("USER_COMMAND: \"$goal\"\n")
            append("CURRENT_APP: $currentPackage | PLAY_STORE: $isPlayStoreInstalled\n")
            if (recentChatContext.isNotBlank()) append("RECENT_CHAT:\n${recentChatContext.take(1000)}\n")
            if (savedFieldsSummary.isNotBlank()) append("SAVED_USER_FIELDS:\n${savedFieldsSummary.take(1000)}\n")
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP:\n${liveOtpsAndNotifs.take(800)}\n")
            if (compactApps.isNotBlank()) append("INSTALLED_APPS:\n$compactApps\n")
            append("CURRENT_SCREEN_UI:\n$compactUi\n")
            append("INSTRUCTION: Call ONE tool right now: chat_reply | request_upfront_inputs | execute_actions (on Turn 1 MUST include complete ordered `milestones` 2-12 steps + exact `successCriteria`!) | wait_and_watch.")
        }
        lastUserPromptText = initialText
        lastTurnObservationText = initialText
        lastTurnBitmap = screenshotBitmap
        contentsHistory.add(buildUserContent(initialText, screenshotBitmap))
        return@withLock executeGeminiToolTurnLocked(
            goal = goal,
            stepNumber = 1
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
        compactHistoricalContentsLocked(goal)

        val updateText = buildString {
            append("ORIGINAL_USER_GOAL: \"$goal\"\n")
            append("STEP #$stepNumber | APP: $currentPackage | MECH_OK: $lastStepSucceeded\n")
            append("GROUND_TRUTH_DIFF: ${lastActionOutcome.take(1000)}\n")
            if (checklistProgress.isNotBlank()) append("LIVE_PLAN_CHECKLIST:\n${checklistProgress.take(1400)}\n")
            if (loopWarning.isNotBlank()) append("STUCK_ALERT: ${loopWarning.take(500)}\n")
            if (failedElementsBlacklist.isNotEmpty()) {
                append("AVOID_FAILED: ${failedElementsBlacklist.toList().takeLast(6).joinToString(", ")}\n")
            }
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP: ${liveOtpsAndNotifs.take(700)}\n")
            if (installedAppsSummaryIfNeeded.isNotBlank()) {
                append("INSTALLED_APPS:\n${installedAppsSummaryIfNeeded.take(MAX_GEMINI_APPS_CHARS)}\n")
            }
            append("LIVE_SCREEN_UI:\n${screenUiCompact.take(MAX_GEMINI_SCREEN_CHARS)}\n")
            append("VERIFY FIRST: Check GROUND_TRUTH_DIFF + LIVE_SCREEN_UI, set lastStepVerified + verificationNote, mark completedMilestoneIndex only if visibly done, freely addMilestones/removeMilestoneIndices, or finish_task only with visible verificationEvidence.")
        }

        lastUserPromptText = updateText
        lastTurnObservationText = updateText
        lastTurnBitmap = screenshotBitmap

        val pendingFn = lastToolCallName
        if (!pendingFn.isNullOrBlank()) {
            val parts = buildJsonArray {
                add(
                    buildJsonObject {
                        put(
                            "functionResponse",
                            buildJsonObject {
                                put("name", pendingFn)
                                put(
                                    "response",
                                    buildJsonObject {
                                        put("status", if (lastStepSucceeded) "ok" else "failed")
                                        put("step", stepNumber)
                                        put("currentPackage", currentPackage)
                                        put("observation", updateText)
                                    }
                                )
                            }
                        )
                    }
                )
                val b64 = encodeBitmapJpeg(screenshotBitmap)
                if (!b64.isNullOrBlank()) {
                    add(
                        buildJsonObject {
                            put(
                                "inlineData",
                                buildJsonObject {
                                    put("mimeType", "image/jpeg")
                                    put("data", b64)
                                }
                            )
                        }
                    )
                }
            }
            contentsHistory.add(
                buildJsonObject {
                    put("role", "user")
                    put("parts", parts)
                }
            )
            lastToolCallName = null
        } else {
            contentsHistory.add(buildUserContent(updateText, screenshotBitmap))
        }

        trimContentsWindowLocked(goal)
        return@withLock executeGeminiToolTurnLocked(
            goal = goal,
            stepNumber = stepNumber
        )
    }

    private data class GeminiAttemptSpec(
        val toolMode: String?,
        val includeTools: Boolean,
        val includeImages: Boolean,
        val highReasoningAndHdVision: Boolean = true
    )

    private data class BidiSetupTier(
        val mediaResolution: String?,
        val thinkingLevel: String?,
        val enableCompression: Boolean
    )

    private suspend fun executeGeminiToolTurnLocked(
        goal: String,
        stepNumber: Int
    ): LiveTurnDecision = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        var lastErr: Throwable? = null

        val orderedKeyIndices = buildOrderedKeyIndices()
        if (orderedKeyIndices.isEmpty()) {
            throw IllegalStateException("No Gemini API keys available.")
        }

        for (pass in 1..2) {
            val now = System.currentTimeMillis()
            val candidateKeys = orderedKeyIndices
                .filterNot { deadKeyIndices.contains(it) }
                .ifEmpty { orderedKeyIndices }

            if (pass == 2) {
                val allCooldowns = candidateKeys.flatMap { kIdx ->
                    discoveredModels.mapNotNull { m -> rateLimitedUntilByKeyModel["$kIdx|$m"] }
                }
                val soonestWaitMs = allCooldowns
                    .minOfOrNull { (it - now).coerceAtLeast(0L) }
                    ?.coerceIn(1_500L, 16_000L)
                    ?: 3_500L
                Log.w(TAG, "All Gemini free-tier models temporarily rate-limited; waiting ${soonestWaitMs}ms before retry...")
                delay(soonestWaitMs)
            }

            var sawRateLimit = false

            for (keyIdx in candidateKeys) {
                val currentKey = cleanKeys[keyIdx]
                val isBidiCapableKey = supportsGenerativeLanguageBidi(currentKey)
                val rawPool = buildList {
                    if (activeWorkingModel.isNotBlank() && isUsableDirectKeyGeminiModel(activeWorkingModel)) {
                        add(activeWorkingModel)
                    }
                    if (preferredUserModel.isNotBlank() && isUsableDirectKeyGeminiModel(preferredUserModel)) {
                        add(preferredUserModel)
                    }
                    addAll(discoveredModels.filter { isUsableDirectKeyGeminiModel(it) })
                    if (!isBidiCapableKey && discoveredModels.isEmpty()) {
                        addAll(VERTEX_EXPRESS_LIVE_PROBE_IDS)
                    }
                }.distinct()
                    .filter { model ->
                        !unavailableModels.contains(model) &&
                            (isBidiCapableKey || !isBidiOnlyModel(model))
                    }
                    .ifEmpty {
                        discoveredModels.filter { isUsableDirectKeyGeminiModel(it) && (isBidiCapableKey || !isBidiOnlyModel(it)) }
                    }

                val nowKeyMs = System.currentTimeMillis()
                val readyModels = rawPool.filter { (rateLimitedUntilByKeyModel["$keyIdx|$it"] ?: 0L) <= nowKeyMs }
                val candidateModels = if (readyModels.isNotEmpty()) {
                    readyModels
                } else if (pass == 1 && candidateKeys.size > 1) {
                    continue
                } else {
                    rawPool.sortedBy { rateLimitedUntilByKeyModel["$keyIdx|$it"] ?: 0L }
                }

                var moveToNextKey = false

                for (modelId in candidateModels) {
                    if (moveToNextKey) break

                    // Execute Live WebSocket (`bidiGenerateContent`) models (e.g. gemini-4-live, gemini-3.8-live,
                    // gemini-3.1-flash-live-preview) over persistent OkHttp BidiGenerateContent WebSocket for both AIza & AQ. AI Studio keys!
                    if (isBidiCapableKey && isBidiOnlyModel(modelId)) {
                        try {
                            val bidiDecision = executeViaBidiWebSocket(
                                apiKey = currentKey,
                                modelId = modelId,
                                keyIdx = keyIdx,
                                goal = goal,
                                stepNumber = stepNumber,
                                t0 = t0
                            )
                            if (keyIdx != activeKeyIndex) {
                                activeKeyIndex = keyIdx
                                onActiveKeyRotated(keyIdx)
                            }
                            activeWorkingModel = modelId
                            return@withContext bidiDecision
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (auth: AuthFailException) {
                            deadKeyIndices.add(keyIdx)
                            lastErr = auth
                            moveToNextKey = true
                            closeBidiWebSocketLocked()
                            break
                        } catch (t: Throwable) {
                            lastErr = t
                            closeBidiWebSocketLocked()
                            val msgLower = t.message.orEmpty().lowercase()
                            val isPermanentUnsupported = msgLower.contains("404") ||
                                msgLower.contains("not found") ||
                                msgLower.contains("not supported") ||
                                msgLower.contains("unsupported")
                            if (isPermanentUnsupported) {
                                unavailableModels.add(modelId)
                            }
                            Log.w(TAG, "Gemini Live WS '$modelId' failed (permanent=$isPermanentUnsupported: ${t.message}); trying next option")
                            continue
                        }
                    }

                    val endpoints = buildGenerateEndpoints(currentKey, modelId)
                    var model404Count = 0
                    var model403Count = 0
                    var skipRestOfModel = false

                    for (url in endpoints) {
                        if (moveToNextKey || skipRestOfModel) break
                        val allowImages = !textOnlyModels.contains(modelId)
                        val attempts = buildList {
                            add(GeminiAttemptSpec(toolMode = "ANY", includeTools = true, includeImages = allowImages, highReasoningAndHdVision = true))
                            add(GeminiAttemptSpec(toolMode = "ANY", includeTools = true, includeImages = allowImages, highReasoningAndHdVision = false))
                            add(GeminiAttemptSpec(toolMode = "AUTO", includeTools = true, includeImages = allowImages, highReasoningAndHdVision = false))
                            add(GeminiAttemptSpec(toolMode = null, includeTools = true, includeImages = allowImages, highReasoningAndHdVision = false))
                            add(GeminiAttemptSpec(toolMode = null, includeTools = false, includeImages = allowImages, highReasoningAndHdVision = false))
                            if (allowImages) {
                                add(GeminiAttemptSpec(toolMode = null, includeTools = false, includeImages = false, highReasoningAndHdVision = false))
                            }
                        }

                        for (attempt in attempts) {
                            try {
                                val contentsToSend = prepareContentsForAttempt(
                                    includeTools = attempt.includeTools,
                                    includeImages = attempt.includeImages
                                )
                                val supportsHighThinkingLevel = attempt.highReasoningAndHdVision &&
                                    (modelId.contains("gemini-4", ignoreCase = true) ||
                                        modelId.contains("gemini-3", ignoreCase = true))
                                val payloadObj = buildJsonObject {
                                    put(
                                        "systemInstruction",
                                        buildJsonObject {
                                            put(
                                                "parts",
                                                buildJsonArray {
                                                    add(buildJsonObject { put("text", LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT) })
                                                }
                                            )
                                        }
                                    )
                                    put("contents", JsonArray(contentsToSend))
                                    if (attempt.includeTools) {
                                        put("tools", GEMINI_REST_TOOLS_SCHEMA)
                                        if (attempt.toolMode != null) {
                                            put(
                                                "toolConfig",
                                                buildJsonObject {
                                                    put(
                                                        "functionCallingConfig",
                                                        buildJsonObject { put("mode", attempt.toolMode) }
                                                    )
                                                }
                                            )
                                        }
                                    }
                                    put(
                                        "generationConfig",
                                        buildJsonObject {
                                            put("temperature", 0.1)
                                            if (attempt.highReasoningAndHdVision && attempt.includeImages) {
                                                put("mediaResolution", "MEDIA_RESOLUTION_HIGH")
                                            }
                                            if (supportsHighThinkingLevel) {
                                                put(
                                                    "thinkingConfig",
                                                    buildJsonObject {
                                                        put("thinkingLevel", "HIGH")
                                                    }
                                                )
                                            }
                                        }
                                    )
                                }

                                val req = Request.Builder()
                                    .url(url)
                                    .post(payloadObj.toString().toRequestBody(JSON_MEDIA_TYPE))
                                    .header("x-goog-api-key", currentKey)
                                    .header("Content-Type", "application/json")
                                    .header("Connection", "keep-alive")
                                    .build()

                                sharedKeepAliveClient.newCall(req).execute().use { resp ->
                                    val rawBody = resp.body?.string().orEmpty()
                                    if (!resp.isSuccessful) {
                                        val code = resp.code
                                        val lowerBody = rawBody.lowercase()
                                        if (code == 401 ||
                                            lowerBody.contains("api_key_invalid") ||
                                            lowerBody.contains("api key not valid")
                                        ) {
                                            deadKeyIndices.add(keyIdx)
                                            lastErr = IOException("Gemini key #${keyIdx + 1} invalid (HTTP $code): ${rawBody.take(180)}")
                                            Log.w(TAG, "Gemini key #${keyIdx + 1} invalid HTTP $code — rotating to backup API key!")
                                            moveToNextKey = true
                                            return@use
                                        }
                                        if (code == 403 || lowerBody.contains("permission_denied")) {
                                            model403Count++
                                            lastErr = IOException("Gemini key #${keyIdx + 1} HTTP 403 ($modelId): ${rawBody.take(180)}")
                                            skipRestOfModel = true
                                            return@use
                                        }
                                        if (code == 429 ||
                                            lowerBody.contains("resource_exhausted") ||
                                            lowerBody.contains("quota") ||
                                            lowerBody.contains("rate limit")
                                        ) {
                                            val isZeroQuota = lowerBody.contains("limit: 0") ||
                                                (lowerBody.contains("free_tier") && lowerBody.contains("limit") && lowerBody.contains(": 0"))
                                            if (isZeroQuota) {
                                                unavailableModels.add(modelId)
                                            } else {
                                                val waitMs = parseRetryAfterMs(rawBody, resp.header("Retry-After"))
                                                rateLimitedUntilByKeyModel["$keyIdx|$modelId"] = System.currentTimeMillis() + waitMs
                                                sawRateLimit = true
                                            }
                                            lastErr = IOException("Gemini key #${keyIdx + 1} HTTP 429 ($modelId): ${rawBody.take(160)}")
                                            Log.w(TAG, "Gemini '$modelId' on Key #${keyIdx + 1} hit 429/quota — switching model/key!")
                                            skipRestOfModel = true
                                            return@use
                                        }
                                        if (code == 404 || lowerBody.contains("not_found") || lowerBody.contains("is not found")) {
                                            model404Count++
                                            lastErr = IOException("Endpoint/model HTTP 404 ($modelId): ${rawBody.take(160)}")
                                            // Break out of attempts for this URL so we try next endpoint URL (e.g. v1beta1)
                                            throw NextEndpointException()
                                        }
                                        if (code == 400) {
                                            if (attempt.includeImages &&
                                                (lowerBody.contains("image") || lowerBody.contains("inlinedata") || lowerBody.contains("multimodal"))
                                            ) {
                                                textOnlyModels.add(modelId)
                                            }
                                            lastErr = IOException("Gemini HTTP 400 ($modelId): ${rawBody.take(220)}")
                                            Log.w(TAG, "Gemini '$modelId' HTTP 400 (mode=${attempt.toolMode}, tools=${attempt.includeTools}, img=${attempt.includeImages}); trying fallback attempt")
                                            return@use
                                        }
                                        throw IOException("Gemini HTTP $code ($modelId): ${rawBody.take(240)}")
                                    }

                                    // Success! Update active key & working model if rotated
                                    if (keyIdx != activeKeyIndex) {
                                        activeKeyIndex = keyIdx
                                        onActiveKeyRotated(keyIdx)
                                        Log.i(TAG, "Auto-failover switched active Gemini API key to Slot #${keyIdx + 1}")
                                    }
                                    activeWorkingModel = modelId

                                    val root = jsonParser.parseToJsonElement(rawBody).jsonObject
                                    val candidate = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                                        ?: throw IOException("Gemini empty candidates response")
                                    val modelContent = candidate["content"]?.jsonObject
                                        ?: throw IOException("Gemini candidate missing content")
                                    val partsArr = modelContent["parts"]?.jsonArray.orEmpty()

                                    // Persist exact model turn cleanly into multi-turn conversation
                                    contentsHistory.add(
                                        buildJsonObject {
                                            put("role", "model")
                                            put("parts", JsonArray(partsArr))
                                        }
                                    )
                                    totalLiveTurns++

                                    val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                    val shortModel = modelId.substringAfterLast('/')
                                    val modelTag = "$shortModel (Gemini Key#${keyIdx + 1} • ${rtt}ms)"

                                    val fnCallPart = partsArr.firstOrNull { p ->
                                        (p as? JsonObject)?.get("functionCall") is JsonObject
                                    } as? JsonObject

                                    if (fnCallPart != null) {
                                        val fnObj = fnCallPart["functionCall"]!!.jsonObject
                                        val fnName = fnObj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                        val argsMap: Map<String, JsonElement> =
                                            (fnObj["args"] as? JsonObject) ?: JsonObject(emptyMap())
                                        lastToolCallName = fnName

                                        return@withContext LivePipeProtocol.parseToolCallToLiveTurn(
                                            toolName = fnName,
                                            args = argsMap,
                                            roundTripMs = rtt,
                                            stepNumber = stepNumber,
                                            modelTag = modelTag,
                                            batchPrefix = "GeminiLive"
                                        )
                                    }

                                    // Fallback if model returned text / inline JSON
                                    val textReply = partsArr.mapNotNull { p ->
                                        val obj = p as? JsonObject ?: return@mapNotNull null
                                        if (obj["thought"]?.jsonPrimitive?.contentOrNull == "true") return@mapNotNull null
                                        obj["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                    }.joinToString("\n").trim()
                                    lastToolCallName = null

                                    val inlineTurn = tryParseInlineJsonResponse(textReply, rtt, stepNumber, modelTag)
                                    if (inlineTurn != null) return@withContext inlineTurn

                                    val isPureChat = stepNumber == 1 &&
                                        textReply.isNotBlank() &&
                                        LivePipeProtocol.isLikelyPureConversationalGoal(goal)
                                    return@withContext if (isPureChat) {
                                        LiveTurnDecision(
                                            decision = AgentActionDecision(
                                                thought = "Gemini Live chat reply",
                                                action = AgentActionType.DONE,
                                                isGoalComplete = true,
                                                spokenHindi = textReply,
                                                modelUsed = modelTag
                                            ),
                                            roundTripMs = rtt,
                                            isConversationalChatOnly = true,
                                            chatReplyHindi = textReply,
                                            modelUsed = modelTag
                                        )
                                    } else {
                                        LiveTurnDecision(
                                            decision = AgentActionDecision(
                                                thought = textReply.ifBlank { "Re-observing screen to continue active step" },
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
                            } catch (_: NextEndpointException) {
                                break
                            } catch (t: Throwable) {
                                lastErr = t
                                Log.w(TAG, "Gemini key#${keyIdx + 1} / $modelId attempt failed: ${t.message}")
                            }
                        }
                    }
                    if (!moveToNextKey && model404Count >= endpoints.size) {
                        unavailableModels.add(modelId)
                    }
                    if (model403Count >= endpoints.size && keyIdx !in deadKeyIndices && candidateModels.size == 1) {
                        deadKeyIndices.add(keyIdx)
                        moveToNextKey = true
                    }
                }
            }
            if (!sawRateLimit) break
        }
        throw IllegalStateException(
            "Gemini Direct API failed across ${cleanKeys.size} key(s): ${lastErr?.message ?: "Unknown error"}",
            lastErr
        )
    }

    private class NextEndpointException : Exception()
    private class AuthFailException(msg: String) : IOException(msg)

    private fun tryParseInlineJsonResponse(
        textReply: String,
        rtt: Long,
        stepNumber: Int,
        modelTag: String
    ): LiveTurnDecision? {
        if (!textReply.contains("{") || !textReply.contains("}")) return null
        val cleaned = SuperAvonAiClient.extractJsonString(textReply)
        val parsedObj = runCatching { jsonParser.parseToJsonElement(cleaned).jsonObject }.getOrNull() ?: return null
        if (parsedObj["waitSeconds"] != null) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "wait_and_watch",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GeminiLive"
            )
        }
        if (parsedObj["actions"] is JsonArray) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "execute_actions",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GeminiLive"
            )
        }
        if (parsedObj["fields"] is JsonArray) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "request_upfront_inputs",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "GeminiLive"
            )
        }
        return null
    }

    /**
     * Ensures `contentsHistory` stays valid even when stepping down to plain-JSON mode (`includeTools = false`)
     * or text-only (`includeImages = false`), preventing HTTP 400 `function_response without tools`.
     */
    private fun prepareContentsForAttempt(
        includeTools: Boolean,
        includeImages: Boolean
    ): List<JsonObject> {
        if (includeTools && includeImages) return contentsHistory
        return contentsHistory.map { entry ->
            val role = entry["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val parts = entry["parts"] as? JsonArray ?: return@map entry
            val rewrittenParts = buildJsonArray {
                parts.forEach { p ->
                    val obj = p as? JsonObject ?: return@forEach
                    when {
                        !includeImages && obj["inlineData"] != null -> {
                            // Strip inline image bytes for text-only fallback
                        }
                        !includeTools && obj["functionResponse"] != null -> {
                            val fnResp = obj["functionResponse"]!!.jsonObject
                            val respObj = fnResp["response"] as? JsonObject
                            val obs = respObj?.get("observation")?.jsonPrimitive?.contentOrNull.orEmpty()
                            add(buildJsonObject { put("text", obs.ifBlank { fnResp.toString() }) })
                        }
                        !includeTools && obj["functionCall"] != null -> {
                            add(buildJsonObject { put("text", obj["functionCall"].toString()) })
                        }
                        else -> add(obj)
                    }
                }
                if (!includeTools && role == "user" && entry == contentsHistory.lastOrNull()) {
                    add(
                        buildJsonObject {
                            put(
                                "text",
                                "Respond ONLY with valid JSON: {\"thought\":\"...\",\"spokenHindi\":\"...\",\"milestones\":[...],\"successCriteria\":\"...\",\"actions\":[{\"action\":\"...\"}]} or {\"waitSeconds\":10,\"waitUntilText\":\"...\",\"reasonHindi\":\"...\"}."
                            )
                        }
                    )
                }
            }
            val safeParts = if (rewrittenParts.isEmpty()) {
                buildJsonArray { add(buildJsonObject { put("text", "Continue") }) }
            } else {
                rewrittenParts
            }
            buildJsonObject {
                put("role", role)
                put("parts", safeParts)
            }
        }
    }

    private suspend fun ensureBidiWebSocketConnectedLocked(
        apiKey: String,
        modelId: String
    ) {
        val cleanModel = modelId.removePrefix("models/").substringAfterLast("/models/").trim()
        val needsNewSocket = bidiWebSocket == null ||
            bidiCloseError != null ||
            bidiNeedsReconnect ||
            bidiConnectedModel != cleanModel ||
            bidiConnectedKey != apiKey

        if (!needsNewSocket) return

        closeBidiWebSocketLocked()
        val modalities = if (
            cleanModel.contains("native-audio", ignoreCase = true) ||
            cleanModel.contains("gemini-4-live", ignoreCase = true) ||
            cleanModel.contains("3.8-live", ignoreCase = true) ||
            cleanModel.contains("3.1-flash-live", ignoreCase = true) ||
            cleanModel.endsWith("-live", ignoreCase = true)
        ) {
            listOf("AUDIO", "TEXT")
        } else {
            listOf("TEXT", "AUDIO")
        }
        val setupTiers = listOf(
            BidiSetupTier(mediaResolution = "MEDIA_RESOLUTION_HIGH", thinkingLevel = "HIGH", enableCompression = true),
            BidiSetupTier(mediaResolution = "MEDIA_RESOLUTION_HIGH", thinkingLevel = "MEDIUM", enableCompression = true),
            BidiSetupTier(mediaResolution = "MEDIA_RESOLUTION_HIGH", thinkingLevel = null, enableCompression = true),
            BidiSetupTier(mediaResolution = "MEDIA_RESOLUTION_MEDIUM", thinkingLevel = null, enableCompression = true),
            BidiSetupTier(mediaResolution = null, thinkingLevel = null, enableCompression = false)
        )
        var connected = false
        var lastConnectErr: Throwable? = null
        for (modality in modalities) {
            for (tier in setupTiers) {
                try {
                    openBidiWebSocketAndSetup(
                        apiKey = apiKey,
                        cleanModel = cleanModel,
                        responseModality = modality,
                        setupTier = tier
                    )
                    connected = true
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (auth: AuthFailException) {
                    throw auth
                } catch (t: Throwable) {
                    lastConnectErr = t
                    closeBidiWebSocketLocked()
                }
            }
            if (connected) break
        }
        if (!connected) {
            throw lastConnectErr ?: IOException("Gemini Live Bidi WebSocket setup failed ($cleanModel)")
        }
    }

    /**
     * Real Bidirectional WebSocket (`BidiGenerateContent`) for `AIza` keys when running Live WebSocket models
     * (e.g. `gemini-2.5-flash-native-audio-preview-*`, `gemini-3.1-flash-live-preview`, `gemini-2.0-flash-live-001`).
     */
    private suspend fun executeViaBidiWebSocket(
        apiKey: String,
        modelId: String,
        keyIdx: Int,
        goal: String,
        stepNumber: Int,
        t0: Long
    ): LiveTurnDecision {
        val cleanModel = modelId.removePrefix("models/").substringAfterLast("/models/").trim()
        ensureBidiWebSocketConnectedLocked(apiKey, cleanModel)

        val ws = bidiWebSocket ?: throw IOException("Bidi WebSocket not open")
        val ch = bidiIncoming ?: throw IOException("Bidi WebSocket channel missing")

        val b64Img = encodeBitmapJpeg(lastTurnBitmap)
        if (!b64Img.isNullOrBlank()) {
            val mediaFrame = buildJsonObject {
                put(
                    "realtimeInput",
                    buildJsonObject {
                        put(
                            "video",
                            buildJsonObject {
                                put("mimeType", "image/jpeg")
                                put("data", b64Img)
                            }
                        )
                    }
                )
            }
            ws.send(mediaFrame.toString())
        }

        val pendingId = bidiPendingCallId
        val pendingName = bidiPendingCallName
        if (!pendingName.isNullOrBlank() && !pendingId.isNullOrBlank()) {
            val toolRespFrame = buildJsonObject {
                put(
                    "toolResponse",
                    buildJsonObject {
                        put(
                            "functionResponses",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("id", pendingId)
                                        put("name", pendingName)
                                        put(
                                            "response",
                                            buildJsonObject {
                                                put("observation", lastTurnObservationText)
                                            }
                                        )
                                    }
                                )
                            }
                        )
                    }
                )
            }
            bidiPendingCallId = null
            bidiPendingCallName = null
            ws.send(toolRespFrame.toString())
        } else {
            val userFrame = buildJsonObject {
                put(
                    "clientContent",
                    buildJsonObject {
                        put(
                            "turns",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("role", "user")
                                        put(
                                            "parts",
                                            buildJsonArray {
                                                add(buildJsonObject { put("text", lastUserPromptText) })
                                            }
                                        )
                                    }
                                )
                            }
                        )
                        put("turnComplete", true)
                    }
                )
            }
            ws.send(userFrame.toString())
        }

        var nudged = false
        val textBuffer = StringBuilder()
        return withTimeout(45_000L) {
            while (true) {
                val res = ch.receiveCatching()
                if (res.isClosed) {
                    val cause = res.exceptionOrNull() ?: bidiCloseError
                    throw cause ?: IOException("Gemini Bidi WebSocket closed unexpectedly")
                }
                val raw = res.getOrNull() ?: continue
                val msgObj = runCatching { jsonParser.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue

                if (msgObj.containsKey("goAway")) {
                    bidiNeedsReconnect = true
                }

                val toolCallObj = msgObj["toolCall"] as? JsonObject
                val fnCalls = toolCallObj?.get("functionCalls") as? JsonArray
                val firstFn = fnCalls?.firstOrNull() as? JsonObject
                if (firstFn != null) {
                    val callId = firstFn["id"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "bidi_call_$stepNumber" }
                    val fnName = firstFn["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val argsMap = (firstFn["args"] as? JsonObject) ?: JsonObject(emptyMap())
                    bidiPendingCallId = callId
                    bidiPendingCallName = fnName
                    totalLiveTurns++
                    val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    val modelTag = "$cleanModel (Live WS Key#${keyIdx + 1} • ${rtt}ms)"
                    return@withTimeout LivePipeProtocol.parseToolCallToLiveTurn(
                        toolName = fnName,
                        args = argsMap,
                        roundTripMs = rtt,
                        stepNumber = stepNumber,
                        modelTag = modelTag,
                        batchPrefix = "GeminiLiveWS"
                    )
                }

                val serverContent = msgObj["serverContent"] as? JsonObject
                if (serverContent != null) {
                    val outTranscript = (serverContent["outputTranscription"] as? JsonObject)
                        ?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (outTranscript.isNotBlank()) textBuffer.append(outTranscript)

                    val modelTurn = serverContent["modelTurn"] as? JsonObject
                    val parts = modelTurn?.get("parts") as? JsonArray
                    parts?.forEach { p ->
                        val t = (p as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (t.isNotBlank()) textBuffer.append(t)
                    }

                    val turnDone = serverContent["turnComplete"]?.jsonPrimitive?.booleanOrNull == true
                    if (turnDone) {
                        val combined = textBuffer.toString().trim()
                        val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        val modelTag = "$cleanModel (Live WS Key#${keyIdx + 1} • ${rtt}ms)"
                        val inlineTurn = tryParseInlineJsonResponse(combined, rtt, stepNumber, modelTag)
                        if (inlineTurn != null) {
                            totalLiveTurns++
                            return@withTimeout inlineTurn
                        }
                        if (!nudged) {
                            nudged = true
                            textBuffer.clear()
                            val nudgeFrame = buildJsonObject {
                                put(
                                    "clientContent",
                                    buildJsonObject {
                                        put(
                                            "turns",
                                            buildJsonArray {
                                                add(
                                                    buildJsonObject {
                                                        put("role", "user")
                                                        put(
                                                            "parts",
                                                            buildJsonArray {
                                                                add(
                                                                    buildJsonObject {
                                                                        val nudgeMsg = if (stepNumber <= 1) {
                                                                            "Do NOT reply with plain text or audio only! Call `execute_actions`, `wait_and_watch`, `request_upfront_inputs`, or `chat_reply` NOW."
                                                                        } else {
                                                                            "Do NOT reply with plain text or audio only! Based on the latest step observation, call `execute_actions`, `wait_and_watch`, `pause_for_user`, or `finish_task` NOW."
                                                                        }
                                                                        put("text", nudgeMsg)
                                                                    }
                                                                )
                                                            }
                                                        )
                                                    }
                                                )
                                            }
                                        )
                                        put("turnComplete", true)
                                    }
                                )
                            }
                            ws.send(nudgeFrame.toString())
                        } else {
                            totalLiveTurns++
                            val isPureChat = stepNumber == 1 &&
                                combined.isNotBlank() &&
                                LivePipeProtocol.isLikelyPureConversationalGoal(goal)
                            return@withTimeout if (isPureChat) {
                                LiveTurnDecision(
                                    decision = AgentActionDecision(
                                        thought = "Gemini Live WS reply",
                                        action = AgentActionType.DONE,
                                        isGoalComplete = true,
                                        spokenHindi = combined,
                                        modelUsed = modelTag
                                    ),
                                    roundTripMs = rtt,
                                    isConversationalChatOnly = true,
                                    chatReplyHindi = combined,
                                    modelUsed = modelTag
                                )
                            } else {
                                LiveTurnDecision(
                                    decision = AgentActionDecision(
                                        thought = combined.ifBlank { "Re-observing screen to continue active step" },
                                        action = AgentActionType.WAIT,
                                        waitSeconds = 1,
                                        modelUsed = modelTag
                                    ),
                                    roundTripMs = rtt,
                                    modelUsed = modelTag
                                )
                            }
                        }
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }
    }

    private suspend fun openBidiWebSocketAndSetup(
        apiKey: String,
        cleanModel: String,
        responseModality: String,
        setupTier: BidiSetupTier = BidiSetupTier("MEDIA_RESOLUTION_HIGH", "HIGH", true)
    ) {
        val channel = Channel<String>(Channel.UNLIMITED)
        bidiIncoming = channel
        bidiCloseError = null
        bidiNeedsReconnect = false
        bidiPendingCallId = null
        bidiPendingCallName = null

        val wsUrl = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(wsUrl).build()

        val ws = sharedKeepAliveClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val supportsThinkingLevel = cleanModel.contains("gemini-4", ignoreCase = true) ||
                        cleanModel.contains("gemini-3", ignoreCase = true)
                    val setupObj = buildJsonObject {
                        put(
                            "setup",
                            buildJsonObject {
                                put("model", "models/$cleanModel")
                                put(
                                    "generationConfig",
                                    buildJsonObject {
                                        put(
                                            "responseModalities",
                                            buildJsonArray { add(JsonPrimitive(responseModality)) }
                                        )
                                        if (setupTier.mediaResolution != null) {
                                            put("mediaResolution", setupTier.mediaResolution)
                                        }
                                        if (setupTier.thinkingLevel != null && supportsThinkingLevel) {
                                            put(
                                                "thinkingConfig",
                                                buildJsonObject {
                                                    put("thinkingLevel", setupTier.thinkingLevel)
                                                }
                                            )
                                        }
                                    }
                                )
                                if (setupTier.enableCompression) {
                                    put(
                                        "contextWindowCompression",
                                        buildJsonObject {
                                            put("triggerTokens", 104_857)
                                            put(
                                                "slidingWindow",
                                                buildJsonObject {
                                                    put("targetTokens", 52_428)
                                                }
                                            )
                                        }
                                    )
                                }
                                if (responseModality == "AUDIO") {
                                    put("outputAudioTranscription", buildJsonObject { })
                                }
                                put(
                                    "systemInstruction",
                                    buildJsonObject {
                                        put(
                                            "parts",
                                            buildJsonArray {
                                                add(buildJsonObject { put("text", LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT) })
                                            }
                                        )
                                    }
                                )
                                put("tools", GEMINI_REST_TOOLS_SCHEMA)
                            }
                        )
                    }
                    webSocket.send(setupObj.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    channel.trySend(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                    channel.trySend(bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    val err = if (code == 401 || reason.contains("API key", ignoreCase = true)) {
                        AuthFailException("WS closed $code: $reason")
                    } else {
                        IOException("WS closed $code: $reason")
                    }
                    bidiCloseError = err
                    channel.close(err)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code ?: 0
                    val err = if (code == 401 || code == 403) AuthFailException("WS auth failed ($code)") else t
                    bidiCloseError = err
                    channel.close(err)
                }
            }
        )
        bidiWebSocket = ws
        bidiConnectedModel = cleanModel
        bidiConnectedKey = apiKey

        // Wait for server `setupComplete` ack so we immediately catch 1007/1008/auth rejections cleanly
        withTimeout(8_000L) {
            while (true) {
                val res = channel.receiveCatching()
                if (res.isClosed) {
                    throw res.exceptionOrNull() ?: bidiCloseError ?: IOException("Bidi WS setup rejected")
                }
                val txt = res.getOrNull() ?: continue
                if (txt.contains("setupComplete")) {
                    return@withTimeout
                }
            }
        }
    }

    private fun closeBidiWebSocketLocked() {
        runCatching { bidiWebSocket?.close(1000, "closed") }
        bidiWebSocket = null
        runCatching { bidiIncoming?.close() }
        bidiIncoming = null
        bidiCloseError = null
        bidiConnectedModel = ""
        bidiConnectedKey = ""
        bidiPendingCallId = null
        bidiPendingCallName = null
        bidiNeedsReconnect = false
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

    private fun compactHistoricalContentsLocked(goal: String) {
        if (contentsHistory.isEmpty()) return
        for (i in contentsHistory.indices) {
            val entry = contentsHistory[i]
            val role = entry["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (role != "user") continue
            val parts = entry["parts"] as? JsonArray ?: continue
            val newParts = buildJsonArray {
                parts.forEach { p ->
                    val obj = p as? JsonObject ?: return@forEach
                    when {
                        obj["inlineData"] != null -> {
                            // Strip historical screenshots to keep payload ultra-fast
                        }
                        obj["text"] != null -> {
                            val t = obj["text"]!!.jsonPrimitive.contentOrNull.orEmpty()
                            add(buildJsonObject { put("text", GroqLivePipeEngine.compactHistoricalScreenText(t)) })
                        }
                        obj["functionResponse"] != null -> {
                            val fnResp = obj["functionResponse"]!!.jsonObject
                            val respObj = fnResp["response"] as? JsonObject
                            val obs = respObj?.get("observation")?.jsonPrimitive?.contentOrNull.orEmpty()
                            val compactResp = buildJsonObject {
                                respObj?.forEach { (k, v) ->
                                    if (k == "observation") {
                                        put("observation", GroqLivePipeEngine.compactHistoricalScreenText(obs))
                                    } else {
                                        put(k, v)
                                    }
                                }
                            }
                            add(
                                buildJsonObject {
                                    put(
                                        "functionResponse",
                                        buildJsonObject {
                                            put("name", fnResp["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                                            put("response", compactResp)
                                        }
                                    )
                                }
                            )
                        }
                        else -> add(obj)
                    }
                }
            }
            contentsHistory[i] = buildJsonObject {
                put("role", role)
                put("parts", newParts)
            }
        }
        trimContentsWindowLocked(goal, maxTailTurns = 6)
    }

    private fun trimContentsWindowLocked(goal: String, maxTailTurns: Int = 6) {
        if (contentsHistory.size <= maxTailTurns + 1) return
        val tail = contentsHistory.takeLast(maxTailTurns).toMutableList()
        while (tail.isNotEmpty()) {
            val first = tail.first()
            val role = first["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val firstPartHasFnResp = (first["parts"] as? JsonArray)
                ?.any { (it as? JsonObject)?.containsKey("functionResponse") == true } == true
            if (role == "model" || firstPartHasFnResp) {
                tail.removeAt(0)
            } else {
                break
            }
        }
        contentsHistory.clear()
        contentsHistory.add(
            buildJsonObject {
                put("role", "user")
                put(
                    "parts",
                    buildJsonArray {
                        add(buildJsonObject { put("text", "ACTIVE GOAL (do not stop until visibly verified): \"$goal\"") })
                    }
                )
            }
        )
        contentsHistory.addAll(tail)
    }

    private suspend fun buildUserContent(text: String, bitmap: Bitmap?): JsonObject {
        val b64 = encodeBitmapJpeg(bitmap)
        return buildJsonObject {
            put("role", "user")
            put(
                "parts",
                buildJsonArray {
                    add(buildJsonObject { put("text", text) })
                    if (!b64.isNullOrBlank()) {
                        add(
                            buildJsonObject {
                                put(
                                    "inlineData",
                                    buildJsonObject {
                                        put("mimeType", "image/jpeg")
                                        put("data", b64)
                                    }
                                )
                            }
                        )
                    }
                }
            )
        }
    }

    private suspend fun encodeBitmapJpeg(bitmap: Bitmap?): String? {
        if (bitmap == null || bitmap.isRecycled) return null
        return withContext(Dispatchers.Default) {
            runCatching {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
                    Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                }
            }.getOrNull()
        }
    }

    override suspend fun close() {
        mutex.withLock {
            isConnected = false
            contentsHistory.clear()
            lastToolCallName = null
            lastTurnBitmap = null
            closeBidiWebSocketLocked()
        }
    }

    companion object {
        private const val TAG = "GeminiDirectKeyPipe"
        private const val MAX_GEMINI_SCREEN_CHARS = 16000
        private const val MAX_GEMINI_APPS_CHARS = 5500

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

        private val sharedKeepAliveClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(35, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        data class GeminiModelMethods(
            val supportsGenerate: Boolean,
            val supportsBidi: Boolean
        )

        private val discoveredModelMethods = ConcurrentHashMap<String, GeminiModelMethods>()

        private val vertexExpressOnlyKeys = ConcurrentHashMap.newKeySet<String>()

        internal fun markVertexExpressOnlyKey(apiKey: String) {
            val clean = apiKey.trim()
            if (clean.isNotBlank() && !clean.startsWith("AIza")) {
                vertexExpressOnlyKeys.add(clean)
            }
        }

        internal fun isVertexExpressOnlyKey(apiKey: String): Boolean {
            val clean = apiKey.trim()
            return clean.isNotBlank() && !clean.startsWith("AIza") && vertexExpressOnlyKeys.contains(clean)
        }

        internal fun supportsGenerativeLanguageBidi(apiKey: String): Boolean {
            val clean = apiKey.trim()
            return clean.isNotBlank() && !isVertexExpressOnlyKey(clean)
        }

        private val PAID_OR_NON_LIVE_GEMINI_KEYWORDS = listOf(
            "-pro",
            "pro-",
            ".pro",
            "ultra",
            "argon",
            "deep-research",
            "computer-use",
            "robotics",
            "imagen",
            "veo",
            "lyria",
            "nano-banana",
            "-image",
            "tts",
            "embedding",
            "aqa",
            "biscuit",
            "learnlm",
            "transcribe",
            "live-translate",
            "gemini-1.0",
            "gemini-1.5",
            "gemini-exp",
            "native-audio-only"
        )

        /**
         * Strictly Free-Tier Vertex AI Express Mode (`AQ.`) Flash candidates probed LIVE against
         * `aiplatform.googleapis.com/v1/publishers/google/models/{id}:generateContent` with `maxOutputTokens: 8`!
         * Paid Pro/Ultra/preview-pro models are intentionally excluded so ONLY free-tier models connect.
         */
        private val VERTEX_EXPRESS_LIVE_PROBE_IDS = listOf(
            "gemini-3.8-flash",
            "gemini-3-flash-preview",
            "gemini-3.1-flash-lite-preview",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.0-flash",
            "gemini-2.0-flash-lite"
        )

        private val NON_CHAT_UTILITY_KEYWORDS = listOf(
            "imagen",
            "veo",
            "lyria",
            "nano-banana",
            "-image",
            "tts",
            "embedding",
            "aqa",
            "biscuit",
            "transcribe",
            "live-translate",
            "gemini-1.0",
            "gemini-1.5",
            "robotics"
        )

        /**
         * Allows ALL usable Gemini chat, reasoning, and Live WebSocket models for a user's OWN API key
         * (including Gemini 2.0, 2.5 Flash/Pro, 3.0, 3.5, 4, Live, Native Audio) — excluding only non-chat
         * utility endpoints like embeddings, Imagen, Veo, and TTS-only models.
         */
        fun isUsableDirectKeyGeminiModel(modelId: String): Boolean {
            val clean = modelId.removePrefix("models/").substringAfterLast("/models/").trim()
            if (clean.isBlank()) return false
            val lower = clean.lowercase()
            if (!lower.contains("gemini")) return false
            return NON_CHAT_UTILITY_KEYWORDS.none { bad -> lower.contains(bad) }
        }

        /**
         * Strictly allows ONLY Free-Tier Gemini Flash / Flash-Lite / Live WebSocket models
         * for built-in Firebase Free Tier mode.
         */
        fun isFreeTierGeminiModel(modelId: String): Boolean {
            val clean = modelId.removePrefix("models/").substringAfterLast("/models/").trim()
            if (clean.isBlank()) return false
            val lower = clean.lowercase()
            if (!lower.contains("gemini")) return false
            if (PAID_OR_NON_LIVE_GEMINI_KEYWORDS.any { bad -> lower.contains(bad) }) return false
            return lower.contains("flash") || lower.contains("live") || lower.contains("hydrogen")
        }

        internal fun isBidiOnlyModel(modelId: String): Boolean {
            val clean = modelId.removePrefix("models/").substringAfterLast("/models/").trim()
            val caps = discoveredModelMethods[clean]
            if (caps != null) {
                return caps.supportsBidi && !caps.supportsGenerate
            }
            val lower = clean.lowercase()
            return lower.contains("native-audio") ||
                lower.contains("gemini-live-") ||
                lower.contains("flash-live") ||
                lower.contains("live-extended") ||
                lower.endsWith("-live") ||
                lower.contains("-live-")
        }

        /**
         * Finds the highest-level available Live / Bidi WebSocket model from a fetched model list.
         */
        fun findHighestLiveModel(models: List<String>): String? {
            val liveOnes = models
                .map { it.removePrefix("models/").substringAfterLast("/models/").trim() }
                .filter { isUsableDirectKeyGeminiModel(it) && isBidiOnlyModel(it) }
                .distinct()
            if (liveOnes.isEmpty()) return null
            fun liveRank(id: String): Int {
                val l = id.lowercase()
                return when {
                    l == "gemini-4-live" -> 1
                    l.contains("gemini-4") && l.contains("live") -> 2
                    l == "gemini-3.8-live" -> 3
                    l.contains("gemini-3.8") && l.contains("live") -> 4
                    l.contains("gemini-3.5") && l.contains("live") -> 5
                    l.contains("gemini-3.1-flash-live") -> 6
                    l.contains("gemini-3") && l.contains("live") -> 7
                    l.contains("gemini-2.5-flash-native-audio") -> 8
                    l.contains("gemini-2.5") && (l.contains("live") || l.contains("native-audio")) -> 9
                    l.contains("gemini-2.0-flash-live") -> 10
                    else -> 20
                }
            }
            return liveOnes.minWithOrNull(compareBy<String>({ liveRank(it) }, { it.length }))
        }

        internal fun rankDiscoveredGeminiModels(rawIds: List<String>): List<String> {
            val filtered = rawIds
                .map { it.removePrefix("models/").substringAfterLast("/models/").trim() }
                .filter { isUsableDirectKeyGeminiModel(it) }
                .distinct()

            fun score(id: String): Int {
                val lower = id.lowercase()
                val bidiOnly = isBidiOnlyModel(id)
                return when {
                    lower == "gemini-4-live" -> 1
                    lower == "gemini-3.8-live" -> 2
                    lower.contains("gemini-3.5") && !bidiOnly -> 3
                    lower.contains("gemini-3") && lower.contains("flash") && !bidiOnly -> 4
                    lower.contains("gemini-4-hydrogen") -> 5
                    lower == "gemini-2.5-flash" -> 6
                    lower.contains("gemini-2.5-flash") && !lower.contains("lite") && !bidiOnly -> 7
                    lower == "gemini-2.5-pro" -> 8
                    lower.contains("gemini-2.5-pro") -> 9
                    lower == "gemini-2.5-flash-lite" -> 10
                    lower.contains("gemini-2.5-flash-lite") && !bidiOnly -> 11
                    lower == "gemini-2.0-flash" -> 12
                    lower.contains("gemini-2.0-flash") && !lower.contains("lite") && !bidiOnly -> 13
                    lower.contains("gemini-3.1-flash-live") -> 14
                    lower.contains("native-audio") -> 15
                    lower.contains("live") || bidiOnly -> 16
                    lower.contains("flash") && !bidiOnly -> 17
                    lower.contains("pro") -> 18
                    else -> 22
                }
            }
            return filtered.sortedWith(compareBy<String>({ score(it) }, { it.length }))
        }

        internal fun buildGenerateEndpoints(apiKey: String, modelId: String): List<String> {
            val cleanModel = modelId.removePrefix("models/").substringAfterLast("/models/").trim()
            return if (!isVertexExpressOnlyKey(apiKey)) {
                listOf(
                    "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent",
                    "https://generativelanguage.googleapis.com/v1alpha/models/$cleanModel:generateContent"
                )
            } else {
                // Only route to Vertex AI Express Mode when the key is explicitly Vertex-Express-only!
                listOf(
                    "https://aiplatform.googleapis.com/v1/publishers/google/models/$cleanModel:generateContent",
                    "https://aiplatform.googleapis.com/v1beta1/publishers/google/models/$cleanModel:generateContent"
                )
            }
        }

        private val RETRY_AFTER_REGEX = Regex("""retry in\s+([0-9]+(?:\.[0-9]+)?)\s*s""", RegexOption.IGNORE_CASE)

        fun parseRetryAfterMs(errorBody: String, retryAfterHeader: String?): Long {
            val headerSec = retryAfterHeader?.trim()?.toDoubleOrNull()
            if (headerSec != null && headerSec > 0.0) {
                return (headerSec * 1000.0).toLong().coerceIn(2_000L, 60_000L)
            }
            val m = RETRY_AFTER_REGEX.find(errorBody)
            if (m != null) {
                val sec = m.groupValues[1].toDoubleOrNull() ?: 12.0
                return ((sec * 1000.0).toLong() + 500L).coerceIn(2_000L, 60_000L)
            }
            return 12_000L
        }

        @Volatile
        private var cachedKeyFingerprint: String = ""

        @Volatile
        private var cachedResult: GeminiFetchModelsResult? = null

        @Volatile
        private var cachedTimestampMs: Long = 0L

        fun invalidateCache() {
            cachedKeyFingerprint = ""
            cachedResult = null
            cachedTimestampMs = 0L
        }

        /**
         * Fetches real-time Free-Tier Gemini models across all stored Gemini keys (trying primary first,
         * failing over automatically if a key is invalid/quota-exhausted).
         */
        suspend fun fetchLiveGeminiModels(
            apiKeys: List<String>,
            selectedKeyIndex: Int = 0,
            forceRefresh: Boolean = false
        ): GeminiFetchModelsResult = withContext(Dispatchers.IO) {
            val cleaned = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
            if (cleaned.isEmpty()) {
                throw IllegalStateException("Add a Gemini API key to fetch real-time Free-Tier Gemini models.")
            }

            val safeIdx = selectedKeyIndex.coerceIn(0, cleaned.lastIndex)
            val ordered = buildList {
                add(safeIdx to cleaned[safeIdx])
                cleaned.forEachIndexed { idx, k ->
                    if (idx != safeIdx) add(idx to k)
                }
            }

            val fingerprint = ordered.joinToString("|") { "${it.first}:${it.second.takeLast(8)}" }
            val now = System.currentTimeMillis()
            val cached = cachedResult
            if (!forceRefresh && cached != null && cachedKeyFingerprint == fingerprint && (now - cachedTimestampMs) < 300_000L) {
                return@withContext cached
            }

            var lastErr: Throwable? = null
            for ((slotIdx, key) in ordered) {
                try {
                    val result = try {
                        val glRes = fetchFromGenerativeLanguageListing(key, slotIdx)
                        vertexExpressOnlyKeys.remove(key)
                        glRes
                    } catch (glErr: Throwable) {
                        if (key.startsWith("AIza")) throw glErr
                        // New AQ. AI Studio keys succeed on generativelanguage.googleapis.com above;
                        // only legacy Vertex-Express-only AQ. keys fall back to aiplatform.googleapis.com!
                        val expressRes = fetchFromVertexExpressOrListing(key, slotIdx)
                        markVertexExpressOnlyKey(key)
                        expressRes
                    }
                    if (result.models.isNotEmpty()) {
                        cachedKeyFingerprint = fingerprint
                        cachedResult = result
                        cachedTimestampMs = now
                        Log.i(TAG, "Real-time fetched ${result.models.size} Free-Tier Gemini models via Key#${slotIdx + 1} (${result.sourceLabel})")
                        return@withContext result
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Gemini model fetch failed on Key#${slotIdx + 1}: ${t.message}; trying next key if available")
                }
            }
            throw IllegalStateException(
                "Could not fetch live Free-Tier Gemini models: ${lastErr?.message ?: "Check API key or internet connection"}",
                lastErr
            )
        }

        private fun fetchFromGenerativeLanguageListing(apiKey: String, slotIdx: Int): GeminiFetchModelsResult {
            val cleanKey = apiKey.trim().trim('"', '\'', ' ')
            val encodedKey = java.net.URLEncoder.encode(cleanKey, "UTF-8")
            val urls = listOf(
                "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100&key=$encodedKey",
                "https://generativelanguage.googleapis.com/v1/models?pageSize=100&key=$encodedKey",
                "https://generativelanguage.googleapis.com/v1alpha/models?pageSize=100&key=$encodedKey"
            )
            val discovered = mutableListOf<String>()
            var lastErrorMsg = ""
            var sawInvalidKeyError = false
            var sawAuthOrQuotaError = false

            for (url in urls) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .get()
                        .header("x-goog-api-key", cleanKey)
                        .header("Accept", "application/json")
                        .header("Connection", "keep-alive")
                        .build()
                    sharedKeepAliveClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            val lower = body.lowercase()
                            if (lower.contains("api_key_invalid") || lower.contains("api key not valid")) {
                                sawInvalidKeyError = true
                            }
                            if (resp.code == 401 || resp.code == 403 || resp.code == 429) {
                                sawAuthOrQuotaError = true
                            }
                            lastErrorMsg = "HTTP ${resp.code}: ${body.take(180)}"
                            return@use
                        }
                        parseGeminiModelsJson(body, discovered)
                    }
                    if (discovered.isNotEmpty()) break
                } catch (t: Throwable) {
                    lastErrorMsg = t.message ?: "Network error"
                }
            }

            // If models.list endpoint is restricted on this key (not invalid key), probe core Gemini models directly via :generateContent
            if (discovered.isEmpty() && !sawInvalidKeyError) {
                val directProbes = listOf(
                    "gemini-2.5-flash",
                    "gemini-2.5-flash-lite",
                    "gemini-2.0-flash",
                    "gemini-2.0-flash-lite"
                )
                for (candidate in directProbes) {
                    try {
                        val probeUrl = "https://generativelanguage.googleapis.com/v1beta/models/$candidate:generateContent?key=$encodedKey"
                        val probeBody = """{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}"""
                        val req = Request.Builder()
                            .url(probeUrl)
                            .post(probeBody.toRequestBody(JSON_MEDIA_TYPE))
                            .header("x-goog-api-key", cleanKey)
                            .header("Content-Type", "application/json")
                            .build()
                        sharedKeepAliveClient.newCall(req).execute().use { resp ->
                            val body = resp.body?.string().orEmpty()
                            if (resp.isSuccessful || resp.code == 429) {
                                discoveredModelMethods[candidate] = GeminiModelMethods(
                                    supportsGenerate = true,
                                    supportsBidi = false
                                )
                                discovered.add(candidate)
                            } else {
                                val lower = body.lowercase()
                                if (lower.contains("api_key_invalid") || lower.contains("api key not valid")) {
                                    sawInvalidKeyError = true
                                }
                                lastErrorMsg = "HTTP ${resp.code}: ${body.take(180)}"
                            }
                        }
                        if (sawInvalidKeyError) break
                    } catch (t: Throwable) {
                        lastErrorMsg = t.message ?: lastErrorMsg
                    }
                }
            }

            val ranked = rankDiscoveredGeminiModels(discovered)
            if (ranked.isEmpty()) {
                val detail = if (sawInvalidKeyError || sawAuthOrQuotaError) {
                    "API key rejected or quota exceeded ($lastErrorMsg)"
                } else {
                    lastErrorMsg.ifBlank { "No generative Gemini models returned" }
                }
                throw IOException(detail)
            }
            return GeminiFetchModelsResult(
                models = ranked,
                activeKeyIndex = slotIdx,
                sourceLabel = "Gemini AI Studio (Live API)"
            )
        }

        private suspend fun fetchFromVertexExpressOrListing(apiKey: String, slotIdx: Int): GeminiFetchModelsResult {
            // 1. Try real-time dynamic GET listing from Vertex AI publisher models first
            val listUrls = listOf(
                "https://aiplatform.googleapis.com/v1beta1/publishers/google/models?pageSize=100",
                "https://aiplatform.googleapis.com/v1/publishers/google/models?pageSize=100"
            )
            val discoveredFromListing = mutableListOf<String>()
            for (url in listUrls) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .get()
                        .header("x-goog-api-key", apiKey)
                        .header("Accept", "application/json")
                        .header("Connection", "keep-alive")
                        .build()
                    sharedKeepAliveClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        val lower = body.lowercase()
                        if (lower.contains("api_key_invalid") || lower.contains("api key not valid")) {
                            throw IOException("HTTP ${resp.code}: ${body.take(150)}")
                        }
                        if (resp.isSuccessful && body.isNotBlank()) {
                            parseGeminiModelsJson(body, discoveredFromListing)
                        }
                    }
                } catch (io: IOException) {
                    if (io.message?.contains("API_KEY_INVALID", ignoreCase = true) == true ||
                        io.message?.contains("api key not valid", ignoreCase = true) == true
                    ) {
                        throw io
                    }
                } catch (_: Throwable) {
                    // Vertex Express keys may scope permissions strictly to :generateContent; fall back to live endpoint verification below
                }
            }
            val rankedFromListing = rankDiscoveredGeminiModels(discoveredFromListing)
            if (rankedFromListing.isNotEmpty()) {
                return GeminiFetchModelsResult(
                    models = rankedFromListing,
                    activeKeyIndex = slotIdx,
                    sourceLabel = "Vertex AI Express (Live Listed • Free-Tier Only)"
                )
            }

            // 2. If Express key only scopes :generateContent (no models.list permission), verify live models via real HTTP 200 :generateContent probes
            val probeResults = coroutineScope {
                VERTEX_EXPRESS_LIVE_PROBE_IDS.map { candidateId ->
                    async(Dispatchers.IO) {
                        probeVertexExpressModelLive(apiKey, candidateId)
                    }
                }.awaitAll()
            }

            val liveVerifiedModels = probeResults.mapNotNull { it.verifiedModelId }
            if (liveVerifiedModels.isNotEmpty()) {
                return GeminiFetchModelsResult(
                    models = rankDiscoveredGeminiModels(liveVerifiedModels),
                    activeKeyIndex = slotIdx,
                    sourceLabel = "Vertex AI Express (Free-Tier Verified)"
                )
            }

            val authOrQuotaFail = probeResults.firstOrNull { it.isKeyRejected }
                ?: probeResults.firstOrNull { it.errorMessage.isNotBlank() }
            throw IOException(
                authOrQuotaFail?.errorMessage?.ifBlank { null }
                    ?: "No Free-Tier Gemini models reachable with this Express key"
            )
        }

        private data class ExpressProbeOutcome(
            val verifiedModelId: String? = null,
            val isKeyRejected: Boolean = false,
            val errorMessage: String = ""
        )

        private fun probeVertexExpressModelLive(apiKey: String, modelId: String): ExpressProbeOutcome {
            val generatePayload = """{"contents":[{"role":"user","parts":[{"text":"ok"}]}],"generationConfig":{"maxOutputTokens":8}}"""
            val endpointsToProbe = listOf(
                "https://aiplatform.googleapis.com/v1/publishers/google/models/$modelId:generateContent",
                "https://aiplatform.googleapis.com/v1beta1/publishers/google/models/$modelId:generateContent"
            )
            var lastErr = ""
            var saw403 = false
            for (url in endpointsToProbe) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .post(generatePayload.toRequestBody(JSON_MEDIA_TYPE))
                        .header("x-goog-api-key", apiKey)
                        .header("Content-Type", "application/json")
                        .build()
                    sharedKeepAliveClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (resp.isSuccessful) {
                            discoveredModelMethods[modelId] = GeminiModelMethods(
                                supportsGenerate = true,
                                supportsBidi = false
                            )
                            return ExpressProbeOutcome(verifiedModelId = modelId)
                        }
                        val lower = body.lowercase()
                        if (resp.code == 401 ||
                            lower.contains("api_key_invalid") ||
                            lower.contains("api key not valid")
                        ) {
                            return ExpressProbeOutcome(
                                verifiedModelId = null,
                                isKeyRejected = true,
                                errorMessage = "HTTP ${resp.code}: ${body.take(150)}"
                            )
                        }
                        if (resp.code == 403) {
                            saw403 = true
                            lastErr = "HTTP 403: ${body.take(150)}"
                            return@use
                        }
                        if (resp.code == 429 || lower.contains("resource_exhausted")) {
                            lastErr = "HTTP ${resp.code}: ${body.take(150)}"
                            return ExpressProbeOutcome(
                                verifiedModelId = null,
                                isKeyRejected = false,
                                errorMessage = lastErr
                            )
                        }
                        if (resp.code == 404) {
                            lastErr = "HTTP 404 ($modelId)"
                            return@use
                        }
                        lastErr = "HTTP ${resp.code}: ${body.take(150)}"
                    }
                } catch (t: Throwable) {
                    lastErr = t.message.orEmpty()
                }
            }
            return ExpressProbeOutcome(
                verifiedModelId = null,
                isKeyRejected = saw403,
                errorMessage = lastErr
            )
        }

        internal fun parseGeminiModelsJson(rawJson: String, outIds: MutableList<String>) {
            val root = runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return
            val arr = (root["models"] as? JsonArray)
                ?: (root["publisherModels"] as? JsonArray)
                ?: return
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (name.isBlank()) continue
                val methods = (obj["supportedGenerationMethods"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase() }
                    .orEmpty()
                val supportsGen = methods.isEmpty() || methods.contains("generatecontent")
                val supportsBidi = methods.contains("bidigeneratecontent")
                if (!supportsGen && !supportsBidi) {
                    continue
                }
                val clean = name.removePrefix("models/").substringAfterLast("/models/").trim()
                if (clean.isNotBlank() && isUsableDirectKeyGeminiModel(clean)) {
                    discoveredModelMethods[clean] = GeminiModelMethods(
                        supportsGenerate = supportsGen,
                        supportsBidi = supportsBidi
                    )
                    outIds.add(clean)
                }
            }
        }

        private val GEMINI_REST_TOOLS_SCHEMA: JsonArray by lazy {
            buildJsonArray {
                add(
                    buildJsonObject {
                        put(
                            "functionDeclarations",
                            buildJsonArray {
                                // 1. execute_actions
                                add(
                                    buildJsonObject {
                                        put("name", "execute_actions")
                                        put("description", "Execute 1-8 sequential Android UI actions. On Turn 1 include ordered milestones (2-12 steps) + successCriteria. Always verify lastStepVerified on Step 2+.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("thought", buildJsonObject { put("type", "STRING") })
                                                        put("lastStepVerified", buildJsonObject { put("type", "BOOLEAN") })
                                                        put("verificationNote", buildJsonObject { put("type", "STRING") })
                                                        put("spokenHindi", buildJsonObject { put("type", "STRING") })
                                                        put(
                                                            "actions",
                                                            buildJsonObject {
                                                                put("type", "ARRAY")
                                                                put(
                                                                    "items",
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
                                                                                put("elementId", buildJsonObject { put("type", "INTEGER") })
                                                                                put("text", buildJsonObject { put("type", "STRING") })
                                                                                put("pressEnter", buildJsonObject { put("type", "BOOLEAN") })
                                                                                put("direction", buildJsonObject { put("type", "STRING") })
                                                                                put("scrollSteps", buildJsonObject { put("type", "INTEGER") })
                                                                                put("x", buildJsonObject { put("type", "INTEGER") })
                                                                                put("y", buildJsonObject { put("type", "INTEGER") })
                                                                                put("waitSeconds", buildJsonObject { put("type", "INTEGER") })
                                                                                put("waitUntilText", buildJsonObject { put("type", "STRING") })
                                                                                put("appNameOrPackage", buildJsonObject { put("type", "STRING") })
                                                                                put("url", buildJsonObject { put("type", "STRING") })
                                                                                put("targetLabel", buildJsonObject { put("type", "STRING") })
                                                                                put("targetViewIdName", buildJsonObject { put("type", "STRING") })
                                                                                put("activityName", buildJsonObject { put("type", "STRING") })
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
                                                                put("type", "ARRAY")
                                                                put("items", buildJsonObject { put("type", "STRING") })
                                                            }
                                                        )
                                                        put(
                                                            "addMilestones",
                                                            buildJsonObject {
                                                                put("type", "ARRAY")
                                                                put("items", buildJsonObject { put("type", "STRING") })
                                                            }
                                                        )
                                                        put(
                                                            "removeMilestoneIndices",
                                                            buildJsonObject {
                                                                put("type", "ARRAY")
                                                                put("items", buildJsonObject { put("type", "INTEGER") })
                                                            }
                                                        )
                                                        put("planChangeReason", buildJsonObject { put("type", "STRING") })
                                                        put(
                                                            "updatedMilestones",
                                                            buildJsonObject {
                                                                put("type", "ARRAY")
                                                                put("items", buildJsonObject { put("type", "STRING") })
                                                            }
                                                        )
                                                        put("successCriteria", buildJsonObject { put("type", "STRING") })
                                                        put("completedMilestoneIndex", buildJsonObject { put("type", "INTEGER") })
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
                                // 2. wait_and_watch
                                add(
                                    buildJsonObject {
                                        put("name", "wait_and_watch")
                                        put("description", "Smart wait (1-600s) for downloads/installs/loading with zero extra AI calls and early wake when waitUntilText appears.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("waitSeconds", buildJsonObject { put("type", "INTEGER") })
                                                        put("waitUntilText", buildJsonObject { put("type", "STRING") })
                                                        put("reasonHindi", buildJsonObject { put("type", "STRING") })
                                                        put("thought", buildJsonObject { put("type", "STRING") })
                                                        put("completedMilestoneIndex", buildJsonObject { put("type", "INTEGER") })
                                                        put(
                                                            "addMilestones",
                                                            buildJsonObject {
                                                                put("type", "ARRAY")
                                                                put("items", buildJsonObject { put("type", "STRING") })
                                                            }
                                                        )
                                                        put(
                                                            "removeMilestoneIndices",
                                                            buildJsonObject {
                                                                put("type", "ARRAY")
                                                                put("items", buildJsonObject { put("type", "INTEGER") })
                                                            }
                                                        )
                                                        put("planChangeReason", buildJsonObject { put("type", "STRING") })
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
                                // 3. request_upfront_inputs
                                add(
                                    buildJsonObject {
                                        put("name", "request_upfront_inputs")
                                        put("description", "Turn 1 ONLY: ask for missing personal info not in USER_COMMAND or SAVED_USER_FIELDS before starting.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("reasonHindi", buildJsonObject { put("type", "STRING") })
                                                        put(
                                                            "fields",
                                                            buildJsonObject {
                                                                put("type", "ARRAY")
                                                                put(
                                                                    "items",
                                                                    buildJsonObject {
                                                                        put("type", "OBJECT")
                                                                        put(
                                                                            "properties",
                                                                            buildJsonObject {
                                                                                put("key", buildJsonObject { put("type", "STRING") })
                                                                                put("labelHindi", buildJsonObject { put("type", "STRING") })
                                                                                put("placeholder", buildJsonObject { put("type", "STRING") })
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
                                // 4. finish_task
                                add(
                                    buildJsonObject {
                                        put("name", "finish_task")
                                        put("description", "Call ONLY when LIVE_SCREEN_UI visibly proves ORIGINAL_USER_GOAL and ALL milestones are 100% done.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("thought", buildJsonObject { put("type", "STRING") })
                                                        put("verificationEvidence", buildJsonObject { put("type", "STRING") })
                                                        put("completedGoalCheck", buildJsonObject { put("type", "STRING") })
                                                        put("completedMilestoneIndex", buildJsonObject { put("type", "INTEGER") })
                                                        put("summaryHindi", buildJsonObject { put("type", "STRING") })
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
                                // 5. pause_for_user
                                add(
                                    buildJsonObject {
                                        put("name", "pause_for_user")
                                        put("description", "ONLY for biometric lock, visual CAPTCHA, or final UPI PIN payment.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("thought", buildJsonObject { put("type", "STRING") })
                                                        put("pauseReasonHindi", buildJsonObject { put("type", "STRING") })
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
                                // 6. chat_reply
                                add(
                                    buildJsonObject {
                                        put("name", "chat_reply")
                                        put("description", "Turn 1 ONLY: friendly Devanagari Hindi reply when NO phone action is needed.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("replyHindi", buildJsonObject { put("type", "STRING") })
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
                )
            }
        }
    }
}
