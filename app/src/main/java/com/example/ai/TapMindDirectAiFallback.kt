package com.example.ai

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Unified Direct-Gemini-Key `gemini-4-live` Bidirectional WebSocket Runner.
 *
 * Strictly zero Firebase, zero Groq, and zero non-live REST chat paths.
 * Powers:
 * - Live WebSocket Connection Test (Settings)
 * - Intent Routing & Live Google Search Synthesis / Rescue
 * - Multimodal Audio Analysis (Notes PDF)
 * - Natural Male Voice Audio Synthesis (Bidi AUDIO modality)
 */
object TapMindDirectAiFallback {
    private const val TAG = "TapMindGemini4LiveWS"

    private val bidiWsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun isFirebaseReady(@Suppress("UNUSED_PARAMETER") context: Context? = null): Boolean = false

    fun hasUserDirectApiKey(): Boolean =
        AiProviderConfigStore.current().geminiProfile.orderedKeysForFailover().isNotEmpty()

    fun shouldPreferDirectUserKey(@Suppress("UNUSED_PARAMETER") context: Context? = null): Boolean = true

    fun missingSetupGuidanceHindi(): String =
        "🔑 Gemini API Key सेव नहीं है। Settings (⚙️) में अपनी Gemini Key (AIza... या AQ....) डालें — TapMind सिर्फ़ Gemini 4 Live ⚡ WebSocket पर तुरंत चलेगा!"

    internal fun buildBidiWebSocketUrls(apiKey: String): List<String> {
        val clean = apiKey.trim()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        return listOf(
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$encoded",
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent?key=$encoded"
        )
    }

    private data class BidiSessionHandle(
        val ws: WebSocket,
        val incoming: Channel<String>,
        val closeErrorRef: () -> Throwable?
    ) {
        fun closeCleanly() {
            runCatching { ws.close(1000, "done") }
            runCatching { incoming.close() }
        }
    }

    private data class WsSetupOption(
        val responseModality: String,
        val thinkingLevel: String?,
        val enableCompression: Boolean,
        val voiceName: String? = null
    )

