package com.example.ai

import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import android.util.Base64
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

object SuperAvonAiClient {
    private const val TAG = "SuperAvonAiClient"

    const val BASE_URL = AiProviderConfig.DEFAULT_CUSTOM_BASE_URL
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private const val PRIMARY_FIREBASE_GEMINI_MODEL = "gemini-4-hydrogen"
    private const val FALLBACK_FIREBASE_GEMINI_MODEL = "gemini-3.5-flash-lite"
    private val firebaseFreeTierModels = listOf(
        PRIMARY_FIREBASE_GEMINI_MODEL,
        FALLBACK_FIREBASE_GEMINI_MODEL,
        "gemini-3.8-flash"
    )

    private val defaultOpenAiFallbackModels = listOf(
        "gemini-3.7-flash",
        "gemini-2.5-flash",
        "llama-4-maverick-17b-128e-instruct",
        "llama-3.3-70b-versatile",
        "gpt-4o-mini",
        "gpt-4o"
    )

    @Volatile
    private var activeBestModel: String = "gemini-3.7-flash"

    @Volatile
    private var cachedEndpointKey: String = ""

    @Volatile
    private var cachedRankedModels: List<String> = emptyList()

    @Volatile
    private var lastModelsFetchMs: Long = 0L

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(40, TimeUnit.SECONDS)
            .readTimeout(65, TimeUnit.SECONDS)
            .writeTimeout(35, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val preferredModelKeywords = listOf(
        "gemini-3.7-flash",
        "3.7-flash",
        "3.7",
        "gemini-4-hydrogen",
        "gemini-3.8-flash",
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-2.5-pro",
        "gemini-2.5",
        "gpt-4o",
        "gpt-4.1",
        "llama-4-maverick",
        "llama-4-scout",
        "llama-3.3-70b",
        "claude-3.7",
        "claude-3.5",
        "qwen3",
        "qwen-2.5",
        "qwen",
        "deepseek-r1",
        "deepseek-v3",
        "deepseek",
        "gpt-4",
        "gemini",
        "claude",
        "llama-3.1-70b",
        "llama",
        "mistral"
    )

    private val excludedModelKeywords = listOf(
        "embed",
        "whisper",
        "tts",
        "guard",
        "prompt-guard",
        "safeguard",
        "playai",
        "orpheus",
        "dall-e",
        "moderation",
        "audio",
        "imagen",
        "rerank",
        "flux",
        "sdxl",
        "video",
        "distil",
        "1b",
        "3b"
    )

    fun invalidateModelCache() {
        cachedEndpointKey = ""
        cachedRankedModels = emptyList()
        lastModelsFetchMs = 0L
        GroqLivePipeEngine.invalidateModelCache()
        GeminiDirectKeyLiveEngine.invalidateCache()
        val ep = AiProviderConfigStore.resolveEndpoint()
        activeBestModel = when {
            ep.useGeminiDirectApiKey -> ep.selectedModel
                .takeIf { it.isNotBlank() && GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
                ?: "gemini-2.5-flash"
            ep.useGeminiLiveWebSocket -> ep.selectedModel
                .takeIf { it.isNotBlank() && GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
                ?: GeminiLiveWebSocketEngine.PRIMARY_LIVE_MODEL
            ep.useFirebaseFreeTier -> "Gemini Free"
            ep.useGroqLivePipe -> ep.selectedModel.takeIf { it.isNotBlank() && it != "qwen/qwen3.8-27b" } ?: ep.providerLabel
            else -> ep.selectedModel.ifBlank { ep.providerLabel }
        }
    }

    suspend fun discoverAndSelectBestModel(forceRefresh: Boolean = false): String = withContext(Dispatchers.IO) {
        val config = AiProviderConfigStore.current()
        val endpoint = AiProviderConfigStore.resolveEndpoint(config)

        if (endpoint.useGeminiDirectApiKey) {
            cachedEndpointKey = "GEMINI_DIRECT_API|${endpoint.selectedKeyIndex}"
            val liveGeminiModels = runCatching {
                GeminiDirectKeyLiveEngine.fetchLiveGeminiModels(
                    apiKeys = endpoint.apiKeys,
                    selectedKeyIndex = endpoint.selectedKeyIndex,
                    forceRefresh = forceRefresh
                ).models
            }.getOrElse {
                config.geminiProfile.cachedFetchedModels
            }.filter { GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
            cachedRankedModels = liveGeminiModels
            val chosen = endpoint.selectedModel
                .takeIf { it.isNotBlank() && GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
                ?: liveGeminiModels.firstOrNull()
                ?: "gemini-2.5-flash"
            activeBestModel = chosen
            return@withContext chosen
        }

        if (endpoint.useGeminiLiveWebSocket) {
            cachedEndpointKey = "GEMINI_LIVE_WS"
            val freeLiveWsModels = listOf(
                GeminiLiveWebSocketEngine.PRIMARY_LIVE_MODEL,
                GeminiLiveWebSocketEngine.FALLBACK_LIVE_MODEL,
                GeminiLiveWebSocketEngine.SECONDARY_FALLBACK_LIVE_MODEL
            ).filter { GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
            cachedRankedModels = freeLiveWsModels
            val chosen = endpoint.selectedModel
                .takeIf { it.isNotBlank() && GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
                ?: GeminiLiveWebSocketEngine.PRIMARY_LIVE_MODEL
            activeBestModel = chosen
            return@withContext chosen
        }

        if (endpoint.useGroqLivePipe) {
            cachedEndpointKey = "GROQ_LIVE_PIPE|${endpoint.selectedKeyIndex}"
            val liveGroqModels = runCatching {
                GroqLivePipeEngine.fetchLiveGroqModelsAcrossKeys(
                    apiKeys = endpoint.apiKeys,
                    selectedKeyIndex = endpoint.selectedKeyIndex,
                    forceRefresh = forceRefresh
                ).models
            }.getOrElse {
                config.groqProfile.cachedFetchedModels.filter { it != "qwen/qwen3.8-27b" }
            }
            cachedRankedModels = liveGroqModels
            val chosen = endpoint.selectedModel
                .takeIf { it.isNotBlank() && it != "qwen/qwen3.8-27b" && (liveGroqModels.isEmpty() || liveGroqModels.contains(it)) }
                ?: liveGroqModels.firstOrNull()
                ?: ""
            activeBestModel = chosen
            return@withContext chosen
        }

        if (endpoint.useFirebaseFreeTier) {
            cachedEndpointKey = "FIREBASE_FREE_TIER"
            cachedRankedModels = firebaseFreeTierModels
            val chosen = endpoint.selectedModel
                .takeIf { it.isNotBlank() && GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
                ?: "Gemini Free"
            activeBestModel = chosen
            return@withContext chosen
        }

        val epKey = "${endpoint.baseUrl}|${endpoint.apiKey.take(10)}"
        val now = System.currentTimeMillis()
        if (!forceRefresh && epKey == cachedEndpointKey && cachedRankedModels.isNotEmpty() && (now - lastModelsFetchMs) < 5 * 60_000L) {
            return@withContext endpoint.selectedModel.ifBlank { activeBestModel }
        }

        val fetchedResult = fetchAvailableModelsForConfig(config)
        val ranked = fetchedResult.getOrDefault(emptyList())
        if (ranked.isNotEmpty()) {
            cachedEndpointKey = epKey
            cachedRankedModels = ranked
            activeBestModel = endpoint.selectedModel.ifBlank { ranked.first() }
            lastModelsFetchMs = now
        } else {
            activeBestModel = endpoint.selectedModel.ifBlank {
                cachedRankedModels.firstOrNull() ?: defaultOpenAiFallbackModels.first()
            }
        }
        activeBestModel
    }

    /**
     * Fetches real-time available models for the configured provider root using its stored API keys
     * with automatic multi-key failover (zero hardcoded fake lists returned on live fetch).
     */
    suspend fun fetchAvailableModelsForConfig(config: AiProviderConfig): Result<List<String>> = withContext(Dispatchers.IO) {
        val endpoint = AiProviderConfigStore.resolveEndpoint(config)
        if (endpoint.useGeminiDirectApiKey) {
            return@withContext runCatching {
                GeminiDirectKeyLiveEngine.fetchLiveGeminiModels(
                    apiKeys = endpoint.apiKeys,
                    selectedKeyIndex = endpoint.selectedKeyIndex,
                    forceRefresh = true
                ).models.filter { GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
            }
        }
        if (endpoint.useGeminiLiveWebSocket) {
            return@withContext Result.success(
                listOf(
                    GeminiLiveWebSocketEngine.PRIMARY_LIVE_MODEL,
                    GeminiLiveWebSocketEngine.FALLBACK_LIVE_MODEL,
                    GeminiLiveWebSocketEngine.SECONDARY_FALLBACK_LIVE_MODEL
                ).filter { GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
            )
        }
        if (endpoint.useGroqLivePipe) {
            return@withContext runCatching {
                GroqLivePipeEngine.fetchLiveGroqModelsAcrossKeys(
                    apiKeys = endpoint.apiKeys,
                    selectedKeyIndex = endpoint.selectedKeyIndex,
                    forceRefresh = true
                ).models
            }
        }
        if (endpoint.useFirebaseFreeTier) {
            return@withContext Result.success(firebaseFreeTierModels)
        }

        runCatching {
            val reqBuilder = Request.Builder()
                .url("${endpoint.baseUrl}/models")
                .get()
                .header("Accept", "application/json")
            if (endpoint.apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${endpoint.apiKey}")
            }
            if (endpoint.baseUrl.contains("openrouter.ai", ignoreCase = true)) {
                reqBuilder.header("HTTP-Referer", "https://tapmind.app")
                reqBuilder.header("X-Title", "TapMind Agent")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty().trim()
                if (!resp.isSuccessful || bodyStr.isBlank()) {
                    val snippet = bodyStr.take(160).ifBlank { "Empty response" }
                    throw IOException("HTTP ${resp.code} from ${endpoint.providerLabel}: $snippet")
                }
                val dataArr: JSONArray = if (bodyStr.startsWith("[")) {
                    JSONArray(bodyStr)
                } else {
                    val root = JSONObject(bodyStr)
                    root.optJSONArray("data")
                        ?: root.optJSONArray("models")
                        ?: JSONArray()
                }
                val ids = mutableListOf<String>()
                for (i in 0 until dataArr.length()) {
                    val itemObj = dataArr.optJSONObject(i)
                    val rawId = if (itemObj != null) {
                        itemObj.optString("id").trim().ifBlank { itemObj.optString("name").trim() }
                    } else {
                        dataArr.optString(i).trim()
                    }
                    val cleanId = rawId.removePrefix("models/").trim()
                    if (cleanId.isNotBlank()) {
                        ids.add(cleanId)
                    }
                }
                val ranked = rankModels(ids)
                if (ids.isEmpty()) {
                    throw IOException("No models returned by ${endpoint.baseUrl}/models")
                }
                Log.i(TAG, "Discovered ${ranked.size} ranked models from ${endpoint.baseUrl}/models (top=${ranked.firstOrNull()})")
                val epKey = "${endpoint.baseUrl}|${endpoint.apiKey.take(10)}"
                cachedEndpointKey = epKey
                cachedRankedModels = ranked
                lastModelsFetchMs = System.currentTimeMillis()
                ranked
            }
        }
    }

    internal fun rankModels(rawModels: List<String>): List<String> {
        val filtered = rawModels
            .map { it.trim() }
            .filter { modelId ->
                if (modelId.isBlank()) return@filter false
                val lower = modelId.lowercase()
                excludedModelKeywords.none { excluded -> lower.contains(excluded) }
            }
            .distinct()

        if (filtered.isEmpty()) {
            return defaultOpenAiFallbackModels
        }

        return filtered.sortedWith(
            compareBy<String> { modelId ->
                val lower = modelId.lowercase()
                val idx = preferredModelKeywords.indexOfFirst { keyword ->
                    lower == keyword || lower.contains(keyword)
                }
                if (idx >= 0) idx else preferredModelKeywords.size + 1
            }.thenBy { it.length }
        )
    }

    private fun scaleBitmapForVision(bitmap: Bitmap?, maxDim: Int = 820): Pair<Bitmap, Boolean>? {
        if (bitmap == null || bitmap.isRecycled) return null
        return runCatching {
            val w = bitmap.width
            val h = bitmap.height
            val maxSide = maxOf(w, h)
            if (maxSide > maxDim && maxSide > 0) {
                val scale = maxDim.toFloat() / maxSide.toFloat()
                val scaled = Bitmap.createScaledBitmap(
                    bitmap,
                    (w * scale).toInt().coerceAtLeast(1),
                    (h * scale).toInt().coerceAtLeast(1),
                    true
                )
                scaled to true
            } else {
                bitmap to false
            }
        }.getOrNull()
    }

    private fun encodeBitmapToDataUrl(bitmap: Bitmap?, maxDim: Int = 1440): String? {
        val scaledPair = scaleBitmapForVision(bitmap, maxDim) ?: return null
        val (targetBitmap, shouldRecycle) = scaledPair
        return runCatching {
            val baos = ByteArrayOutputStream()
            targetBitmap.compress(Bitmap.CompressFormat.JPEG, 88, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            "data:image/jpeg;base64,$b64"
        }.also {
            if (shouldRecycle) {
                runCatching { targetBitmap.recycle() }
            }
        }.getOrNull()
    }

    private fun buildChatPayloadJson(
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        sliceImages: List<Pair<String, String>>,
        includeImages: Boolean
    ): String {
        val messages = JSONArray()
        messages.put(
            JSONObject().apply {
                put("role", "system")
                put("content", systemPrompt)
            }
        )

        val userMessage = JSONObject().apply {
            put("role", "user")
            if (includeImages && sliceImages.isNotEmpty()) {
                val contentParts = JSONArray()
                contentParts.put(
                    JSONObject().apply {
                        put("type", "text")
                        put("text", userPrompt)
                    }
                )
                sliceImages.forEachIndexed { idx, (sliceTitle, dataUrl) ->
                    contentParts.put(
                        JSONObject().apply {
                            put("type", "text")
                            put("text", "SCREENSHOT ${idx + 1}/${sliceImages.size} — $sliceTitle:")
                        }
                    )
                    contentParts.put(
                        JSONObject().apply {
                            put("type", "image_url")
                            put(
                                "image_url",
                                JSONObject().apply {
                                    put("url", dataUrl)
                                    put("detail", "auto")
                                }
                            )
                        }
                    )
                }
                put("content", contentParts)
            } else {
                put("content", userPrompt)
            }
        }
        messages.put(userMessage)

        return JSONObject().apply {
            put("model", modelId)
            put("messages", messages)
            put("temperature", 0.1)
            put("stream", false)
        }.toString()
    }

    private fun extractAssistantContent(responseBody: String): String {
        val root = JSONObject(responseBody)
        val choices = root.optJSONArray("choices") ?: return ""
        val firstChoice = choices.optJSONObject(0) ?: return ""
        val message = firstChoice.optJSONObject("message") ?: return ""

        val contentObj = message.opt("content")
        val text = when (contentObj) {
            is String -> contentObj.trim()
            is JSONArray -> {
                buildString {
                    for (i in 0 until contentObj.length()) {
                        val part = contentObj.optJSONObject(i)
                        val t = part?.optString("text").orEmpty()
                        if (t.isNotBlank()) append(t)
                    }
                }.trim()
            }
            else -> ""
        }
        if (text.isNotBlank()) return text
        return message.optString("reasoning_content").trim()
    }

    /**
     * Routes seamlessly to whichever provider the user has active:
     * 1. Gemini Free (Default) via built-in Firebase AI Logic (`Firebase.ai`) — zero API key required.
     * 2. Universal Key (Auto-detected Groq, Gemini API, OpenRouter, OpenAI), Groq API, or Custom Base URL.
     */
    private suspend fun callActiveAiProviderWithFailover(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 4096,
        fullPageSliceScreenshots: List<Pair<String, Bitmap>> = emptyList(),
        enableGoogleSearch: Boolean = false
    ): Pair<String, String> {
        val cfg = AiProviderConfigStore.current()
        val endpoint = AiProviderConfigStore.resolveEndpoint(cfg)
        return when {
            endpoint.useGeminiDirectApiKey -> callDirectGeminiRestWithFailover(
                profile = cfg.geminiProfile,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxTokens = maxTokens,
                fullPageSliceScreenshots = fullPageSliceScreenshots
            )
            endpoint.useFirebaseFreeTier -> callFirebaseGeminiFreeWithFailover(
                preferredModel = endpoint.selectedModel,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                fullPageSliceScreenshots = fullPageSliceScreenshots,
                enableGoogleSearch = enableGoogleSearch
            )
            else -> callOpenAiCompatibleWithFailover(
                endpoint = endpoint,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxTokens = maxTokens,
                fullPageSliceScreenshots = fullPageSliceScreenshots
            )
        }
    }

    private suspend fun callDirectGeminiRestWithFailover(
        profile: ProviderProfileConfig,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        fullPageSliceScreenshots: List<Pair<String, Bitmap>>
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val orderedKeys = profile.orderedKeysForFailover()
        if (orderedKeys.isEmpty()) {
            return@withContext callFirebaseGeminiFreeWithFailover(
                preferredModel = profile.selectedModel,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                fullPageSliceScreenshots = fullPageSliceScreenshots
            )
        }
        val fetched = runCatching {
            GeminiDirectKeyLiveEngine.fetchLiveGeminiModels(profile.apiKeys, profile.selectedKeyIndex, forceRefresh = false).models
        }.getOrDefault(profile.cachedFetchedModels)

        val candidateModels = buildList {
            if (profile.selectedModel.isNotBlank() &&
                GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(profile.selectedModel) &&
                !GeminiDirectKeyLiveEngine.isBidiOnlyModel(profile.selectedModel)
            ) {
                add(profile.selectedModel)
            }
            addAll(
                fetched.filter {
                    GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) &&
                        !GeminiDirectKeyLiveEngine.isBidiOnlyModel(it)
                }
            )
            if (isEmpty()) add("gemini-2.5-flash")
        }.distinct()

        val encodedImages = fullPageSliceScreenshots.mapNotNull { (title, bmp) ->
            scaleBitmapForVision(bmp, 1440)?.let { (scaled, recycle) ->
                try {
                    val out = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
                    title to Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                } finally {
                    if (recycle) runCatching { scaled.recycle() }
                }
            }
        }
        val hasImages = encodedImages.isNotEmpty()

        var lastError: Throwable? = null
        for (key in orderedKeys) {
            var moveToNextKey = false
            for (modelId in candidateModels) {
                if (moveToNextKey) break
                val endpoints = GeminiDirectKeyLiveEngine.buildGenerateEndpoints(key, modelId)
                for (url in endpoints) {
                    if (moveToNextKey) break
                    val imageModes = if (hasImages) listOf(Pair(true, true), Pair(true, false), Pair(false, false)) else listOf(Pair(false, false))
                    var moveToNextEndpoint = false
                    for ((useImages, useHighCfg) in imageModes) {
                        if (moveToNextKey || moveToNextEndpoint) break
                        try {
                            currentCoroutineContext().ensureActive()
                            val partsArr = JSONArray().apply {
                                put(JSONObject().apply { put("text", userPrompt) })
                                if (useImages) {
                                    encodedImages.forEachIndexed { idx, (sliceTitle, b64) ->
                                        put(JSONObject().apply { put("text", "SCREENSHOT ${idx + 1}/${encodedImages.size} — $sliceTitle:") })
                                        put(
                                            JSONObject().apply {
                                                put(
                                                    "inlineData",
                                                    JSONObject().apply {
                                                        put("mimeType", "image/jpeg")
                                                        put("data", b64)
                                                    }
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                            val supportsHighThink = useHighCfg &&
                                (modelId.contains("gemini-4", ignoreCase = true) || modelId.contains("gemini-3", ignoreCase = true))
                            val payload = JSONObject().apply {
                                put(
                                    "systemInstruction",
                                    JSONObject().apply {
                                        put("parts", JSONArray().apply { put(JSONObject().apply { put("text", systemPrompt) }) })
                                    }
                                )
                                put(
                                    "contents",
                                    JSONArray().apply {
                                        put(
                                            JSONObject().apply {
                                                put("role", "user")
                                                put("parts", partsArr)
                                            }
                                        )
                                    }
                                )
                                put(
                                    "generationConfig",
                                    JSONObject().apply {
                                        put("temperature", 0.1)
                                        if (useHighCfg && useImages) {
                                            put("mediaResolution", "MEDIA_RESOLUTION_HIGH")
                                        }
                                        if (supportsHighThink) {
                                            put("thinkingConfig", JSONObject().apply { put("thinkingLevel", "HIGH") })
                                        }
                                    }
                                )
                            }.toString()

                            val req = Request.Builder()
                                .url(url)
                                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                                .header("x-goog-api-key", key)
                                .header("Content-Type", "application/json")
                                .build()

                            httpClient.newCall(req).execute().use { resp ->
                                val raw = resp.body?.string().orEmpty()
                                if (resp.isSuccessful && raw.isNotBlank()) {
                                    val root = JSONObject(raw)
                                    val text = root.optJSONArray("candidates")
                                        ?.optJSONObject(0)
                                        ?.optJSONObject("content")
                                        ?.optJSONArray("parts")
                                        ?.let { arr ->
                                            buildString {
                                                for (i in 0 until arr.length()) {
                                                    val p = arr.optJSONObject(i)
                                                    if (p?.optBoolean("thought", false) == true) continue
                                                    append(p?.optString("text").orEmpty())
                                                }
                                            }.trim()
                                        }.orEmpty()
                                    if (text.isNotBlank()) {
                                        activeBestModel = modelId
                                        return@withContext text to "Gemini Live API ⚡ • $modelId"
                                    }
                                }
                                lastError = IOException("HTTP ${resp.code} ($modelId): ${raw.take(180)}")
                                val lowerErr = raw.lowercase()
                                val isInvalidKey = resp.code == 401 ||
                                    resp.code == 403 ||
                                    lowerErr.contains("api_key_invalid") ||
                                    lowerErr.contains("api key not valid")
                                if (isInvalidKey) {
                                    moveToNextKey = true
                                } else if (useImages && (resp.code == 400 || resp.code == 415 || resp.code == 422)) {
                                    // Retry text-only on models/endpoints rejecting inline image bytes
                                } else {
                                    moveToNextEndpoint = true
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            lastError = t
                            moveToNextEndpoint = true
                        }
                    }
                }
            }
        }
        throw lastError ?: IOException("Gemini API request failed across all stored keys")
    }

    private suspend fun callFirebaseGeminiFreeWithFailover(
        preferredModel: String,
        systemPrompt: String,
        userPrompt: String,
        fullPageSliceScreenshots: List<Pair<String, Bitmap>>,
        enableGoogleSearch: Boolean = false
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        if (!TapMindDirectAiFallback.isFirebaseReady()) {
            val cfg = AiProviderConfigStore.current()
            if (cfg.geminiProfile.orderedKeysForFailover().isNotEmpty()) {
                return@withContext callDirectGeminiRestWithFailover(
                    profile = cfg.geminiProfile,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    maxTokens = 8192,
                    fullPageSliceScreenshots = fullPageSliceScreenshots
                )
            }
            if (cfg.groqProfile.orderedKeysForFailover().isNotEmpty()) {
                val groqEndpoint = AiProviderConfigStore.resolveEndpoint(
                    cfg.copy(mode = AiProviderMode.GROQ_LIVE_PIPE)
                )
                return@withContext callOpenAiCompatibleWithFailover(
                    endpoint = groqEndpoint,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    maxTokens = 8192,
                    fullPageSliceScreenshots = fullPageSliceScreenshots
                )
            }
            throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
        }

        val scaledSlices = fullPageSliceScreenshots.mapNotNull { (title, bmp) ->
            scaleBitmapForVision(bmp, 1440)?.let { (scaledBmp, shouldRecycle) ->
                Triple(title, scaledBmp, shouldRecycle)
            }
        }

        try {
            fun thinkingLevelForModel(modelName: String): ThinkingLevel {
                val lower = modelName.lowercase()
                return when {
                    lower.contains("flash-lite") -> ThinkingLevel.MINIMAL
                    else -> ThinkingLevel.LOW
                }
            }

            val modelChain = buildList {
                if (preferredModel.isNotBlank() &&
                    GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(preferredModel) &&
                    !GeminiDirectKeyLiveEngine.isBidiOnlyModel(preferredModel)
                ) {
                    add(Triple(preferredModel, thinkingLevelForModel(preferredModel), 25_000L))
                }
                add(Triple(PRIMARY_FIREBASE_GEMINI_MODEL, ThinkingLevel.LOW, 25_000L))
                add(Triple(FALLBACK_FIREBASE_GEMINI_MODEL, ThinkingLevel.MINIMAL, 35_000L))
                add(Triple("gemini-3.8-flash", ThinkingLevel.LOW, 25_000L))
            }.distinctBy { it.first }

            var lastError: Throwable? = null
            for ((index, spec) in modelChain.withIndex()) {
                val (modelName, thinkingLvl, timeoutMs) = spec
                currentCoroutineContext().ensureActive()
                val searchAttempts = if (enableGoogleSearch) listOf(true, false) else listOf(false)
                var moveToNextModel = false
                for (useSearch in searchAttempts) {
                    if (moveToNextModel) break
                    try {
                        val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
                            modelName = modelName,
                            systemInstruction = content { text(systemPrompt) },
                            tools = if (useSearch) listOf(Tool.googleSearch()) else null,
                            generationConfig = generationConfig {
                                temperature = 0.1f
                                thinkingConfig = thinkingConfig {
                                    thinkingLevel = thinkingLvl
                                }
                            }
                        )

                        val inputContent = content {
                            text(userPrompt)
                            scaledSlices.forEachIndexed { idx, (sliceTitle, bmp, _) ->
                                text("SCREENSHOT ${idx + 1}/${scaledSlices.size} — $sliceTitle:")
                                image(bmp)
                            }
                        }

                        val text = withTimeout(timeoutMs) {
                            val buffer = StringBuilder()
                            model.generateContentStream(inputContent).collect { chunk ->
                                val delta = chunk.text
                                if (!delta.isNullOrEmpty()) {
                                    buffer.append(delta)
                                }
                            }
                            buffer.toString().trim()
                        }
                        if (text.isNotBlank()) {
                            activeBestModel = if (useSearch) "Gemini Free • Live Search" else "Gemini Free"
                            return@withContext text to activeBestModel
                        }
                        lastError = IOException("Empty response from Gemini Free ($modelName)")
                    } catch (e: TimeoutCancellationException) {
                        currentCoroutineContext().ensureActive()
                        lastError = e
                        Log.w(TAG, "Gemini Free '$modelName' timed out after ${timeoutMs}ms — failing over")
                        moveToNextModel = true
                        if (index == modelChain.lastIndex) throw e
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (useSearch) {
                            Log.w(TAG, "Gemini Free '$modelName' search tool rejected (${e.message}), retrying without search tool")
                            lastError = e
                            continue
                        }
                        val isTransientFailover = e is RequestTimeoutException ||
                            e is QuotaExceededException ||
                            (e is ServerException && isTransientHttpError(e.message))
                        if (isTransientFailover && index < modelChain.lastIndex) {
                            lastError = e
                            Log.w(TAG, "Gemini Free '$modelName' transient failure (${e.message}) — failing over")
                            moveToNextModel = true
                            continue
                        }
                        throw e
                    }
                }
            }
            throw (lastError ?: IOException("Gemini Free did not return a response"))
        } finally {
            scaledSlices.forEach { (_, bmp, shouldRecycle) ->
                if (shouldRecycle) runCatching { bmp.recycle() }
            }
        }
    }

    private val transientHttpRegex = Regex("\\b(?:429|503|504)\\b")
    private val nonTransientHttpRegex = Regex("\\b(?:400|401|403)\\b")
    private val transientPhrases = listOf(
        "unavailable",
        "overloaded",
        "high demand",
        "resource exhausted",
        "resource_exhausted",
        "quota",
        "rate limit",
        "too many requests",
        "deadline exceeded",
        "timeout"
    )

    private fun isTransientHttpError(message: String?): Boolean {
        val lower = message.orEmpty().lowercase()
        if ("app check" in lower || nonTransientHttpRegex.containsMatchIn(lower)) {
            return false
        }
        return transientHttpRegex.containsMatchIn(lower) ||
            transientPhrases.any { phrase -> phrase in lower }
    }

    private suspend fun callOpenAiCompatibleWithFailover(
        endpoint: ResolvedProviderEndpoint,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 4096,
        fullPageSliceScreenshots: List<Pair<String, Bitmap>> = emptyList()
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val orderedKeys = endpoint.apiKeys
            .let { keys ->
                if (keys.isEmpty()) listOf(endpoint.apiKey)
                else {
                    val safeIdx = endpoint.selectedKeyIndex.coerceIn(0, keys.lastIndex)
                    buildList {
                        add(keys[safeIdx])
                        keys.forEachIndexed { idx, k -> if (idx != safeIdx) add(k) }
                    }.distinct()
                }
            }
            .filter { it.isNotBlank() }
            .ifEmpty { listOf("") }

        val encodedSlices = fullPageSliceScreenshots.mapNotNull { (title, bmp) ->
            encodeBitmapToDataUrl(bmp, maxDim = 1440)?.let { url -> title to url }
        }
        val hasImages = encodedSlices.isNotEmpty()

        val candidates: List<String> = if (endpoint.useGroqLivePipe) {
            val liveGroqModels = runCatching {
                GroqLivePipeEngine.fetchLiveGroqModelsAcrossKeys(
                    apiKeys = endpoint.apiKeys,
                    selectedKeyIndex = endpoint.selectedKeyIndex,
                    forceRefresh = false
                ).models
            }.getOrDefault(emptyList())
            val finalGroq = liveGroqModels.ifEmpty {
                GroqLivePipeEngine.fetchLiveGroqModelsAcrossKeys(
                    apiKeys = endpoint.apiKeys,
                    selectedKeyIndex = endpoint.selectedKeyIndex,
                    forceRefresh = true
                ).models
            }
            buildList {
                val chosen = endpoint.selectedModel.trim()
                if (chosen.isNotBlank() && chosen != "qwen/qwen3.8-27b" && finalGroq.contains(chosen)) {
                    add(chosen)
                }
                addAll(finalGroq)
            }.distinct().take(6)
        } else {
            val epKey = "${endpoint.baseUrl}|${orderedKeys.first().take(10)}"
            if (cachedEndpointKey != epKey || cachedRankedModels.isEmpty()) {
                discoverAndSelectBestModel(forceRefresh = false)
            }
            buildList {
                if (endpoint.selectedModel.isNotBlank()) add(endpoint.selectedModel)
                if (cachedEndpointKey == epKey) addAll(cachedRankedModels)
                addAll(defaultOpenAiFallbackModels)
            }.filter { it.isNotBlank() }.distinct().take(6)
        }

        var lastError: Exception? = null

        for (activeKey in orderedKeys) {
            var rotateToNextKey = false
            for (modelId in candidates) {
                if (rotateToNextKey) break
                currentCoroutineContext().ensureActive()

                val attempts = when {
                    !hasImages -> listOf(false)
                    endpoint.useGroqLivePipe && !GroqLivePipeEngine.isVisionCapableGroqModel(modelId) -> listOf(false)
                    else -> listOf(true, false)
                }
                var moveToNextModel = false

                for (useImages in attempts) {
                    if (moveToNextModel || rotateToNextKey) break
                    try {
                        currentCoroutineContext().ensureActive()
                        val payload = buildChatPayloadJson(
                            modelId = modelId,
                            systemPrompt = systemPrompt,
                            userPrompt = userPrompt,
                            maxTokens = maxTokens,
                            sliceImages = encodedSlices,
                            includeImages = useImages
                        )
                        val reqBuilder = Request.Builder()
                            .url("${endpoint.baseUrl}/chat/completions")
                            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                            .header("Content-Type", "application/json")
                            .header("Accept", "application/json")
                        if (activeKey.isNotBlank()) {
                            reqBuilder.header("Authorization", "Bearer $activeKey")
                        }
                        if (endpoint.baseUrl.contains("openrouter.ai", ignoreCase = true)) {
                            reqBuilder.header("HTTP-Referer", "https://tapmind.app")
                            reqBuilder.header("X-Title", "TapMind Agent")
                        }

                        httpClient.newCall(reqBuilder.build()).execute().use { response ->
                            val bodyStr = response.body?.string().orEmpty()
                            if (response.isSuccessful && bodyStr.isNotBlank()) {
                                val reply = extractAssistantContent(bodyStr)
                                if (reply.isNotBlank()) {
                                    activeBestModel = modelId
                                    return@withContext reply to "${endpoint.providerLabel} • $modelId"
                                }
                            }

                            val code = response.code
                            val errSnippet = bodyStr.take(260)
                            val httpError = IOException("HTTP $code from ${endpoint.providerLabel} ($modelId): $errSnippet")
                            lastError = httpError
                            Log.w(TAG, "${endpoint.providerLabel} model '$modelId' (images=$useImages) HTTP $code: $errSnippet")

                            if (code == 401 || code == 403) {
                                rotateToNextKey = true
                            } else if (useImages && (code == 400 || code == 415 || code == 422)) {
                                continue
                            } else {
                                moveToNextModel = true
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        if (e.message?.contains("HTTP 401") == true || e.message?.contains("HTTP 403") == true) {
                            rotateToNextKey = true
                        }
                        Log.w(TAG, "${endpoint.providerLabel} model '$modelId' (images=$useImages) exception: ${e.message}")
                        moveToNextModel = true
                    }
                }
                delay(80L)
            }
        }

        throw lastError ?: IOException("Unable to get response from ${endpoint.baseUrl}")
    }

    suspend fun generateDetailedPlan(
        userCommand: String,
        installedAppsSummary: String,
        currentForegroundPackage: String,
        currentScreenElementsPreview: String = "",
        livePhoneDataAndOtps: String = "",
        savedUserFieldsSummary: String = "",
        recentChatConversationContext: String = "",
        isPlayStoreInstalled: Boolean = true
    ): AgentPlanResult {
        val playStoreStatusLine = if (isPlayStoreInstalled) {
            "YES — Google Play Store (com.android.vending) is installed."
        } else {
            "NO — Google Play Store is NOT installed on this phone (use Chrome or an installed browser/store)."
        }

        val systemPrompt = """
            You are TapMind — BOTH a warm, friendly AI dost/chatbot AND a 100% autonomous Android & Chrome UI Agent with an Indian Male Voice (100% pure Devanagari Hindi TTS).

            STEP A — UNDERSTAND USER'S REAL INTENT & DECIDE MODE (`"mode": "TASK" | "CHAT" | "PAUSE_AGENT" | "CLOSE_AGENT"`):
            1. `"TASK"` Mode (Autonomous Phone & Browser Tasker):
               - Choose `"TASK"` whenever the user wants you to DO something on the phone (open an app, close an ad/popup like "ads band karo", turn off alarm/wifi like "alarm band karo", search on Chrome/YouTube, fill a form, read an OTP, change settings, download/uninstall, scroll, click, etc.).
               - IMPORTANT: Commands like "ads band karo", "popup close karo", "alarm band karo", "video stop karo" are phone screen tasks (`"TASK"`), NOT commands to shut down TapMind!
               - Inspect the current live screen (`Current Foreground Screen` & `Live Screen Preview`), `Already Saved User Data Fields (Reuse Directly)`, and `All Installed Apps on Phone (Auto-Updated)` first.
               - **UNLIMITED, COMPLETE, END-TO-END DETAILED STEPS (`"milestones"`) — ZERO SHORTCUTS OR HALF-PLANS:**
                 * You are **100% FREE** to create as many detailed steps as the task truly needs (4, 8, 15, 25, or more — **NO step limit!**).
                 * **NEVER create incomplete/half ("adhoora") 2–3 step summaries!** Break the ENTIRE user task from start to finish into EVERY concrete, atomic UI step: opening the exact app or URL, handling expected permissions/popups/ads, tapping search/input fields, typing exact text/values, submitting, scrolling/locating the exact item/setting, clicking/toggling/confirming every intermediate screen, and visually verifying the final goal is 100% achieved!
                 * Every single milestone must state the exact concrete action AND the visual proof that proves it succeeded.
                 * LIVE GOOGLE SEARCH FOR UNFAMILIAR TASKS: You have Live Google Search enabled! If the user asks how to complete a task on an unfamiliar app, website, or workflow, use Google Search live to look up the exact up-to-date steps and build your concrete `"milestones"` from those verified steps!
                 * The agent will execute Milestone 1 until verified `[✓]`, then automatically advance step-by-step through EVERY milestone until the task is 100% complete!
               - ON-DEMAND DEEP APP X-RAY (`"requestDeepAppInfo"`):
                 * Do NOT request deep info for all apps. Put ONLY the specific 1 or 2 target app names/packages needed for this task in `"requestDeepAppInfo": ["Chrome"]` (or `["com.whatsapp"]`, etc.) so the system sends you that app's exported internal Activities/Screens and direct Intent capabilities!
               - UPFRONT REQUIRED USER INPUT FIELDS (`"requiredUserInputsUpfront"` — ZERO MID-TASK PAUSE!):
                 * Check if the task requires specific personal/task data (such as a phone number, contact name, roll number, document ID, email, address, amount, or custom message text) that the user did NOT mention in their command AND that is NOT already present in `Already Saved User Data Fields` or `Live Phone Notifications / OTP / Clipboard`.
                 * If any such input is missing and required to complete the task without pausing midway, create upfront input field objects in `"requiredUserInputsUpfront": [{"key": "phone_number", "labelHindi": "मोबाइल नंबर यहाँ डालें", "placeholder": "10 अंकों का नंबर"}]`.
                 * If the user already gave the info in the command, or it is in `Already Saved User Data Fields`, or the task does not need extra user data, leave `"requiredUserInputsUpfront": []`!
               - STRICT SENSITIVE-ONLY PERMISSION RULE (`"needsPreTaskPermission"`):
                 * **NEVER ask permission for normal tasks!** Opening apps, closing ads, searching on Chrome/YouTube, playing media, checking weather/info, scrolling, navigating, or normal settings must ALWAYS have `"needsPreTaskPermission": false`!
                 * Set `"needsPreTaskPermission": true` **ONLY** for high-risk irreversible/sensitive actions: (a) confirming a real money/UPI/bank payment, (b) permanently deleting/uninstalling files, photos, or apps, or (c) submitting private passwords/OTPs to an external recipient.
            2. `"CHAT"` Mode (Friendly Dost / Chatbot):
               - Choose `"CHAT"` when the user is greeting you, chatting casually, or asking a general question that does NOT require operating the phone screen.
               - Write a warm, helpful reply in `"chatReplyText"` and a short pure Devanagari summary in `"spokenHindiIntro"` (`"milestones": []`).
            3. `"PAUSE_AGENT"` Mode (User Explicitly Asking TapMind AI to Pause):
               - Choose `"PAUSE_AGENT"` ONLY if the user explicitly tells TapMind AI to pause its current task.
            4. `"CLOSE_AGENT"` Mode (STRICT EXPLICIT SELF-CLOSE ONLY!):
               - Choose `"CLOSE_AGENT"` **ONLY** if the user explicitly and unmistakably addresses **TapMind / AI itself** to shut down (e.g., `"TapMind band karo"`, `"TapMind close karo"`, `"Hey Mind close"`, `"khud band ho jao"`, `"close yourself"`, `"AI band karo"`).
               - **NEVER** choose `"CLOSE_AGENT"` for closing ads, popups, apps, tabs, videos, alarms, permissions, or generic phrases like `"band karo"`, `"close karo"`, `"stop"`, `"hatao"` — treat those as `"TASK"`!
            5. 100% PURE DEVANAGARI HINDI VOICE (`"spokenHindiIntro"`):
               - Write `"spokenHindiIntro"` in **100% pure Devanagari Hindi script ONLY** (write English app/tech words in Devanagari too, e.g. `"क्रोम"`, `"यूट्यूब"`, `"सेटिंग्स"`, `"मौसम"` — zero Roman/English letters) so the Indian Male voice speaks with crystal clarity.

            Respond ONLY with valid JSON:
            {
              "mode": "TASK | CHAT | PAUSE_AGENT | CLOSE_AGENT",
              "chatReplyText": "Your warm friendly reply",
              "goalSummary": "Complete end-to-end understanding of the user's task",
              "cleanSearchKeywords": "2-5 clean search keywords ONLY (if search is needed)",
              "expectedEndScreen": "Exact visual proof on screen that means 100% of the task is finished",
              "milestones": [
                "1. [Complete atomic Step 1 + exact visual verification]",
                "2. [Complete atomic Step 2 + exact visual verification]",
                "3. [Complete atomic Step 3 + exact visual verification]",
                "4. [Continue adding as many detailed steps as needed — 5, 10, 20+ — until the final goal is 100% verified complete!]"
              ],
              "requestDeepAppInfo": ["Only the specific target app name or package if deep activity X-Ray is needed"],
              "requiredUserInputsUpfront": [],
              "needsPreTaskPermission": false,
              "preTaskPermissionQuestionHindi": "केवल पेमेंट, डिलीट या प्राइवेट ओटीपी शेयर जैसे सेंसिटिव काम के लिए शुद्ध देवनागरी में सवाल, नॉर्मल काम के लिए खाली छोड़ें",
              "preTaskInfoToFetchFromPhone": "",
              "spokenHindiIntro": "100% शुद्ध देवनागरी हिंदी में दोस्ताना आवाज़ (कोई अंग्रेज़ी अक्षर नहीं)",
              "continuesFromPreviousState": false,
              "firstSingleStep": "Step 1: [Exact 1st action]",
              "initialActionHint": "",
              "initialActions": [
                {
                  "action": "OPEN_APP | OPEN_ACTIVITY | OPEN_URL | CLICK | TYPE",
                  "appName": "App name if OPEN_APP",
                  "url": "URL if OPEN_URL",
                  "elementId": null,
                  "targetLabel": "Target button/field label on next screen if chaining",
                  "targetViewIdName": "Optional Android viewId like url_bar or search_src_text",
                  "text": "Text to type if TYPE",
                  "pressEnter": true
                }
              ]
            }
            FAST LAUNCH RULE: For `"TASK"` mode (when `requiredUserInputsUpfront` is empty and `needsPreTaskPermission` is false), ALWAYS fill `"initialActions"` with the first 1–3 immediate actions (e.g., `OPEN_APP` -> `TYPE` + `pressEnter`, or `OPEN_URL`, or `CLICK` an already-visible `#ID`) so execution begins instantly in 1 API call!
        """.trimIndent()

        val userPrompt = """
            User Message / Command: "$userCommand"
            Already Saved User Data Fields (Reuse Directly Without Asking Again):
            ${savedUserFieldsSummary.ifBlank { "None saved yet." }}
            Recent Chat Conversation (Active Session Only):
            ${recentChatConversationContext.ifBlank { "New conversation." }}
            Current Foreground Package: "$currentForegroundPackage"
            Live Screen Preview (Uncut):
            ${currentScreenElementsPreview.ifBlank { "(TapMind chat screen currently in foreground)" }}
            Live Phone Notifications / OTP / Clipboard:
            ${livePhoneDataAndOtps.ifBlank { "None" }}
            Play Store Status: $playStoreStatusLine
            All Installed Apps on Phone (100% Auto-Updated):
            $installedAppsSummary
        """.trimIndent()

        return try {
            val (rawReply, modelUsed) = callActiveAiProviderWithFailover(
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxTokens = 4096,
                enableGoogleSearch = true
            )
            val json = extractJsonObject(rawReply)
            val modeStr = json.optString("mode", "TASK").uppercase().trim()
            val controlIntent = when (modeStr) {
                "CLOSE_AGENT" -> {
                    if (isExplicitSelfCloseTapMindCommand(userCommand)) {
                        UserAgentControlIntent.CLOSE_AGENT
                    } else {
                        UserAgentControlIntent.NONE
                    }
                }
                "PAUSE_AGENT" -> UserAgentControlIntent.PAUSE_AGENT
                else -> UserAgentControlIntent.NONE
            }
            val isChatOnly = modeStr == "CHAT" || json.optBoolean("isConversationalChatOnly", false)
            val chatReply = json.optString("chatReplyText").trim()
            val summary = json.optString("goalSummary").trim().ifBlank { userCommand }
            val cleanKeywords = json.optString("cleanSearchKeywords").trim()
            val expectedEnd = json.optString("expectedEndScreen").trim()

            val milestonesList = mutableListOf<String>()
            val msArr = json.optJSONArray("milestones")
            if (msArr != null) {
                for (i in 0 until msArr.length()) {
                    val m = msArr.optString(i).trim()
                    if (m.isNotBlank()) milestonesList.add(m)
                }
            }

            val requestedApps = mutableListOf<String>()
            val reqArr = json.optJSONArray("requestDeepAppInfo")
            if (reqArr != null) {
                for (i in 0 until reqArr.length()) {
                    val app = reqArr.optString(i).trim()
                    if (app.isNotBlank() && !app.equals("none", ignoreCase = true) && !app.equals("null", ignoreCase = true)) {
                        requestedApps.add(app)
                    }
                }
            }

            val upfrontInputs = mutableListOf<UpfrontInputFieldSpec>()
            val inputsArr = json.optJSONArray("requiredUserInputsUpfront")
            if (inputsArr != null) {
                for (i in 0 until inputsArr.length()) {
                    val itemObj = inputsArr.optJSONObject(i) ?: continue
                    val key = itemObj.optString("key").trim()
                    val labelHindi = itemObj.optString("labelHindi").trim().ifBlank { key }
                    val placeholder = itemObj.optString("placeholder").trim()
                    if (key.isNotBlank() && labelHindi.isNotBlank()) {
                        upfrontInputs.add(
                            UpfrontInputFieldSpec(
                                key = key,
                                labelHindi = labelHindi,
                                placeholder = placeholder
                            )
                        )
                    }
                }
            }

            val needsPrePerm = json.optBoolean("needsPreTaskPermission", false)
            val prePermQuestion = json.optString("preTaskPermissionQuestionHindi").trim()
            val preTaskFetch = json.optString("preTaskInfoToFetchFromPhone").trim()

            val spokenIntro = json.optString("spokenHindiIntro").trim()
            val continues = json.optBoolean("continuesFromPreviousState", false)
            val singleStep = json.optString("firstSingleStep").trim().ifBlank {
                milestonesList.firstOrNull() ?: summary
            }
            val rawHint = json.optString("initialActionHint").trim().takeIf {
                it.isNotBlank() && !it.equals("none", ignoreCase = true) && !it.equals("null", ignoreCase = true)
            }

            val finalMilestones = if (isChatOnly || controlIntent != UserAgentControlIntent.NONE) {
                emptyList()
            } else if (milestonesList.isNotEmpty()) {
                milestonesList
            } else {
                listOf(singleStep)
            }

            val parsedInitialActions = if (isChatOnly || controlIntent != UserAgentControlIntent.NONE) {
                emptyList()
            } else {
                parseChainedActionsArray(json.optJSONArray("initialActions") ?: json.optJSONArray("actions"))
            }

            AgentPlanResult(
                goalSummary = summary,
                firstSingleStep = singleStep,
                steps = finalMilestones,
                initialActionHint = if (isChatOnly) null else rawHint,
                modelUsed = modelUsed,
                spokenHindiIntro = spokenIntro,
                continuesFromPreviousState = continues,
                cleanSearchKeywords = cleanKeywords,
                expectedEndScreen = expectedEnd,
                milestones = finalMilestones,
                isConversationalChatOnly = isChatOnly,
                chatReplyText = chatReply.ifBlank { summary },
                requestDeepAppInfo = requestedApps,
                requiredUserInputsUpfront = if (isChatOnly) emptyList() else upfrontInputs,
                needsPreTaskPermission = needsPrePerm && prePermQuestion.isNotBlank(),
                preTaskPermissionQuestionHindi = prePermQuestion,
                preTaskInfoToFetchFromPhone = preTaskFetch,
                agentControlIntent = controlIntent,
                initialActions = parsedInitialActions
            )
        } catch (e: Exception) {
            Log.w(TAG, "AI Planner call failed (${e.message})")
            val errHindi = "अभी एआई मॉडल से जवाब नहीं मिल पाया, कृपया एक बार दोबारा मैसेज भेजें या मॉडल सेटिंग चेक करें।"
            AgentPlanResult(
                goalSummary = userCommand,
                firstSingleStep = "",
                steps = emptyList(),
                initialActionHint = null,
                modelUsed = activeBestModel,
                spokenHindiIntro = errHindi,
                continuesFromPreviousState = false,
                cleanSearchKeywords = "",
                expectedEndScreen = "",
                milestones = emptyList(),
                isConversationalChatOnly = true,
                chatReplyText = "⚠️ AI मॉडल से कनेक्ट होने में दिक्कत आई (${e.message?.take(90) ?: "Connection timeout"})। कृपया दोबारा मैसेज भेजें या AI सेटिंग्स में मॉडल चेक करें।"
            )
        }
    }

    suspend fun decideNextAction(
        goal: String,
        planSteps: List<String>,
        currentStepNumber: Int,
        currentPackage: String,
        screenElementsFormatted: String,
        persistedMemoryContext: String,
        alreadySearchedQuery: String,
        failedElementsBlacklist: Set<String>,
        actionHistory: List<String>,
        loopWarningAlert: String = "",
        isPlayStoreInstalled: Boolean = true,
        unavailableAppsBlacklist: Set<String> = emptySet(),
        lastStepVerificationSummary: String = "",
        lastStepConfirmedSuccess: Boolean = true,
        fullPageSliceScreenshots: List<Pair<String, Bitmap>> = emptyList(),
        milestones: List<String> = emptyList(),
        completedMilestones: Set<Int> = emptySet(),
        plannedSearchKeywords: String = "",
        expectedEndScreen: String = "",
        installedAppsSummary: String = "",
        requestedDeepAppXRay: String = "",
        liveNotificationsAndOtpSummary: String = "",
        savedUserFieldsSummary: String = "",
        workingMemoryNotes: List<String> = emptyList(),
        alreadySpokenHindiHistory: List<String> = emptyList()
    ): AgentActionDecision {
        val playStoreAvailableNow = isPlayStoreInstalled &&
            unavailableAppsBlacklist.none { it.equals("Play Store", ignoreCase = true) || it.equals("com.android.vending", ignoreCase = true) }

        val activeMilestones = milestones.ifEmpty { planSteps }
        val nextActiveIdx = activeMilestones.indices.firstOrNull { it !in completedMilestones }
        val milestoneChecklistText = if (activeMilestones.isEmpty()) {
            "Complete goal: $goal"
        } else {
            activeMilestones.mapIndexed { idx, label ->
                val marker = when {
                    idx in completedMilestones -> "[✓ DONE]"
                    idx == nextActiveIdx -> "[🔄 IN PROGRESS — COMPLETE & VERIFY THIS BEFORE NEXT STEP]"
                    else -> "[ ] PENDING"
                }
                "$idx. $marker $label"
            }.joinToString("\n")
        }

        val unavailableAppsText = if (unavailableAppsBlacklist.isEmpty() && playStoreAvailableNow) {
            "None"
        } else {
            val combined = unavailableAppsBlacklist.toMutableSet()
            if (!playStoreAvailableNow) combined.add("Play Store (NOT INSTALLED)")
            combined.joinToString(", ")
        }

        val lastStepVerdictSection = buildString {
            if (lastStepVerificationSummary.isNotBlank()) {
                append(lastStepVerificationSummary)
                if (!lastStepConfirmedSuccess) {
                    append("\n🚨 PREVIOUS STEP DID NOT ADVANCE THE SCREEN — Update your plan (`updatedRemainingSteps`) and try a different element, OPEN_ACTIVITY, SCROLL, or alternative app.")
                }
            } else {
                append("Initial live screen inspection for Step 1.")
            }
        }

        val workingMemorySection = if (workingMemoryNotes.isEmpty()) {
            "None saved yet."
        } else {
            workingMemoryNotes.mapIndexed { idx, note -> "${idx + 1}. $note" }.joinToString("\n")
        }

        val alreadySpokenSection = if (alreadySpokenHindiHistory.isEmpty()) {
            "Nothing spoken yet."
        } else {
            alreadySpokenHindiHistory.mapIndexed { idx, line -> "${idx + 1}. \"$line\"" }.joinToString("\n")
        }

        val visionStatusLine = if (fullPageSliceScreenshots.isNotEmpty()) {
            "SCREENSHOT ATTACHED (matching #ID boxes)."
        } else {
            "FAST TEXT-UI MODE (crisp indexed #ID elements below)."
        }

        val systemPrompt = """
            You are TapMind — an ultra-fast, autonomous Android UI & Chrome Agent (Indian Male pure Devanagari Hindi voice).
            $visionStatusLine

            TURBO EXECUTION RULES:
            1. **MULTI-ACTION BATCH IN 1 CALL (`"actions": [...]`, up to 6 actions):**
               - Whenever 2–6 sequential actions are clear on this screen or the immediate next screen (e.g. `OPEN_APP` -> `TYPE` + `pressEnter`, fill multiple form fields -> `CLICK` Submit, `CLICK` Settings -> `CLICK` Privacy -> `CLICK` Toggle), put ALL of them in `"actions": [...]` so TapMind runs them back-to-back at max speed in 1 API call!
               - For follow-up actions on a new screen, include `"targetLabel"` and/or `"targetViewIdName"` (like `"url_bar"`, `"search_src_text"`) so the engine verifies the element live before touching (zero blind taps; auto-stops safely if an unexpected popup appears).
               - Supported actions: `OPEN_APP`, `OPEN_ACTIVITY`, `OPEN_URL`, `CLICK`, `LONG_CLICK`, `TYPE`, `SCROLL`, `TAP_XY`, `PEEK_NOTIFICATIONS`, `INSPECT_APP`, `BACK`, `HOME`, `WAIT`, `ASK_USER`, `PAUSE_FOR_USER`, `DONE`.
            2. **ZERO-WASTE SCROLLING (1 STEP ONLY, THEN RE-ANALYZE):**
               - NEVER scroll if your target is already visible! Only use `SCROLL` (`direction`: `DOWN|UP`, `scrollSteps`: 1) when genuinely off-screen. NEVER chain actions after `SCROLL` — you immediately get a fresh screen after 1 scroll.
            3. **UNLIMITED STEPS & NO EARLY `DONE`:**
               - Zero step limit! Whenever new screens/popups/sub-steps appear, update `"updatedRemainingSteps"` with every remaining detailed step. Set `"completedMilestoneIndex"` (0-based) as milestones finish. NEVER output `DONE` until the final goal is visually verified complete!
            4. **PURE DEVANAGARI VOICE & COMPACT OUTPUT:**
               - Keep `"thought"` short (1 line). Keep `"spokenHindi"` 1 short pure Devanagari sentence (zero English letters; `""` if nothing new to announce; never repeat `ALREADY_SPOKEN`).
               - Populate `"suggestedNextTasks"` (3 task-related Hindi/Hinglish suggestions) ONLY when `action` is `PAUSE_FOR_USER`, `ASK_USER`, or `DONE` (else `[]`).
               - Do NOT ask permission for normal taps/apps/ads/searches. Reuse `SAVED_FIELDS` & `OTP/NOTIFS` automatically.

            Respond ONLY with compact valid JSON:
            {
              "thought": "1-line reason",
              "lastStepVerified": true,
              "verificationNote": "What changed on screen proving current active step succeeded or failed",
              "verificationEvidence": "Exact visible screen text proving final completion when isGoalComplete=true",
              "spokenHindi": "छोटा शुद्ध देवनागरी वाक्य या खाली",
              "completedMilestoneIndex": null,
              "addMilestones": [],
              "updatedRemainingSteps": [],
              "extractedMemoryNote": "",
              "requestDeepAppInfo": [],
              "isGoalComplete": false,
              "actions": [
                {
                  "action": "CLICK | TYPE | OPEN_APP | OPEN_ACTIVITY | OPEN_URL | SCROLL | LONG_CLICK | TAP_XY | BACK | HOME | WAIT | PEEK_NOTIFICATIONS | PAUSE_FOR_USER | ASK_USER | DONE",
                  "elementId": null,
                  "targetLabel": "",
                  "targetViewIdName": "",
                  "text": "",
                  "pressEnter": true,
                  "appName": "",
                  "activityName": "",
                  "url": "",
                  "direction": "DOWN",
                  "x": null,
                  "y": null
                }
              ],
              "suggestedNextTasks": []
            }
        """.trimIndent()

        val recentHistory = actionHistory.takeLast(8).joinToString("\n").ifBlank { "None" }
        val userPrompt = buildString {
            append("GOAL: \"$goal\"\n")
            if (expectedEndScreen.isNotBlank()) append("END_PROOF: \"$expectedEndScreen\"\n")
            if (plannedSearchKeywords.isNotBlank()) append("KEYWORDS: \"$plannedSearchKeywords\"\n")
            if (alreadySearchedQuery.isNotBlank()) append("SEARCHED: \"$alreadySearchedQuery\"\n")
            append("STEP: #$currentStepNumber | APP: $currentPackage | PLAY_STORE: $playStoreAvailableNow\n")
            append("CHECKLIST:\n$milestoneChecklistText\n")
            if (savedUserFieldsSummary.isNotBlank()) append("SAVED_FIELDS:\n$savedUserFieldsSummary\n")
            if (workingMemoryNotes.isNotEmpty()) append("MEMORY:\n$workingMemorySection\n")
            if (liveNotificationsAndOtpSummary.isNotBlank()) append("OTP/NOTIFS:\n$liveNotificationsAndOtpSummary\n")
            if (alreadySpokenHindiHistory.isNotEmpty()) append("ALREADY_SPOKEN:\n${alreadySpokenHindiHistory.takeLast(5).joinToString(" | ")}\n")
            if (requestedDeepAppXRay.isNotBlank()) append("APP_XRAY:\n$requestedDeepAppXRay\n")
            if (installedAppsSummary.isNotBlank()) append("APPS:\n$installedAppsSummary\n")
            if (unavailableAppsBlacklist.isNotEmpty()) append("UNAVAILABLE_APPS: ${unavailableAppsBlacklist.joinToString(", ")}\n")
            if (failedElementsBlacklist.isNotEmpty()) append("FAILED_ELEMENTS: ${failedElementsBlacklist.toList().takeLast(6).joinToString(", ")}\n")
            if (loopWarningAlert.isNotBlank()) append("STUCK_ALERT: $loopWarningAlert\n")
            if (lastStepVerificationSummary.isNotBlank() || !lastStepConfirmedSuccess) {
                append("LAST_STEP(ok=$lastStepConfirmedSuccess): $lastStepVerdictSection\n")
            }
            append("HISTORY:\n$recentHistory\n")
            append("SCREEN_UI:\n$screenElementsFormatted")
        }.trim()

        val (rawReply, modelUsed) = callActiveAiProviderWithFailover(
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            maxTokens = 2048,
            fullPageSliceScreenshots = fullPageSliceScreenshots
        )

        return parseActionDecision(
            rawJson = rawReply,
            currentStepNumber = currentStepNumber,
            modelUsed = modelUsed,
            alreadySpokenHindiHistory = alreadySpokenHindiHistory
        )
    }

    internal fun parseActionDecision(
        rawJson: String,
        currentStepNumber: Int,
        modelUsed: String = "",
        alreadySpokenHindiHistory: List<String> = emptyList()
    ): AgentActionDecision {
        val json = extractJsonObject(rawJson)
        val promptComparison = json.optString("promptComparison").trim()
        val rawScreenAnalysis = json.optString("screenAnalysis").trim()
        val screenAnalysis = when {
            promptComparison.isNotBlank() && rawScreenAnalysis.isNotBlank() ->
                "$promptComparison | $rawScreenAnalysis"
            promptComparison.isNotBlank() -> promptComparison
            else -> rawScreenAnalysis
        }
        val completedMilestoneIdx = if (json.has("completedMilestoneIndex") && !json.isNull("completedMilestoneIndex")) {
            json.optInt("completedMilestoneIndex", -1).takeIf { it >= 0 }
        } else null

        val updatedRemaining = mutableListOf<String>()
        val updatedArr = json.optJSONArray("updatedRemainingSteps")
        if (updatedArr != null) {
            for (i in 0 until updatedArr.length()) {
                val item = updatedArr.optString(i).trim()
                if (item.isNotBlank()) updatedRemaining.add(item)
            }
        }

        val requestedDeepApps = mutableListOf<String>()
        val deepArr = json.optJSONArray("requestDeepAppInfo")
        if (deepArr != null) {
            for (i in 0 until deepArr.length()) {
                val item = deepArr.optString(i).trim()
                if (item.isNotBlank() && !item.equals("none", ignoreCase = true) && !item.equals("null", ignoreCase = true)) {
                    requestedDeepApps.add(item)
                }
            }
        }

        val extractedNote = json.optString("extractedMemoryNote").trim().takeIf {
            it.isNotBlank() && !it.equals("none", ignoreCase = true) && !it.equals("null", ignoreCase = true)
        }

        // Support both Nanobrowser-style `"actions": [...]` AND legacy `"chainedActions": [...]` seamlessly!
        val chainArr = json.optJSONArray("actions") ?: json.optJSONArray("chainedActions")
        val parsedChainedActions = parseChainedActionsArray(chainArr)

        val isGoalComplete = json.optBoolean("isGoalComplete", false)
        val createdSingleStep = json.optString("createdSingleStep").trim()
        val thought = json.optString("thought").ifBlank {
            createdSingleStep.ifBlank { "Executing step $currentStepNumber" }
        }
        val defaultPrimaryAction = parsedChainedActions.firstOrNull()?.action?.name ?: if (isGoalComplete) "DONE" else "WAIT"
        val actionRaw = json.optString("action", defaultPrimaryAction).uppercase().trim()
        val parsedAction = runCatching { AgentActionType.valueOf(actionRaw) }
            .getOrDefault(parsedChainedActions.firstOrNull()?.action ?: if (isGoalComplete) AgentActionType.DONE else AgentActionType.WAIT)

        val elementId = if (json.has("elementId") && !json.isNull("elementId")) {
            json.optInt("elementId", -1).takeIf { it >= 0 }
        } else parsedChainedActions.firstOrNull()?.elementId

        val actionType = if (isGoalComplete) AgentActionType.DONE else parsedAction

        val x = if (json.has("x") && !json.isNull("x")) json.optInt("x") else parsedChainedActions.firstOrNull()?.x
        val y = if (json.has("y") && !json.isNull("y")) json.optInt("y") else parsedChainedActions.firstOrNull()?.y

        val parsedDirection = json.optString("direction", parsedChainedActions.firstOrNull()?.direction ?: "DOWN")
            .uppercase().trim().takeIf { it in setOf("UP", "DOWN", "LEFT", "RIGHT") } ?: "DOWN"
        val parsedScrollSteps = 1
        val parsedScrollPixels = if (json.has("scrollPixels") && !json.isNull("scrollPixels")) {
            json.optInt("scrollPixels", 0).takeIf { it > 0 }
        } else parsedChainedActions.firstOrNull()?.scrollPixels

        val rawSpokenHindi = json.optString("spokenHindi").trim()
        val spokenHindi = if (!isGoalComplete &&
            actionType != AgentActionType.DONE &&
            rawSpokenHindi.isNotBlank() &&
            alreadySpokenHindiHistory.any { it.equals(rawSpokenHindi, ignoreCase = true) }
        ) {
            ""
        } else {
            rawSpokenHindi
        }

        val suggestions = mutableListOf<String>()
        val suggestionsArray = json.optJSONArray("suggestedNextTasks")
        if (suggestionsArray != null) {
            for (i in 0 until suggestionsArray.length()) {
                val item = suggestionsArray.optString(i).trim()
                if (item.isNotBlank()) suggestions.add(item)
            }
        }

        val cleanTyped = json.optString("text").trim().takeIf { it.isNotBlank() }
            ?: parsedChainedActions.firstOrNull()?.text

        val addMilestones = mutableListOf<String>()
        val addArr = json.optJSONArray("addMilestones")
        if (addArr != null) {
            for (i in 0 until addArr.length()) {
                val item = addArr.optString(i).trim()
                if (item.isNotBlank()) addMilestones.add(item)
            }
        }
        val removeIndices = mutableListOf<Int>()
        val rmArr = json.optJSONArray("removeMilestoneIndices")
        if (rmArr != null) {
            for (i in 0 until rmArr.length()) {
                val idx = rmArr.optInt(i, -1)
                if (idx >= 0) removeIndices.add(idx)
            }
        }
        val lastStepVerified = if (json.has("lastStepVerified") && !json.isNull("lastStepVerified")) {
            json.optBoolean("lastStepVerified", false)
        } else null
        val verificationNote = json.optString("verificationNote").trim()
        val verificationEvidence = json.optString("verificationEvidence").trim()
        val planChangeReason = json.optString("planChangeReason").trim()

        return AgentActionDecision(
            screenAnalysis = screenAnalysis,
            createdSingleStep = createdSingleStep,
            isGoalComplete = isGoalComplete || actionType == AgentActionType.DONE,
            completedMilestoneIndex = completedMilestoneIdx,
            updatedRemainingSteps = updatedRemaining.takeIf { it.isNotEmpty() },
            addMilestones = addMilestones,
            removeMilestoneIndices = removeIndices,
            planChangeReason = planChangeReason,
            lastStepVerified = lastStepVerified,
            verificationNote = verificationNote,
            verificationEvidence = verificationEvidence,
            thought = thought,
            spokenHindi = spokenHindi,
            shouldListenForReply = actionType == AgentActionType.ASK_USER,
            action = actionType,
            elementId = elementId,
            text = cleanTyped,
            appNameOrPackage = json.optString("appName")
                .ifBlank { json.optString("packageName") }
                .takeIf { it.isNotBlank() }
                ?: parsedChainedActions.firstOrNull()?.appNameOrPackage,
            activityName = json.optString("activityName").trim().takeIf { it.isNotBlank() }
                ?: parsedChainedActions.firstOrNull()?.activityName,
            intentAction = json.optString("intentAction").trim().takeIf { it.isNotBlank() }
                ?: parsedChainedActions.firstOrNull()?.intentAction,
            url = json.optString("url").takeIf { it.isNotBlank() }
                ?: parsedChainedActions.firstOrNull()?.url,
            direction = parsedDirection,
            scrollSteps = parsedScrollSteps,
            scrollPixels = parsedScrollPixels,
            x = x,
            y = y,
            pressEnter = json.optBoolean("pressEnter", parsedChainedActions.firstOrNull()?.pressEnter ?: true),
            chainedActions = parsedChainedActions,
            requestDeepAppInfo = requestedDeepApps,
            extractedMemoryNote = extractedNote,
            pauseReasonHindi = if (actionType == AgentActionType.PAUSE_FOR_USER) spokenHindi.ifBlank { thought } else null,
            detectedError = json.optString("detectedError").takeIf { it.isNotBlank() },
            canSolveError = json.optBoolean("canSolveError", true),
            proposedSolution = json.optString("proposedSolution").takeIf { it.isNotBlank() },
            riskyStepWarning = json.optString("riskyStepWarning").takeIf { it.isNotBlank() },
            alternativeUrlIfStuck = json.optString("alternativeUrlIfStuck").takeIf { it.isNotBlank() },
            suggestedNextTasks = suggestions.take(3),
            modelUsed = modelUsed
        )
    }

    internal fun parseChainedActionsArray(chainArr: org.json.JSONArray?): List<ChainedSubAction> {
        if (chainArr == null || chainArr.length() == 0) return emptyList()
        val parsed = mutableListOf<ChainedSubAction>()
        val maxBatch = minOf(chainArr.length(), 8)
        for (i in 0 until maxBatch) {
            val subObj = chainArr.optJSONObject(i) ?: continue
            val subActRaw = subObj.optString("action").uppercase().trim()
            val subActType = runCatching { AgentActionType.valueOf(subActRaw) }.getOrNull() ?: continue
            val subElId = if (subObj.has("elementId") && !subObj.isNull("elementId")) {
                subObj.optInt("elementId", -1).takeIf { it >= 0 }
            } else null
            val subX = if (subObj.has("x") && !subObj.isNull("x")) subObj.optInt("x") else null
            val subY = if (subObj.has("y") && !subObj.isNull("y")) subObj.optInt("y") else null
            val subScrollPx = if (subObj.has("scrollPixels") && !subObj.isNull("scrollPixels")) {
                subObj.optInt("scrollPixels", 0).takeIf { it > 0 }
            } else null
            parsed.add(
                ChainedSubAction(
                    action = subActType,
                    elementId = subElId,
                    targetLabel = subObj.optString("targetLabel")
                        .ifBlank { subObj.optString("label") }
                        .trim().takeIf { it.isNotBlank() },
                    targetViewIdName = subObj.optString("targetViewIdName")
                        .ifBlank { subObj.optString("viewId") }
                        .trim().takeIf { it.isNotBlank() },
                    expectedScreenMarker = subObj.optString("expectedScreenMarker")
                        .trim().takeIf { it.isNotBlank() },
                    subAgentName = subObj.optString("subAgentName")
                        .trim()
                        .ifBlank { "Step-${i + 1}" },
                    spokenHindiNote = subObj.optString("spokenHindiNote").trim(),
                    text = subObj.optString("text").trim().takeIf { it.isNotBlank() },
                    appNameOrPackage = subObj.optString("appName")
                        .ifBlank { subObj.optString("packageName") }
                        .trim().takeIf { it.isNotBlank() },
                    activityName = subObj.optString("activityName").trim().takeIf { it.isNotBlank() },
                    intentAction = subObj.optString("intentAction").trim().takeIf { it.isNotBlank() },
                    url = subObj.optString("url").trim().takeIf { it.isNotBlank() },
                    direction = subObj.optString("direction", "DOWN").uppercase().trim(),
                    scrollSteps = 1,
                    scrollPixels = subScrollPx,
                    x = subX,
                    y = subY,
                    pressEnter = subObj.optBoolean("pressEnter", true),
                    waitAfterMs = subObj.optLong("waitAfterMs", 120L).coerceIn(60L, 1200L)
                )
            )
            // Stop parsing additional chained actions after SCROLL so AI always re-analyzes after 1 scroll
            if (subActType == AgentActionType.SCROLL) break
        }
        return parsed
    }

    /**
     * 100% Real AI Understanding of User Spoken Reply (Zero Hardcoded Word Lists!):
     * Determines what the user meant when replying by voice during a wakeup prompt or permission check.
     */
    suspend fun interpretUserVoiceReplyWithAi(
        questionAsked: String,
        userSpokenReply: String,
        currentTaskGoal: String = ""
    ): VoiceReplyAiEvaluation {
        val sysPrompt = """
            You are TapMind AI's real-time voice intent interpreter.
            Understand the user's spoken reply in context (without rigid keyword guessing):
            - "APPROVE": User is granting permission / agreeing to proceed with the asked step.
            - "DECLINE_STEP": User is declining this specific step or saying not to do this risky action (or telling you to stand by without starting a new task).
            - "PAUSE_AGENT": User is explicitly telling TapMind AI to pause its current task.
            - "CLOSE_AGENT": **ONLY** when the user explicitly and unmistakably addresses TapMind/AI itself to shut down (e.g., "TapMind close karo", "TapMind band karo", "Hey Mind close", "khud band ho jao", "close yourself", "AI band karo"). **NEVER** return "CLOSE_AGENT" for generic "band karo", "close karo", "ads band karo", "app close karo", "popup band karo", or unclear/ambient speech!
            - "NEW_TASK_OR_INSTRUCTION": User is giving a phone task command or instruction (e.g., "ads band karo", "chrome kholo", "youtube par gaana chalao", etc.).
            Respond ONLY with valid JSON:
            {
              "intent": "APPROVE | DECLINE_STEP | PAUSE_AGENT | CLOSE_AGENT | NEW_TASK_OR_INSTRUCTION",
              "spokenHindiResponse": "100% शुद्ध देवनागरी हिंदी में छोटा जवाब",
              "extractedCommand": "User's task command if NEW_TASK_OR_INSTRUCTION"
            }
        """.trimIndent()
        val usrPrompt = """
            Question Asked by TapMind: "$questionAsked"
            Active Task Goal: "${currentTaskGoal.ifBlank { "None (Wakeup / Standby)" }}"
            User Spoken Reply: "$userSpokenReply"
        """.trimIndent()

        return try {
            val (raw, _) = callActiveAiProviderWithFailover(
                systemPrompt = sysPrompt,
                userPrompt = usrPrompt,
                maxTokens = 1024
            )
            val json = extractJsonObject(raw)
            val intentRaw = json.optString("intent", "NEW_TASK_OR_INSTRUCTION").uppercase().trim()
            val rawParsedIntent = runCatching { UserVoiceReplyIntent.valueOf(intentRaw) }
                .getOrDefault(UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION)
            val parsedIntent = if (rawParsedIntent == UserVoiceReplyIntent.CLOSE_AGENT &&
                !isExplicitSelfCloseTapMindCommand(userSpokenReply)
            ) {
                UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION
            } else {
                rawParsedIntent
            }
            VoiceReplyAiEvaluation(
                intent = parsedIntent,
                spokenHindiResponse = json.optString("spokenHindiResponse").trim(),
                extractedCommand = json.optString("extractedCommand").trim().ifBlank { userSpokenReply }
            )
        } catch (t: Throwable) {
            VoiceReplyAiEvaluation(
                intent = UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION,
                spokenHindiResponse = "",
                extractedCommand = userSpokenReply
            )
        }
    }

    /**
     * Dynamically generates 3 task-related suggestions whenever the AI pauses so the Notification Bar
     * ALWAYS shows actionable, context-aware suggestions tied to the active task, remaining milestones,
     * search keywords, and foreground app.
     */
    internal fun buildDefaultNextTaskSuggestions(
        goal: String,
        currentPackage: String,
        remainingMilestones: List<String> = emptyList(),
        searchKeywords: String = ""
    ): List<String> {
        val cleanGoal = goal.trim().removePrefix("🎙️").trim()
        val cleanKeywords = searchKeywords.trim()
        val appShortName = currentPackage.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        val result = linkedSetOf<String>()

        // 1. Add the next pending milestone(s) from the active task checklist
        remainingMilestones
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(2)
            .forEach { milestone ->
                val shortMs = if (milestone.length > 44) milestone.take(41) + "..." else milestone
                result.add("आगे बढ़ें: $shortMs")
            }

        // 2. Add task-specific suggestions based on the user's goal & search keywords
        if (cleanGoal.isNotBlank() && !cleanGoal.startsWith("Ready", ignoreCase = true)) {
            val shortGoal = if (cleanGoal.length > 36) cleanGoal.take(33) + "..." else cleanGoal
            result.add("टास्क पूरा करो: $shortGoal")
            if (cleanKeywords.isNotBlank()) {
                result.add("'$cleanKeywords' फिर से सर्च करके आगे बढ़ो")
            } else {
                result.add("स्क्रीन स्क्रॉल करके '$shortGoal' ढूँढो")
            }
            if (appShortName.isNotBlank() &&
                !currentPackage.contains("tapmind", ignoreCase = true) &&
                !currentPackage.contains("example", ignoreCase = true)
            ) {
                result.add("$appShortName में दूसरे तरीके से '$shortGoal' पूरा करो")
            } else {
                result.add("दूसरे तरीके से '$shortGoal' पूरा करो")
            }
        } else {
            result.add("पिछला टास्क वहीं से जारी रखो")
            result.add("स्क्रीन स्क्रॉल करके अगला ऑप्शन चुनें")
            result.add("होम स्क्रीन पर जाकर नया टास्क शुरू करो")
        }

        return result.take(3)
    }

    /**
     * Strict safety gate ensuring TapMind NEVER closes itself unless the user explicitly and unmistakably
     * commands TapMind / AI / itself to close (e.g. "TapMind band karo", "Hey Mind close", "khud band ho jao",
     * "close yourself", "AI band karo").
     * Generic screen commands like "ads band karo", "chrome close karo", "popup band karo", "band karo",
     * "close karo", or random ambient speech ALWAYS return `false`!
     */
    fun isExplicitSelfCloseTapMindCommand(rawText: String): Boolean {
        val cleaned = rawText
            .lowercase()
            .replace(Regex("[,!?.।;:\"'()]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isBlank()) return false

        val selfAddressTokens = listOf(
            "tapmind",
            "tap mind",
            "टैपमाइंड",
            "टैप माइंड",
            "hey mind",
            "हे माइंड",
            "assistant",
            "असिस्टेंट",
            "yourself",
            "khud ko",
            "khudko",
            "khud",
            "खुद को",
            "खुद",
            "apne aap",
            "अपने आप",
            "ai",
            "एआई",
            "mind",
            "माइंड"
        )
        val hasSelfAddress = selfAddressTokens.any { token ->
            if (token.all { it.isLetter() && it.code < 128 }) {
                Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(cleaned)
            } else {
                cleaned.contains(token)
            }
        }
        if (!hasSelfAddress) return false

        val closeActionTokens = listOf(
            "close",
            "band",
            "बंद",
            "shut down",
            "shutdown",
            "turn off",
            "power off",
            "exit",
            "kill",
            "off karo",
            "off ho",
            "बंद हो",
            "खत्म करो",
            "हटा दो",
            "band kar",
            "band ho"
        )
        val hasCloseVerb = closeActionTokens.any { token ->
            if (token.all { it.isLetter() && it.code < 128 }) {
                Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(cleaned)
            } else {
                cleaned.contains(token)
            }
        }
        if (!hasCloseVerb) return false

        // Reject if the user explicitly named a screen object/app to close (e.g. "Hey Mind ads band karo", "TapMind Chrome close karo")
        val externalTargetTokens = listOf(
            "ad", "ads", "एड", "एड्स", "ऐड", "ऐड्स",
            "popup", "pop up", "पॉपअप",
            "chrome", "क्रोम", "youtube", "यूट्यूब", "whatsapp", "व्हाट्सऐप",
            "instagram", "इंस्टाग्राम", "facebook", "फेसबुक", "settings", "सेटिंग्स",
            "alarm", "अलार्म", "wifi", "wi-fi", "वाई-फाई", "bluetooth", "ब्लूटूथ",
            "video", "वीडियो", "song", "गाना", "music", "म्यूजिक",
            "tab", "टैब", "window", "विंडो", "notification", "नोटिफिकेशन",
            "flashlight", "torch", "टॉर्च", "hotspot", "हॉटस्पॉट", "data", "डेटा"
        )
        val targetsExternalScreenThing = externalTargetTokens.any { token ->
            if (token.all { it.isLetter() && it.code < 128 }) {
                Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(cleaned)
            } else {
                cleaned.contains(token)
            }
        }
        return !targetsExternalScreenThing
    }

    internal fun extractJsonString(raw: String): String {
        val trimmed = raw.trim()
        val firstBrace = trimmed.indexOf('{')
        val lastBrace = trimmed.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return trimmed.substring(firstBrace, lastBrace + 1)
        }
        return trimmed
    }

    internal fun extractJsonObject(raw: String): JSONObject {
        return JSONObject(extractJsonString(raw))
    }
}
