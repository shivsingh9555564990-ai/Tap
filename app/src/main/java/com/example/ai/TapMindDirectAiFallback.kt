package com.example.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class GroqFetchModelsResult(
    val models: List<String>,
    val activeKeyIndex: Int,
    val latencyMs: Long
)

/**
 * Unified 100% Groq REST Runner (Zero Gemini, Zero WebSocket!):
 * - **Live Model Discovery**: `GET https://api.groq.com/openai/v1/models`
 * - **Chat / Tools / Intent Routing**: `POST https://api.groq.com/openai/v1/chat/completions`
 *   using STRICTLY the user's selected Groq model (`AiProviderConfigStore.resolveEndpoint().selectedModel`).
 * - **Smart Notes PDF Audio Analysis**:
 *   1) `POST https://api.groq.com/openai/v1/audio/transcriptions` (Groq Whisper `whisper-large-v3-turbo` / `whisper-large-v3`)
 *   2) `POST https://api.groq.com/openai/v1/chat/completions` with the user's selected Groq model to craft structured Notes JSON!
 */
object TapMindDirectAiFallback {
    private const val TAG = "TapMindGroqRunner"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val THINK_TAG_REGEX = Regex("<think>[\\s\\S]*?</think>\\s*", RegexOption.IGNORE_CASE)