    private suspend fun openBidiSession(
        apiKey: String,
        systemPrompt: String,
        temperature: Double,
        enableGoogleSearchTool: Boolean,
        setupOptions: List<WsSetupOption>
    ): BidiSessionHandle {
        val urls = buildBidiWebSocketUrls(apiKey)
        var lastError: Throwable? = null

        for (url in urls) {
            for (opt in setupOptions) {
                currentCoroutineContext().ensureActive()
                val channel = Channel<String>(Channel.UNLIMITED)
                val openDeferred = CompletableDeferred<Boolean>()
                var closeErr: Throwable? = null
                var ws: WebSocket? = null

                try {
                    val req = Request.Builder()
                        .url(url)
                        .header("x-goog-api-key", apiKey)
                        .build()

                    ws = bidiWsClient.newWebSocket(
                        req,
                        object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                openDeferred.complete(true)
                            }

                            override fun onMessage(webSocket: WebSocket, text: String) {
                                channel.trySend(text)
                            }

                            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                                channel.trySend(bytes.utf8())
                            }

                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                val err = IOException("Bidi WS closing ($code): $reason")
                                closeErr = err
                                if (!openDeferred.isCompleted) openDeferred.completeExceptionally(err)
                                channel.close(err)
                            }

                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                val err = IOException("Bidi WS closed ($code): $reason")
                                closeErr = err
                                if (!openDeferred.isCompleted) openDeferred.completeExceptionally(err)
                                channel.close(err)
                            }

                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                                val code = response?.code ?: 0
                                val err = IOException(
                                    "Bidi WS failure${if (code > 0) " ($code)" else ""}: ${t.message ?: response?.message ?: "network"}",
                                    t
                                )
                                closeErr = err
                                if (!openDeferred.isCompleted) openDeferred.completeExceptionally(err)
                                channel.close(err)
                            }
                        }
                    )

                    withTimeout(8_000L) { openDeferred.await() }

                    val genConfig = JSONObject().apply {
                        put("temperature", temperature)
                        put("responseModalities", JSONArray().put(opt.responseModality))
                        if (opt.thinkingLevel != null) {
                            put("thinkingConfig", JSONObject().put("thinkingLevel", opt.thinkingLevel))
                        }
                        if (opt.voiceName != null) {
                            put(
                                "speechConfig",
                                JSONObject().put(
                                    "voiceConfig",
                                    JSONObject().put(
                                        "prebuiltVoiceConfig",
                                        JSONObject().put("voiceName", opt.voiceName)
                                    )
                                )
                            )
                        }
                    }

                    val setupBody = JSONObject().apply {
                        put("model", "models/${AiProviderConfig.LIVE_MODEL_ID}")
                        put("generationConfig", genConfig)
                        if (opt.responseModality == "AUDIO" && opt.voiceName == null) {
                            put("outputAudioTranscription", JSONObject())
                        }
                        if (opt.enableCompression) {
                            put(
                                "contextWindowCompression",
                                JSONObject()
                                    .put("triggerTokens", 104_857)
                                    .put("slidingWindow", JSONObject().put("targetTokens", 52_428))
                            )
                        }
                        if (systemPrompt.isNotBlank()) {
                            put(
                                "systemInstruction",
                                JSONObject().put(
                                    "parts",
                                    JSONArray().put(JSONObject().put("text", systemPrompt))
                                )
                            )
                        }
                        if (enableGoogleSearchTool) {
                            put(
                                "tools",
                                JSONArray().put(
                                    JSONObject().put(
                                        "functionDeclarations",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("name", TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
                                                .put(
                                                    "description",
                                                    "Search live Google Search & Google News for current facts, schedules, scores, news, weather, or prices."
                                                )
                                                .put(
                                                    "parameters",
                                                    JSONObject()
                                                        .put("type", "OBJECT")
                                                        .put(
                                                            "properties",
                                                            JSONObject().put(
                                                                "query",
                                                                JSONObject()
                                                                    .put("type", "STRING")
                                                                    .put("description", "Complete English search query")
                                                            )
                                                        )
                                                        .put("required", JSONArray().put("query"))
                                                )
                                        )
                                    )
                                )
                            )
                        }
                    }

                    val frame = JSONObject().put("setup", setupBody).toString()
                    if (!ws.send(frame)) {
                        throw IOException("Failed to send Bidi setup frame")
                    }

                    withTimeout(8_000L) {
                        while (true) {
                            val recv = channel.receiveCatching()
                            if (recv.isClosed) {
                                throw recv.exceptionOrNull() ?: closeErr ?: IOException("Bidi setup rejected")
                            }
                            val raw = recv.getOrNull().orEmpty()
                            if (raw.contains("setupComplete", ignoreCase = true)) {
                                break
                            }
                        }
                    }

                    return BidiSessionHandle(
                        ws = ws,
                        incoming = channel,
                        closeErrorRef = { closeErr }
                    )
                } catch (ce: CancellationException) {
                    runCatching { ws?.close(1000, "cancelled") }
                    runCatching { channel.close() }
                    throw ce
                } catch (t: Throwable) {
                    lastError = t
                    runCatching { ws?.close(1000, "retry") }
                    runCatching { channel.close() }
                    val msgLower = t.message.orEmpty().lowercase()
                    if (msgLower.contains("401") || msgLower.contains("api key not valid") || msgLower.contains("api_key_invalid")) {
                        throw t
                    }
                }
            }
        }
        throw lastError ?: IOException("Unable to open ${AiProviderConfig.LIVE_MODEL_ID} WebSocket")
    }

    /**
     * Real Bidirectional WebSocket handshake test for Settings ("Test Gemini 4 Live WS Connection").
     * Returns `Result.success(activeSlotIndex to latencyMs)` on success.
     */
    suspend fun testGemini4LiveWebSocket(
        apiKeys: List<String>,
        selectedKeyIndex: Int = 0
    ): Result<Pair<Int, Long>> = withContext(Dispatchers.IO) {
        val cleaned = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
        if (cleaned.isEmpty()) {
            return@withContext Result.failure(IllegalStateException(missingSetupGuidanceHindi()))
        }
        val safeIdx = selectedKeyIndex.coerceIn(0, cleaned.lastIndex)
        val ordered = buildList {
            add(safeIdx to cleaned[safeIdx])
            cleaned.forEachIndexed { idx, k -> if (idx != safeIdx) add(idx to k) }
        }
        val testOptions = listOf(
            WsSetupOption("AUDIO", null, enableCompression = false),
            WsSetupOption("TEXT", null, enableCompression = false)
        )
        var lastErr: Throwable? = null
        for ((slotIdx, key) in ordered) {
            val t0 = System.currentTimeMillis()
            try {
                val handle = openBidiSession(
                    apiKey = key,
                    systemPrompt = "",
                    temperature = 0.2,
                    enableGoogleSearchTool = false,
                    setupOptions = testOptions
                )
                handle.closeCleanly()
                val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                return@withContext Result.success(slotIdx to latency)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "WS test failed on key#${slotIdx + 1}: ${t.message}")
            }
        }
        Result.failure(lastErr ?: IOException("Gemini 4 Live WebSocket test failed"))
    }

    /**
     * Generates a complete text response strictly over `gemini-4-live` Bidirectional WebSocket.
     */
    suspend fun generateTextWithUserKey(
        systemPrompt: String,
        userPrompt: String,
        enableGoogleSearch: Boolean = true,
        temperature: Double = 0.35
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val geminiKeys = AiProviderConfigStore.current().geminiProfile.orderedKeysForFailover()
        if (geminiKeys.isEmpty()) {
            throw IllegalStateException(missingSetupGuidanceHindi())
        }

        val textOptions = listOf(
            WsSetupOption("TEXT", "LOW", enableCompression = true),
            WsSetupOption("TEXT", null, enableCompression = true),
            WsSetupOption("TEXT", null, enableCompression = false),
            WsSetupOption("AUDIO", null, enableCompression = false)
        )

        var lastError: Throwable? = null
        for (key in geminiKeys) {
            currentCoroutineContext().ensureActive()
            var handle: BidiSessionHandle? = null
            try {
                handle = openBidiSession(
                    apiKey = key,
                    systemPrompt = systemPrompt,
                    temperature = temperature,
                    enableGoogleSearchTool = enableGoogleSearch,
                    setupOptions = textOptions
                )

                val userFrame = JSONObject().put(
                    "clientContent",
                    JSONObject()
                        .put(
                            "turns",
                            JSONArray().put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                            )
                        )
                        .put("turnComplete", true)
                ).toString()

                if (!handle.ws.send(userFrame)) {
                    throw IOException("Failed sending user frame over gemini-4-live WS")
                }

                val textBuffer = StringBuilder()
                val reply = withTimeout(45_000L) {
                    while (true) {
                        val recv = handle.incoming.receiveCatching()
                        if (recv.isClosed) {
                            val partial = textBuffer.toString().trim()
                            if (partial.isNotBlank()) return@withTimeout partial
                            throw recv.exceptionOrNull() ?: handle.closeErrorRef() ?: IOException("WS closed mid-turn")
                        }
                        val raw = recv.getOrNull().orEmpty()
                        if (raw.isBlank()) continue
                        val root = runCatching { JSONObject(raw) }.getOrNull() ?: continue

                        val fnCalls = root.optJSONObject("toolCall")?.optJSONArray("functionCalls")
                        if (fnCalls != null && fnCalls.length() > 0) {
                            val respArr = JSONArray()
                            for (i in 0 until fnCalls.length()) {
                                val fc = fnCalls.optJSONObject(i) ?: continue
                                val callId = fc.optString("id")
                                val fnName = fc.optString("name")
                                val args = fc.optJSONObject("args")
                                if (fnName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                                    fnName == "google_search"
                                ) {
                                    val query = args?.optString("query").orEmpty().trim().ifBlank { userPrompt }
                                    val searchRes = TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                                    respArr.put(
                                        JSONObject().apply {
                                            if (callId.isNotBlank()) put("id", callId)
                                            put("name", fnName)
                                            put(
                                                "response",
                                                JSONObject()
                                                    .put("status", if (searchRes.succeeded) "ok" else "error")
                                                    .put("query", query)
                                                    .put("results", searchRes.toToolPayloadText())
                                            )
                                        }
                                    )
                                } else {
                                    respArr.put(
                                        JSONObject().apply {
                                            if (callId.isNotBlank()) put("id", callId)
                                            put("name", fnName)
                                            put("response", JSONObject().put("status", "unsupported_tool"))
                                        }
                                    )
                                }
                            }
                            textBuffer.setLength(0)
                            val toolResp = JSONObject().put(
                                "toolResponse",
                                JSONObject().put("functionResponses", respArr)
                            ).toString()
                            handle.ws.send(toolResp)
                            continue
                        }

                        val serverContent = root.optJSONObject("serverContent") ?: continue
                        val outTrans = serverContent.optJSONObject("outputTranscription")?.optString("text").orEmpty()
                        if (outTrans.isNotEmpty()) {
                            textBuffer.append(outTrans)
                        } else {
                            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
                            if (parts != null) {
                                for (i in 0 until parts.length()) {
                                    val p = parts.optJSONObject(i) ?: continue
                                    if (p.optBoolean("thought", false)) continue
                                    val t = p.optString("text")
                                    if (t.isNotEmpty()) textBuffer.append(t)
                                }
                            }
                        }

                        if (serverContent.optBoolean("turnComplete", false)) {
                            val done = textBuffer.toString().trim()
                            if (done.isNotBlank()) return@withTimeout done
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    ""
                }

                if (reply.isNotBlank()) {
                    return@withContext reply to "${AiProviderConfig.LIVE_MODEL_ID} ⚡ WS"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "gemini-4-live WS text failed: ${t.message}")
            } finally {
                handle?.closeCleanly()
            }
        }
        throw lastError ?: IOException("${AiProviderConfig.LIVE_MODEL_ID} WebSocket request failed")
    }

    /**
     * Synthesizes natural human Male Voice audio directly over `gemini-4-live` Bidirectional WebSocket (`AUDIO` modality).
     */
    suspend fun generateMaleVoiceAudioWithUserKey(
        promptText: String,
        voiceName: String = "Charon"
    ): Pair<ByteArray, String>? = withContext(Dispatchers.IO) {
        val geminiKeys = AiProviderConfigStore.current().geminiProfile.orderedKeysForFailover()
        if (geminiKeys.isEmpty()) return@withContext null

        val audioOptions = listOf(
            WsSetupOption("AUDIO", null, enableCompression = false, voiceName = voiceName),
            WsSetupOption("AUDIO", null, enableCompression = false, voiceName = null)
        )

        for (key in geminiKeys) {
            currentCoroutineContext().ensureActive()
            var handle: BidiSessionHandle? = null
            try {
                handle = openBidiSession(
                    apiKey = key,
                    systemPrompt = "Speak naturally, warmly, and clearly in a human male voice without adding extra commentary.",
                    temperature = 0.4,
                    enableGoogleSearchTool = false,
                    setupOptions = audioOptions
                )

                val userFrame = JSONObject().put(
                    "clientContent",
                    JSONObject()
                        .put(
                            "turns",
                            JSONArray().put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("parts", JSONArray().put(JSONObject().put("text", promptText)))
                            )
                        )
                        .put("turnComplete", true)
                ).toString()

                if (!handle.ws.send(userFrame)) continue

                val pcmOut = ByteArrayOutputStream()
                var detectedMime = "audio/L16;codec=pcm;rate=24000"

                withTimeout(50_000L) {
                    while (true) {
                        val recv = handle.incoming.receiveCatching()
                        if (recv.isClosed) break
                        val raw = recv.getOrNull().orEmpty()
                        if (raw.isBlank()) continue
                        val root = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                        val serverContent = root.optJSONObject("serverContent") ?: continue
                        val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
                        if (parts != null) {
                            for (i in 0 until parts.length()) {
                                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                                val b64 = inline.optString("data").trim()
                                val mime = inline.optString("mimeType")
                                if (mime.isNotBlank()) detectedMime = mime
                                if (b64.isNotBlank()) {
                                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                                    if (bytes.isNotEmpty()) pcmOut.write(bytes)
                                }
                            }
                        }
                        if (serverContent.optBoolean("turnComplete", false)) {
                            break
                        }
                    }
                }

                val totalBytes = pcmOut.toByteArray()
                if (totalBytes.isNotEmpty()) {
                    return@withContext totalBytes to detectedMime
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "gemini-4-live WS audio TTS failed: ${t.message}")
            } finally {
                handle?.closeCleanly()
            }
        }
        null
    }

    /**
     * Analyzes an audio recording directly over `gemini-4-live` Bidirectional WebSocket for Notes PDF.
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
        val options = listOf(
            WsSetupOption("TEXT", null, enableCompression = true),
            WsSetupOption("TEXT", null, enableCompression = false),
            WsSetupOption("AUDIO", null, enableCompression = false)
        )
        val sendModes = if (audioBytes.size > 240_000) listOf(true) else listOf(true, false)

        var lastErr: Throwable? = null
        for (key in geminiKeys) {
            currentCoroutineContext().ensureActive()
            for (sendViaRealtimeInput in sendModes) {
                var handle: BidiSessionHandle? = null
                try {
                    handle = openBidiSession(
                        apiKey = key,
                        systemPrompt = "",
                        temperature = 0.25,
                        enableGoogleSearchTool = false,
                        setupOptions = options
                    )

                    if (sendViaRealtimeInput) {
                        val rawChunkSize = 180_000
                        var offset = 0
                        while (offset < audioBytes.size) {
                            currentCoroutineContext().ensureActive()
                            val end = minOf(offset + rawChunkSize, audioBytes.size)
                            val chunkB64 = Base64.encodeToString(audioBytes, offset, end - offset, Base64.NO_WRAP)
                            val mediaFrame = JSONObject().put(
                                "realtimeInput",
                                JSONObject().put(
                                    "mediaChunks",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("mimeType", mimeType)
                                            .put("data", chunkB64)
                                    )
                                )
                            ).toString()
                            if (!handle.ws.send(mediaFrame)) {
                                throw IOException("Failed sending audio chunk over WS")
                            }
                            offset = end
                        }

                        val promptFrame = JSONObject().put(
                            "clientContent",
                            JSONObject()
                                .put(
                                    "turns",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("role", "user")
                                            .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                                    )
                                )
                                .put("turnComplete", true)
                        ).toString()
                        if (!handle.ws.send(promptFrame)) {
                            throw IOException("Failed sending prompt frame over WS")
                        }
                    } else {
                        val combinedFrame = JSONObject().put(
                            "clientContent",
                            JSONObject()
                                .put(
                                    "turns",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("role", "user")
                                            .put(
                                                "parts",
                                                JSONArray().apply {
                                                    put(
                                                        JSONObject().put(
                                                            "inlineData",
                                                            JSONObject()
                                                                .put("mimeType", mimeType)
                                                                .put("data", b64Audio)
                                                        )
                                                    )
                                                    put(JSONObject().put("text", prompt))
                                                }
                                            )
                                    )
                                )
                                .put("turnComplete", true)
                        ).toString()
                        if (!handle.ws.send(combinedFrame)) {
                            throw IOException("Failed sending audio+prompt frame over WS")
                        }
                    }

                    val textBuffer = StringBuilder()
                    val resultText = withTimeout(60_000L) {
                        while (true) {
                            val recv = handle.incoming.receiveCatching()
                            if (recv.isClosed) {
                                val partial = textBuffer.toString().trim()
                                if (partial.isNotBlank()) return@withTimeout partial
                                throw recv.exceptionOrNull() ?: handle.closeErrorRef() ?: IOException("WS closed during audio analysis")
                            }
                            val raw = recv.getOrNull().orEmpty()
                            if (raw.isBlank()) continue
                            val root = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                            val serverContent = root.optJSONObject("serverContent") ?: continue

                            val outTrans = serverContent.optJSONObject("outputTranscription")?.optString("text").orEmpty()
                            if (outTrans.isNotEmpty()) {
                                textBuffer.append(outTrans)
                            } else {
                                val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
                                if (parts != null) {
                                    for (i in 0 until parts.length()) {
                                        val p = parts.optJSONObject(i) ?: continue
                                        if (p.optBoolean("thought", false)) continue
                                        val t = p.optString("text")
                                        if (t.isNotEmpty()) textBuffer.append(t)
                                    }
                                }
                            }

                            if (serverContent.optBoolean("turnComplete", false)) {
                                val done = textBuffer.toString().trim()
                                if (done.isNotBlank()) return@withTimeout done
                            }
                        }
                        @Suppress("UNREACHABLE_CODE")
                        ""
                    }

                    if (resultText.isNotBlank()) {
                        return@withContext resultText to "${AiProviderConfig.LIVE_MODEL_ID} ⚡ WS"
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "gemini-4-live audio analysis attempt (realtime=$sendViaRealtimeInput) failed: ${t.message}")
                } finally {
                    handle?.closeCleanly()
                }
            }
        }
        throw IllegalStateException("Notes audio analysis failed over ${AiProviderConfig.LIVE_MODEL_ID} WS: ${lastErr?.message ?: "Check Gemini API key"}")
    }
}
