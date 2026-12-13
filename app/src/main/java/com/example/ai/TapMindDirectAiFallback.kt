package com.example.ai

import android.content.Context
import android.util.Base64
import android.util.Log
import com.google.firebase.FirebaseApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Unified Direct-API-Key & Firebase-Safety Router for TapMind.
 *
 * Guarantees that EVERY feature (Normal AI, Intent Router, Live Google Search, Notes PDF,
 * and Gemini Natural Male Voice TTS) works smoothly on real phones even when:
 * 1. The user entered their own Gemini (`AIza...`/`AQ.`) or Groq (`gsk_...`) API key in Settings, OR
 * 2. The APK was built on GitHub Actions without `app/google-services.json` (so Firebase is not initialized).
 */
object TapMindDirectAiFallback {
    private const val TAG = "TapMindDirectAI"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Safely checks whether FirebaseApp is initialized in this process without EVER throwing
     * `IllegalStateException: Default FirebaseApp is not initialized`.
     */
    fun isFirebaseReady(context: Context? = null): Boolean {
        return runCatching {
            if (context != null) {
                if (FirebaseApp.getApps(context.applicationContext).isEmpty()) {
                    FirebaseApp.initializeApp(context.applicationContext) != null
                } else {
                    true
                }
            } else {
                FirebaseApp.getInstance() != null
            }
        }.getOrDefault(false)
    }

    /**
     * Returns true when the user has configured a direct Gemini or Groq API key in Settings.
     */
    fun hasUserDirectApiKey(): Boolean {
        val cfg = AiProviderConfigStore.current()
        return cfg.geminiProfile.orderedKeysForFailover().isNotEmpty() ||
            cfg.groqProfile.orderedKeysForFailover().isNotEmpty()
    }

    /**
     * Returns true when requests should prefer direct HTTPS user-key routing
     * (either the user explicitly saved an API key in Settings, or Firebase isn't initialized).
     */
    fun shouldPreferDirectUserKey(context: Context? = null): Boolean {
        val cfg = AiProviderConfigStore.current()
        val endpoint = AiProviderConfigStore.resolveEndpoint(cfg)
        if (endpoint.useGeminiDirectApiKey || endpoint.useGroqLivePipe) {
            if (endpoint.apiKeys.any { it.isNotBlank() }) return true
        }
        return !isFirebaseReady(context)
    }

    fun missingSetupGuidanceHindi(): String {
        return "⚙️ Firebase config इस APK में शामिल नहीं है। ऊपर दायें कोने में Settings (⚙️) खोलें और अपनी Gemini (AIza...) या Groq (gsk_...) API Key सेव करें — फिर तुरंत बिना किसी एरर के AI चलने लगेगा!"
    }