    internal val restHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(50, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    internal val pdfRestHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(3, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .callTimeout(240, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun isFirebaseReady(@Suppress("UNUSED_PARAMETER") context: Context? = null): Boolean = false

    fun hasUserDirectApiKey(): Boolean =
        AiProviderConfigStore.current().groqProfile.orderedKeysForFailover().isNotEmpty()

    fun shouldPreferDirectUserKey(@Suppress("UNUSED_PARAMETER") context: Context? = null): Boolean = true

    fun missingSetupGuidanceHindi(): String =
        "🔑 Groq API Key सेव नहीं है। Settings (⚙️) में अपनी Groq Key (gsk_...) डालें — TapMind तुरंत चलेगा!"

    internal fun buildChatCompletionsUrl(): String = "${AiProviderConfig.GROQ_BASE_URL}/chat/completions"

    internal fun buildModelsUrl(): String = "${AiProviderConfig.GROQ_BASE_URL}/models"

    internal fun buildAudioTranscriptionsUrl(): String = "${AiProviderConfig.GROQ_BASE_URL}/audio/transcriptions"

    internal fun stripReasoningThinkTags(raw: String): String =
        THINK_TAG_REGEX.replace(raw, "").trim()

    private val pureJson = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile
    private var cachedLiveWhisperModels: List<String> = emptyList()

    internal fun parseAllActiveGroqModelIds(rawJson: String): List<String> {
        val root = runCatching { pureJson.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
        val data = root["data"] as? JsonArray ?: return emptyList()
        val rawIds = mutableListOf<String>()
        for (el in data) {
            val item = el as? JsonObject ?: continue
            val active = (item["active"] as? JsonPrimitive)?.booleanOrNull ?: true
            if (!active) continue
            val id = (item["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (id.isNotBlank()) rawIds.add(id)
        }
        return rawIds.distinct()
    }

    internal fun parseGroqModelsResponse(rawJson: String): List<String> {
        val allIds = parseAllActiveGroqModelIds(rawJson)
        val whisperIds = allIds.filter { it.contains("whisper", ignoreCase = true) }.sorted()
        if (whisperIds.isNotEmpty()) {
            cachedLiveWhisperModels = whisperIds
        }
        return SuperAvonAiClient.rankModels(allIds)
    }

    internal fun isModelUnavailableError(httpErr: GroqHttpException): Boolean {
        if (httpErr.statusCode == 404) return true
        val combined = "${httpErr.message} ${httpErr.rawBody}".lowercase()
        return combined.contains("model_not_found") ||
            combined.contains("model_decommissioned") ||
            combined.contains("does not exist or you do not have access") ||
            combined.contains("has been decommissioned")
    }

    /**
     * When Groq returns HTTP 404 / model_not_found for a stale saved model ID, fetches the key's
     * live available models from `GET /openai/v1/models`, selects a live working model, persists it,
     * and returns the replacement model ID for immediate transparent retry.
     */
    suspend fun recoverLiveModelAfterModelNotFound(
        apiKey: String,
        failedModelId: String
    ): String? = withContext(Dispatchers.IO) {
        val fetched = fetchGroqModels(listOf(apiKey), 0).getOrNull() ?: return@withContext null
        val replacement = fetched.models.firstOrNull { !it.equals(failedModelId, ignoreCase = true) }
            ?: fetched.models.firstOrNull()
            ?: return@withContext null
        AiProviderConfigStore.updateInMemoryOnly(
            fetchedModels = fetched.models,
            selectedModel = replacement
        )
        Log.w(TAG, "Recovered from unavailable Groq model '$failedModelId' -> live model '$replacement'")
        replacement
    }

    /**
     * Resolves the user's selected live Groq model. If none is selected yet (or the cached live list
     * shows the saved model is no longer available), fetches live available models directly from
     * `GET /openai/v1/models` with the active API key and picks an available live model.
     */
    suspend fun resolveActiveGroqModelOrFetchLive(): String = withContext(Dispatchers.IO) {
        val currentCfg = AiProviderConfigStore.current()
        val endpoint = AiProviderConfigStore.resolveEndpoint(currentCfg)
        val cached = currentCfg.groqProfile.cachedFetchedModels
        if (endpoint.selectedModel.isNotBlank() &&
            (cached.isEmpty() || cached.contains(endpoint.selectedModel))
        ) {
            return@withContext endpoint.selectedModel
        }
        if (cached.isNotEmpty()) {
            val firstCachedLive = cached.first()
            AiProviderConfigStore.updateInMemoryOnly(
                fetchedModels = cached,
                selectedModel = firstCachedLive
            )
            return@withContext firstCachedLive
        }
        if (endpoint.apiKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }
        val fetched = fetchGroqModels(
            apiKeys = endpoint.apiKeys,
            selectedKeyIndex = endpoint.selectedKeyIndex
        ).getOrElse { err ->
            throw IllegalStateException(
                "Groq live models fetch failed: ${err.message ?: "Check Groq API key in Settings (⚙️)"}",
                err
            )
        }
        val firstLive = fetched.models.firstOrNull()
            ?: throw IllegalStateException("No live chat models available on this Groq API key.")
        AiProviderConfigStore.updateInMemoryOnly(
            fetchedModels = fetched.models,
            selectedModel = firstLive,
            selectedKeyIndex = fetched.activeKeyIndex
        )
        return@withContext firstLive
    }

    /**
     * Fetches live available Groq models from `GET /openai/v1/models` with multi-key failover.
     */
    suspend fun fetchGroqModels(
        apiKeys: List<String>,
        selectedKeyIndex: Int = 0
    ): Result<GroqFetchModelsResult> = withContext(Dispatchers.IO) {
        val cleaned = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
        if (cleaned.isEmpty()) {
            return@withContext Result.failure(IllegalStateException(missingSetupGuidanceHindi()))
        }
        val safeIdx = selectedKeyIndex.coerceIn(0, cleaned.lastIndex)
        val ordered = buildList {
            add(safeIdx to cleaned[safeIdx])
            cleaned.forEachIndexed { idx, k -> if (idx != safeIdx) add(idx to k) }
        }
        var lastErr: Throwable? = null
        for ((slotIdx, key) in ordered) {
            currentCoroutineContext().ensureActive()
            val t0 = System.currentTimeMillis()
            try {
                val req = Request.Builder()
                    .url(buildModelsUrl())
                    .header("Authorization", "Bearer $key")
                    .header("Accept", "application/json")
                    .get()
                    .build()

                restHttpClient.newCall(req).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractGroqErrorMessage(rawBody)
                        throw IOException("HTTP ${resp.code}: ${errMsg.ifBlank { rawBody.take(160) }}")
                    }
                    val models = parseGroqModelsResponse(rawBody)
                    if (models.isEmpty()) {
                        throw IOException("No chat models returned from Groq /models")
                    }
                    val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    return@withContext Result.success(
                        GroqFetchModelsResult(
                            models = models,
                            activeKeyIndex = slotIdx,
                            latencyMs = latency
                        )
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "Groq /models fetch failed on key#${slotIdx + 1}: ${t.message}")
            }
        }
        Result.failure(lastErr ?: IOException("Failed to fetch Groq models"))
    }

    internal fun extractGroqErrorMessage(rawBody: String): String {
        return runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")
    }

    internal fun executeGroqChatCompletion(
        client: OkHttpClient,
        apiKey: String,
        requestBodyJson: String
    ): JSONObject {
        val req = Request.Builder()
            .url(buildChatCompletionsUrl())
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Content-Type", "application/json")
            .post(requestBodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(req).execute().use { resp ->
            val rawBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = extractGroqErrorMessage(rawBody)
                throw GroqHttpException(
                    statusCode = resp.code,
                    rawBody = rawBody,
                    message = "HTTP ${resp.code}${if (errMsg.isNotBlank()) ": ${errMsg.take(220)}" else ": ${rawBody.take(180)}"}"
                )
            }
            return JSONObject(rawBody)
        }
    }

    class GroqHttpException(
        val statusCode: Int,
        val rawBody: String,
        message: String
    ) : IOException(message)

    internal data class ParsedGroqChoice(
        val text: String,
        val toolCalls: List<JSONObject>,
        val rawAssistantMessage: JSONObject?
    )

    internal fun parseGroqChatResponse(root: JSONObject): ParsedGroqChoice {
        val choices = root.optJSONArray("choices")
        val firstChoice = choices?.optJSONObject(0)
        val message = firstChoice?.optJSONObject("message")
        val rawContent = if (message != null && !message.isNull("content")) {
            message.optString("content").orEmpty()
        } else {
            ""
        }
        val cleanText = stripReasoningThinkTags(rawContent)
        val calls = mutableListOf<JSONObject>()
        val tcArr = message?.optJSONArray("tool_calls")
        if (tcArr != null) {
            for (i in 0 until tcArr.length()) {
                val tc = tcArr.optJSONObject(i) ?: continue
                calls.add(tc)
            }
        }
        return ParsedGroqChoice(
            text = cleanText,
            toolCalls = calls,
            rawAssistantMessage = message
        )
    }

    /**
     * Generates a complete non-streaming text response strictly via Groq `/chat/completions`
     * using the user's selected Groq model (`endpoint.selectedModel`).
     */
    suspend fun generateTextWithUserKey(
        systemPrompt: String,
        userPrompt: String,
        enableGoogleSearch: Boolean = true,
        temperature: Double = 0.35
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val groqKeys = AiProviderConfigStore.current().groqProfile.orderedKeysForFailover()
        if (groqKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }

        var modelId = resolveActiveGroqModelOrFetchLive()
        var recoveredUnavailableModel = false
        val toolsArray = if (enableGoogleSearch) {
            JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
                            .put(
                                "description",
                                "Search live Google News & Web for current facts, schedules, scores, news, weather, or prices."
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
        } else null

        var lastError: Throwable? = null
        for (key in groqKeys) {
            currentCoroutineContext().ensureActive()
            try {
                val messages = JSONArray().apply {
                    if (systemPrompt.isNotBlank()) {
                        put(JSONObject().put("role", "system").put("content", systemPrompt))
                    }
                    put(JSONObject().put("role", "user").put("content", userPrompt))
                }

                var allowTools = toolsArray != null
                for (round in 0..3) {
                    val bodyObj = JSONObject().apply {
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
                        executeGroqChatCompletion(
                            client = restHttpClient,
                            apiKey = key,
                            requestBodyJson = bodyObj.toString()
                        )
                    } catch (httpErr: GroqHttpException) {
                        if (isModelUnavailableError(httpErr) && !recoveredUnavailableModel) {
                            val replacement = recoverLiveModelAfterModelNotFound(key, modelId)
                            if (!replacement.isNullOrBlank()) {
                                modelId = replacement
                                recoveredUnavailableModel = true
                                continue
                            }
                        }
                        if (httpErr.statusCode == 400 && allowTools &&
                            (httpErr.rawBody.contains("tool", ignoreCase = true) ||
                                httpErr.rawBody.contains("function", ignoreCase = true))
                        ) {
                            allowTools = false
                            continue
                        }
                        throw httpErr
                    }

                    val parsed = parseGroqChatResponse(respJson)
                    if (parsed.toolCalls.isNotEmpty() && round < 2) {
                        if (parsed.rawAssistantMessage != null) {
                            messages.put(parsed.rawAssistantMessage)
                        }
                        for (tc in parsed.toolCalls) {
                            val callId = tc.optString("id").ifBlank { "call_$round" }
                            val fnObj = tc.optJSONObject("function")
                            val fnName = fnObj?.optString("name").orEmpty()
                            val argsObj = runCatching {
                                JSONObject(fnObj?.optString("arguments").orEmpty().ifBlank { "{}" })
                            }.getOrDefault(JSONObject())

                            val toolContent = if (fnName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                fnName == "google_search"
                            ) {
                                val query = argsObj.optString("query").trim().ifBlank { userPrompt }
                                val searchRes = withTimeoutOrNull(9_500L) {
                                    TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                                } ?: LiveGoogleSearchResult(
                                    query = query,
                                    summaryText = "Live search timed out; answer clearly with available facts.",
                                    succeeded = false,
                                    groundedViaWeb = false
                                )
                                allowTools = false
                                JSONObject()
                                    .put("status", if (searchRes.succeeded) "ok" else "error")
                                    .put("query", query)
                                    .put("results", searchRes.toToolPayloadText(maxChars = 2400))
                                    .toString()
                            } else {
                                JSONObject().put("status", "unsupported_tool").toString()
                            }

                            messages.put(
                                JSONObject()
                                    .put("role", "tool")
                                    .put("tool_call_id", callId)
                                    .put("content", toolContent)
                            )
                        }
                        continue
                    }

                    if (parsed.text.isNotBlank()) {
                        return@withContext parsed.text to "Groq ⚡ ${AiProviderConfig.shortModelDisplayName(modelId)}"
                    }
                    throw IOException("Empty response from Groq ($modelId)")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "Groq ($modelId) text failed: ${t.message}")
            }
        }
        throw lastError ?: IOException("Groq ($modelId) request failed")
    }

    private fun extensionForAudioMime(mimeType: String): String = when {
        mimeType.contains("mp3", ignoreCase = true) || mimeType.contains("mpeg", ignoreCase = true) -> "mp3"
        mimeType.contains("wav", ignoreCase = true) -> "wav"
        mimeType.contains("ogg", ignoreCase = true) -> "ogg"
        mimeType.contains("webm", ignoreCase = true) -> "webm"
        mimeType.contains("flac", ignoreCase = true) -> "flac"
        else -> "m4a"
    }

    private fun fetchLiveWhisperModelsSync(apiKey: String): List<String> {
        if (cachedLiveWhisperModels.isNotEmpty()) return cachedLiveWhisperModels
        val req = Request.Builder()
            .url(buildModelsUrl())
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Accept", "application/json")
            .get()
            .build()
        restHttpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw GroqHttpException(
                    statusCode = resp.code,
                    rawBody = raw,
                    message = "HTTP ${resp.code}: ${extractGroqErrorMessage(raw).ifBlank { raw.take(160) }}"
                )
            }
            val allIds = parseAllActiveGroqModelIds(raw)
            val whisperIds = allIds.filter { it.contains("whisper", ignoreCase = true) }
                .sortedWith(compareByDescending<String> { it.contains("turbo", ignoreCase = true) }.thenBy { it })
            cachedLiveWhisperModels = whisperIds
            return whisperIds
        }
    }

    private fun transcribeAudioFileWithGroqWhisper(
        apiKey: String,
        audioFile: File,
        mimeType: String
    ): String {
        val ext = audioFile.extension.lowercase().ifBlank { extensionForAudioMime(mimeType) }
        val audioMediaType = mimeType.ifBlank { "audio/mp4" }.toMediaType()
        val whisperModels = fetchLiveWhisperModelsSync(apiKey)
        if (whisperModels.isEmpty()) {
            throw IOException("No live Whisper transcription model available on this Groq API key.")
        }
        var lastErr: Throwable? = null
        for (whisperModel in whisperModels) {
            try {
                // Stream directly from disk via File.asRequestBody — zero OOM even for huge recordings!
                val multipart = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file",
                        "lecture_chunk.$ext",
                        audioFile.asRequestBody(audioMediaType)
                    )
                    .addFormDataPart("model", whisperModel)
                    .addFormDataPart("response_format", "text")
                    .addFormDataPart("temperature", "0")
                    .build()

                val req = Request.Builder()
                    .url(buildAudioTranscriptionsUrl())
                    .header("Authorization", "Bearer ${apiKey.trim()}")
                    .post(multipart)
                    .build()

                pdfRestHttpClient.newCall(req).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty().trim()
                    if (!resp.isSuccessful) {
                        val errMsg = extractGroqErrorMessage(rawBody)
                        throw GroqHttpException(
                            statusCode = resp.code,
                            rawBody = rawBody,
                            message = "Whisper HTTP ${resp.code}: ${errMsg.ifBlank { rawBody.take(180) }}"
                        )
                    }
                    return rawBody
                }
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "Groq Whisper ($whisperModel) failed: ${t.message}")
                if (t is GroqHttpException && (t.statusCode == 401 || t.statusCode == 403 || t.statusCode == 413)) {
                    throw t
                }
            }
        }
        throw lastErr ?: IOException("Groq Whisper transcription failed")
    }

    /**
     * Transcribes a single audio chunk file directly from disk (zero RAM buffering) via Groq Whisper,
     * with automatic multi-key failover and rate-limit (HTTP 429) exponential backoff.
     */
    suspend fun transcribeAudioFileWithUserKey(
        audioFile: File,
        mimeType: String
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val groqKeys = AiProviderConfigStore.current().groqProfile.orderedKeysForFailover()
        if (groqKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }

        var lastErr: Throwable? = null
        for (attempt in 0..2) {
            for (key in groqKeys) {
                currentCoroutineContext().ensureActive()
                try {
                    val transcript = transcribeAudioFileWithGroqWhisper(
                        apiKey = key,
                        audioFile = audioFile,
                        mimeType = mimeType
                    )
                    return@withContext transcript to "Groq Whisper"
                } catch (ce: CancellationException) {
                    throw ce
                } catch (httpErr: GroqHttpException) {
                    lastErr = httpErr
                    if (httpErr.statusCode == 429) {
                        val waitMs = (2_000L * (attempt + 1)).coerceAtMost(8_000L)
                        Log.w(TAG, "Groq Whisper 429 rate-limit; backing off ${waitMs}ms")
                        delay(waitMs)
                    } else if (httpErr.statusCode == 413) {
                        throw httpErr
                    }
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Groq Whisper chunk error (attempt ${attempt + 1}): ${t.message}")
                }
            }
            if (attempt < 2) delay(1_200L * (attempt + 1))
        }
        throw lastErr ?: IOException("Groq Whisper transcription failed")
    }

    /**
     * Synthesizes a structured study-notes JSON chunk via the user's selected Groq chat model,
     * with automatic 404 live-model recovery, HTTP 429 TPM/RPM backoff, and multi-key failover.
     */
    suspend fun synthesizeNotesChunkWithUserKey(
        systemPrompt: String,
        userContent: String
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val groqKeys = AiProviderConfigStore.current().groqProfile.orderedKeysForFailover()
        if (groqKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }

        var selectedChatModel = resolveActiveGroqModelOrFetchLive()
        var recoveredUnavailableModel = false
        var lastErr: Throwable? = null

        for (attempt in 0..2) {
            for (key in groqKeys) {
                currentCoroutineContext().ensureActive()
                try {
                    val synthesisMessages = JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", userContent))

                    val bodyObj = JSONObject()
                        .put("model", selectedChatModel)
                        .put("messages", synthesisMessages)
                        .put("temperature", 0.25)
                        .put("stream", false)

                    val respJson = try {
                        executeGroqChatCompletion(
                            client = pdfRestHttpClient,
                            apiKey = key,
                            requestBodyJson = bodyObj.toString()
                        )
                    } catch (httpErr: GroqHttpException) {
                        if (isModelUnavailableError(httpErr) && !recoveredUnavailableModel) {
                            val replacement = recoverLiveModelAfterModelNotFound(key, selectedChatModel)
                            if (!replacement.isNullOrBlank()) {
                                selectedChatModel = replacement
                                recoveredUnavailableModel = true
                                val retryBody = JSONObject()
                                    .put("model", selectedChatModel)
                                    .put("messages", synthesisMessages)
                                    .put("temperature", 0.25)
                                    .put("stream", false)
                                executeGroqChatCompletion(
                                    client = pdfRestHttpClient,
                                    apiKey = key,
                                    requestBodyJson = retryBody.toString()
                                )
                            } else {
                                throw httpErr
                            }
                        } else {
                            throw httpErr
                        }
                    }

                    val parsed = parseGroqChatResponse(respJson)
                    if (parsed.text.isNotBlank()) {
                        return@withContext parsed.text to "Groq Whisper + ${AiProviderConfig.shortModelDisplayName(selectedChatModel)}"
                    }
                    throw IOException("Empty Notes PDF response from Groq ($selectedChatModel)")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (httpErr: GroqHttpException) {
                    lastErr = httpErr
                    Log.w(TAG, "Groq Notes synthesis HTTP ${httpErr.statusCode} ($selectedChatModel): ${httpErr.message}")
                    if (httpErr.statusCode == 429) {
                        val waitMs = (3_000L * (attempt + 1)).coerceAtMost(10_000L)
                        delay(waitMs)
                    } else if (httpErr.statusCode == 413) {
                        // Signal caller immediately so it can subdivide this transcript chunk smaller!
                        throw httpErr
                    }
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Groq Notes synthesis warning ($selectedChatModel): ${t.message}")
                }
            }
            if (attempt < 2) delay(1_500L * (attempt + 1))
        }
        throw lastErr ?: IOException("Notes synthesis failed on Groq ($selectedChatModel)")
    }

    /**
     * Backward-compatible in-memory audio helper (writes to a temporary file and delegates to
     * the streaming Whisper + Notes pipeline).
     */
    suspend fun analyzeAudioWithUserKey(
        audioBytes: ByteArray,
        mimeType: String,
        prompt: String
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val ext = extensionForAudioMime(mimeType)
        val tmpFile = File.createTempFile("tapmind_audio_", ".$ext")
        try {
            tmpFile.writeBytes(audioBytes)
            val (transcript, _) = transcribeAudioFileWithUserKey(tmpFile, mimeType)
            synthesizeNotesChunkWithUserKey(
                systemPrompt = prompt,
                userContent = "FULL VERBATIM AUDIO TRANSCRIPT:\n\n$transcript\n\nReturn ONLY the valid JSON object with complete, high-value notes."
            )
        } finally {
            runCatching { tmpFile.delete() }
        }
    }
}