    /**
     * Generates a complete text response using the user's saved Gemini API key(s) or Groq API key(s)
     * with ZERO token limits and optional native Google Search grounding.
     */
    suspend fun generateTextWithUserKey(
        systemPrompt: String,
        userPrompt: String,
        enableGoogleSearch: Boolean = true,
        temperature: Double = 0.35
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val cfg = AiProviderConfigStore.current()
        val activeMode = cfg.mode
        val geminiKeys = cfg.geminiProfile.orderedKeysForFailover()
        val groqKeys = cfg.groqProfile.orderedKeysForFailover()

        if (geminiKeys.isEmpty() && groqKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }

        val tryOrder = if (activeMode == AiProviderMode.GROQ_LIVE_PIPE) {
            listOf("GROQ", "GEMINI")
        } else {
            listOf("GEMINI", "GROQ")
        }

        var lastError: Throwable? = null
        for (provider in tryOrder) {
            try {
                when (provider) {
                    "GEMINI" -> if (geminiKeys.isNotEmpty()) {
                        return@withContext callGeminiDirectText(
                            keys = geminiKeys,
                            preferredModel = cfg.geminiProfile.selectedModel,
                            cachedModels = cfg.geminiProfile.cachedFetchedModels,
                            systemPrompt = systemPrompt,
                            userPrompt = userPrompt,
                            enableGoogleSearch = enableGoogleSearch,
                            temperature = temperature
                        )
                    }
                    "GROQ" -> if (groqKeys.isNotEmpty()) {
                        return@withContext callGroqDirectText(
                            keys = groqKeys,
                            preferredModel = cfg.groqProfile.selectedModel,
                            cachedModels = cfg.groqProfile.cachedFetchedModels,
                            systemPrompt = systemPrompt,
                            userPrompt = userPrompt,
                            temperature = temperature
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "Direct provider $provider failed: ${t.message}")
            }
        }
        throw IllegalStateException(
            "API Key connection error: ${lastError?.message?.take(180) ?: "Check API key & internet"}"
        )
    }

    /**
     * Synthesizes natural human Male Voice audio directly via Gemini TTS REST API when using a direct Gemini key.
     */
    suspend fun generateMaleVoiceAudioWithUserKey(
        promptText: String,
        voiceName: String = "Charon"
    ): Pair<ByteArray, String>? = withContext(Dispatchers.IO) {
        val geminiKeys = AiProviderConfigStore.current().geminiProfile.orderedKeysForFailover()
        if (geminiKeys.isEmpty()) return@withContext null

        val ttsModels = listOf(
            "gemini-2.5-flash-preview-tts",
            "gemini-3.1-flash-tts-preview"
        )
        for (key in geminiKeys) {
            if (GeminiDirectKeyLiveEngine.isVertexExpressOnlyKey(key)) continue
            for (modelId in ttsModels) {
                currentCoroutineContext().ensureActive()
                try {
                    val encodedKey = URLEncoder.encode(key, "UTF-8")
                    val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent?key=$encodedKey"
                    val payload = JSONObject().apply {
                        put(
                            "contents",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("role", "user")
                                    put("parts", JSONArray().put(JSONObject().apply { put("text", promptText) }))
                                }
                            )
                        )
                        put(
                            "generationConfig",
                            JSONObject().apply {
                                put("responseModalities", JSONArray().put("AUDIO"))
                                put(
                                    "speechConfig",
                                    JSONObject().apply {
                                        put(
                                            "voiceConfig",
                                            JSONObject().apply {
                                                put(
                                                    "prebuiltVoiceConfig",
                                                    JSONObject().apply { put("voiceName", voiceName) }
                                                )
                                            }
                                        )
                                    }
                                )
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
                        if (!resp.isSuccessful || raw.isBlank()) return@use
                        val root = JSONObject(raw)
                        val parts = root.optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts") ?: return@use
                        for (i in 0 until parts.length()) {
                            val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                            val dataB64 = inline.optString("data").trim()
                            val mime = inline.optString("mimeType").ifBlank { "audio/L16;codec=pcm;rate=24000" }
                            if (dataB64.isNotBlank()) {
                                val bytes = Base64.decode(dataB64, Base64.DEFAULT)
                                if (bytes.isNotEmpty()) {
                                    return@withContext bytes to mime
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Direct Gemini TTS failed on $modelId: ${t.message}")
                }
            }
        }
        null
    }

    /**
     * Analyzes an audio recording directly via Gemini multimodal REST API for Notes PDF when using a direct key.
     */
    suspend fun analyzeAudioWithUserKey(
        audioBytes: ByteArray,
        mimeType: String,
        prompt: String
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val geminiKeys = AiProviderConfigStore.current().geminiProfile.orderedKeysForFailover()
        if (geminiKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }
        val b64Audio = Base64.encodeToString(audioBytes, Base64.NO_WRAP)
        val candidates = buildList {
            val selected = AiProviderConfigStore.current().geminiProfile.selectedModel
            if (selected.isNotBlank() && !GeminiDirectKeyLiveEngine.isBidiOnlyModel(selected)) add(selected)
            add("gemini-2.5-flash")
            add("gemini-2.5-flash-lite")
            add("gemini-2.0-flash")
        }.distinct()

        var lastErr: Throwable? = null
        for (key in geminiKeys) {
            for (modelId in candidates) {
                currentCoroutineContext().ensureActive()
                try {
                    val endpoints = GeminiDirectKeyLiveEngine.buildGenerateEndpoints(key, modelId)
                    for (url in endpoints) {
                        val payload = JSONObject().apply {
                            put(
                                "contents",
                                JSONArray().put(
                                    JSONObject().apply {
                                        put("role", "user")
                                        put(
                                            "parts",
                                            JSONArray().apply {
                                                put(
                                                    JSONObject().apply {
                                                        put(
                                                            "inlineData",
                                                            JSONObject().apply {
                                                                put("mimeType", mimeType)
                                                                put("data", b64Audio)
                                                            }
                                                        )
                                                    }
                                                )
                                                put(JSONObject().apply { put("text", prompt) })
                                            }
                                        )
                                    }
                                )
                            )
                            put("generationConfig", JSONObject().apply { put("temperature", 0.25) })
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
                                val text = extractGeminiCandidateText(raw)
                                if (text.isNotBlank()) {
                                    return@withContext text to "$modelId (Direct API)"
                                }
                            }
                            lastErr = IOException("HTTP ${resp.code} ($modelId): ${raw.take(160)}")
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastErr = t
                }
            }
        }
        throw IllegalStateException("Notes audio analysis failed: ${lastErr?.message ?: "Check Gemini API key"}")
    }

    private suspend fun callGeminiDirectText(
        keys: List<String>,
        preferredModel: String,
        cachedModels: List<String>,
        systemPrompt: String,
        userPrompt: String,
        enableGoogleSearch: Boolean,
        temperature: Double
    ): Pair<String, String> {
        val candidates = buildList {
            if (preferredModel.isNotBlank() && !GeminiDirectKeyLiveEngine.isBidiOnlyModel(preferredModel)) {
                add(preferredModel)
            }
            addAll(cachedModels.filter { !GeminiDirectKeyLiveEngine.isBidiOnlyModel(it) })
            add("gemini-2.5-flash")
            add("gemini-2.5-flash-lite")
            add("gemini-2.0-flash")
        }.distinct()

        var lastError: Throwable? = null
        for (key in keys) {
            var moveToNextKey = false
            for (modelId in candidates) {
                if (moveToNextKey) break
                val endpoints = GeminiDirectKeyLiveEngine.buildGenerateEndpoints(key, modelId)
                val searchModes = if (enableGoogleSearch) listOf(true, false) else listOf(false)
                for (baseUrl in endpoints) {
                    if (moveToNextKey) break
                    for (useSearch in searchModes) {
                        if (moveToNextKey) break
                        currentCoroutineContext().ensureActive()
                        try {
                            val encodedKey = URLEncoder.encode(key, "UTF-8")
                            val finalUrl = if (baseUrl.contains("?")) "$baseUrl&key=$encodedKey" else "$baseUrl?key=$encodedKey"
                            val payload = JSONObject().apply {
                                if (systemPrompt.isNotBlank()) {
                                    put(
                                        "systemInstruction",
                                        JSONObject().apply {
                                            put("parts", JSONArray().put(JSONObject().apply { put("text", systemPrompt) }))
                                        }
                                    )
                                }
                                put(
                                    "contents",
                                    JSONArray().put(
                                        JSONObject().apply {
                                            put("role", "user")
                                            put("parts", JSONArray().put(JSONObject().apply { put("text", userPrompt) }))
                                        }
                                    )
                                )
                                if (useSearch) {
                                    put(
                                        "tools",
                                        JSONArray().put(JSONObject().apply { put("google_search", JSONObject()) })
                                    )
                                }
                                put("generationConfig", JSONObject().apply { put("temperature", temperature) })
                            }.toString()

                            val req = Request.Builder()
                                .url(finalUrl)
                                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                                .header("x-goog-api-key", key)
                                .header("Content-Type", "application/json")
                                .build()

                            httpClient.newCall(req).execute().use { resp ->
                                val raw = resp.body?.string().orEmpty()
                                if (resp.isSuccessful && raw.isNotBlank()) {
                                    val text = extractGeminiCandidateText(raw)
                                    if (text.isNotBlank()) {
                                        return text to "$modelId (Direct API)"
                                    }
                                }
                                lastError = IOException("HTTP ${resp.code} ($modelId): ${raw.take(180)}")
                                val lower = raw.lowercase()
                                if (resp.code == 401 || resp.code == 403 ||
                                    lower.contains("api_key_invalid") || lower.contains("api key not valid")
                                ) {
                                    moveToNextKey = true
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            lastError = t
                        }
                    }
                }
            }
        }
        throw lastError ?: IOException("Gemini API request failed")
    }

    private suspend fun callGroqDirectText(
        keys: List<String>,
        preferredModel: String,
        cachedModels: List<String>,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double
    ): Pair<String, String> {
        val candidates = buildList {
            if (preferredModel.isNotBlank()) add(preferredModel)
            addAll(cachedModels)
            add("llama-3.3-70b-versatile")
            add("llama-3.1-8b-instant")
        }.distinct()

        var lastError: Throwable? = null
        for (key in keys) {
            var moveToNextKey = false
            for (modelId in candidates) {
                if (moveToNextKey) break
                currentCoroutineContext().ensureActive()
                try {
                    val messages = JSONArray().apply {
                        if (systemPrompt.isNotBlank()) {
                            put(JSONObject().apply { put("role", "system"); put("content", systemPrompt) })
                        }
                        put(JSONObject().apply { put("role", "user"); put("content", userPrompt) })
                    }
                    val payload = JSONObject().apply {
                        put("model", modelId)
                        put("messages", messages)
                        put("temperature", temperature)
                    }.toString()

                    val req = Request.Builder()
                        .url("${AiProviderConfig.GROQ_BASE_URL}/chat/completions")
                        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                        .header("Authorization", "Bearer $key")
                        .header("Content-Type", "application/json")
                        .build()

                    httpClient.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (resp.isSuccessful && raw.isNotBlank()) {
                            val root = JSONObject(raw)
                            val content = root.optJSONArray("choices")
                                ?.optJSONObject(0)
                                ?.optJSONObject("message")
                                ?.optString("content")
                                .orEmpty()
                                .trim()
                            if (content.isNotBlank()) {
                                return content to "$modelId (Groq API)"
                            }
                        }
                        lastError = IOException("HTTP ${resp.code} ($modelId): ${raw.take(180)}")
                        if (resp.code == 401 || resp.code == 403) {
                            moveToNextKey = true
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastError = t
                }
            }
        }
        throw lastError ?: IOException("Groq API request failed")
    }

    private fun extractGeminiCandidateText(rawJson: String): String {
        val root = JSONObject(rawJson)
        val parts = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return ""
        return buildString {
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                val t = p.optString("text")
                if (t.isNotBlank()) append(t)
            }
        }.trim()
    }
}
