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
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class GeminiFetchModelsResult(
    val models: List<String>,
    val activeKeyIndex: Int,
    val sourceLabel: String
)

/**
 * Dedicated Persistent Bidirectional Live WebSocket Tunnel for **Task Mode**.
 *
 * Strictly locked to:
 * - Direct Gemini API Key(s) (`AIza...` / `AQ....`) — ZERO Firebase, ZERO Groq, ZERO REST chat!
 * - Single Model: `gemini-4-live` over `BidiGenerateContent` WebSocket.
 * - Permanent Tunnel: Connects ONCE on tap OR auto-pairs on first Task message, stays open
 *   across tasks, waits, and steps, and transparently re-pairs on `goAway` or socket drop
 *   without ever disconnecting on its own until explicit Stop/Disconnect!
 */
class GeminiDirectKeyLiveEngine(
    apiKeys: List<String>,
    selectedKeyIndex: Int = 0,
    @Suppress("UNUSED_PARAMETER") preferredModel: String = AiProviderConfig.LIVE_MODEL_ID,
    @Suppress("UNUSED_PARAMETER") private val preferLiveWebSocket: Boolean = true,
    private val onActiveKeyRotated: (Int) -> Unit = {}
) : LiveAgentPipe {

    private val cleanKeys: List<String> = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
    private val mutex = Mutex()
    private val deadKeyIndices = mutableSetOf<Int>()

    @Volatile
    private var activeKeyIndex: Int = if (cleanKeys.isEmpty()) 0 else selectedKeyIndex.coerceIn(0, cleanKeys.lastIndex)

    @Volatile
    private var activeWorkingModel: String = PRIMARY_LIVE_MODEL

    val connectedModel: String
        get() = bidiConnectedModel.ifBlank { activeWorkingModel }

    @Volatile
    private var lastUserPromptText: String = ""

    @Volatile
    private var lastTurnObservationText: String = ""

    @Volatile
    private var lastTurnBitmap: Bitmap? = null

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

    @Volatile
    var onLiveSearchStatus: ((String) -> Unit)? = null

    override val pipeLabel: String = "Gemini 4 Live ⚡ WS"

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
            bidiCloseError == null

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
            throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
        }

        // Reuse live socket immediately if already paired and healthy
        if (isConnected &&
            bidiWebSocket != null &&
            bidiCloseError == null &&
            !bidiNeedsReconnect &&
            bidiConnectedModel == PRIMARY_LIVE_MODEL
        ) {
            return@withLock connectLatencyMs.coerceAtLeast(1L)
        }

        val t0 = System.currentTimeMillis()
        lastUserPromptText = ""
        lastTurnObservationText = ""
        lastTurnBitmap = null
        closeBidiWebSocketLocked()
        deadKeyIndices.clear()

        val orderedKeyIndices = buildOrderedKeyIndices()
        var lastErr: Throwable? = null
        var connectedKeyIdx = -1

        for (keyIdx in orderedKeyIndices) {
            val apiKey = cleanKeys[keyIdx]
            try {
                ensureBidiWebSocketConnectedLocked(apiKey, PRIMARY_LIVE_MODEL)
                connectedKeyIdx = keyIdx
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (auth: AuthFailException) {
                deadKeyIndices.add(keyIdx)
                lastErr = auth
                closeBidiWebSocketLocked()
            } catch (t: Throwable) {
                lastErr = t
                closeBidiWebSocketLocked()
                Log.w(TAG, "Task Mode $PRIMARY_LIVE_MODEL WS connect failed on Key#${keyIdx + 1}: ${t.message}")
            }
        }

        if (connectedKeyIdx < 0) {
            throw IllegalStateException(
                "Task Mode $PRIMARY_LIVE_MODEL WebSocket connect failed: ${lastErr?.message ?: "Check Gemini API key"}",
                lastErr
            )
        }

        if (connectedKeyIdx != activeKeyIndex) {
            activeKeyIndex = connectedKeyIdx
            onActiveKeyRotated(activeKeyIndex)
        }

        activeWorkingModel = PRIMARY_LIVE_MODEL
        isConnected = true
        connectLatencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        Log.i(
            TAG,
            "Task Mode $PRIMARY_LIVE_MODEL Live WS CONNECTED (keySlot=#${activeKeyIndex + 1}/${cleanKeys.size}) in ${connectLatencyMs}ms"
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
        val isLightweightChatTurn = compactUi.isBlank() && compactApps.isBlank() && screenshotBitmap == null
        val initialText = if (isLightweightChatTurn) {
            buildString {
                append("USER_COMMAND: \"$goal\"\n")
                if (recentChatContext.isNotBlank()) append("RECENT_CHAT:\n${recentChatContext.take(4000)}\n")
                append("INSTRUCTION: Answer naturally & quickly in clean Hindi/Hinglish/English using `chat_reply(replyHindi)` (or call `web_search_live(query)` first if live news/facts are needed). Do NOT create UI milestones for normal chat.")
            }
        } else {
            buildString {
                append("USER_COMMAND: \"$goal\"\n")
                append("CURRENT_APP: $currentPackage | PLAY_STORE: $isPlayStoreInstalled\n")
                if (recentChatContext.isNotBlank()) append("RECENT_CHAT:\n${recentChatContext.take(4000)}\n")
                if (savedFieldsSummary.isNotBlank()) append("SAVED_USER_FIELDS:\n${savedFieldsSummary.take(8000)}\n")
                if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP:\n${liveOtpsAndNotifs.take(4000)}\n")
                if (compactApps.isNotBlank()) append("INSTALLED_APPS:\n$compactApps\n")
                append("CURRENT_SCREEN_UI:\n$compactUi\n")
                append("INSTRUCTION: Call ONE tool right now: chat_reply | request_upfront_inputs | execute_actions (include ordered `milestones` + `successCriteria` for multi-step UI tasks) | place_call | send_sms_message | device_clipboard | web_search_live | wait_and_watch.")
            }
        }
        lastUserPromptText = initialText
        lastTurnObservationText = initialText
        lastTurnBitmap = screenshotBitmap

        // Clear any leftover tool state from a prior finished task so Turn 1 sends clean clientContent
        val prevId = bidiPendingCallId
        val prevName = bidiPendingCallName
        if (!prevId.isNullOrBlank() && !prevName.isNullOrBlank()) {
            sendToolAckLocked(prevId, prevName, "{\"status\":\"new_task_started\"}")
            bidiPendingCallId = null
            bidiPendingCallName = null
        }

        // Drain any stale idle server frames on the reused persistent socket
        val ch = bidiIncoming
        if (ch != null) {
            while (ch.tryReceive().isSuccess) {
                // discard stale frame
            }
        }

        return@withLock executeGeminiLiveWsTurnLocked(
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
        val updateText = buildString {
            append("ORIGINAL_USER_GOAL: \"$goal\"\n")
            append("STEP #$stepNumber | APP: $currentPackage | MECH_OK: $lastStepSucceeded\n")
            append("GROUND_TRUTH_DIFF: ${lastActionOutcome.take(4000)}\n")
            if (checklistProgress.isNotBlank()) append("LIVE_PLAN_CHECKLIST:\n${checklistProgress.take(6000)}\n")
            if (loopWarning.isNotBlank()) append("STUCK_ALERT: ${loopWarning.take(1500)}\n")
            if (failedElementsBlacklist.isNotEmpty()) {
                append("AVOID_FAILED: ${failedElementsBlacklist.joinToString(", ")}\n")
            }
            if (liveOtpsAndNotifs.isNotBlank()) append("NOTIFS_OTP: ${liveOtpsAndNotifs.take(4000)}\n")
            if (installedAppsSummaryIfNeeded.isNotBlank()) {
                append("INSTALLED_APPS:\n${installedAppsSummaryIfNeeded.take(MAX_GEMINI_APPS_CHARS)}\n")
            }
            append("LIVE_SCREEN_UI:\n${screenUiCompact.take(MAX_GEMINI_SCREEN_CHARS)}\n")
            append("VERIFY FIRST: Check GROUND_TRUTH_DIFF + LIVE_SCREEN_UI, set lastStepVerified + verificationNote, mark completedMilestoneIndex only if visibly done, freely addMilestones/removeMilestoneIndices, or finish_task only with visible verificationEvidence.")
        }

        lastUserPromptText = updateText
        lastTurnObservationText = updateText
        lastTurnBitmap = screenshotBitmap

        return@withLock executeGeminiLiveWsTurnLocked(
            goal = goal,
            stepNumber = stepNumber
        )
    }

    private data class BidiSetupTier(
        val mediaResolution: String?,
        val thinkingLevel: String?,
        val enableCompression: Boolean
    )

    private suspend fun executeGeminiLiveWsTurnLocked(
        goal: String,
        stepNumber: Int
    ): LiveTurnDecision = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        var lastErr: Throwable? = null

        val orderedKeyIndices = buildOrderedKeyIndices()
        if (orderedKeyIndices.isEmpty()) {
            throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
        }

        val candidateKeys = orderedKeyIndices
            .filterNot { deadKeyIndices.contains(it) }
            .ifEmpty { orderedKeyIndices }

        for (keyIdx in candidateKeys) {
            val currentKey = cleanKeys[keyIdx]
            for (attempt in 1..2) {
                try {
                    val bidiDecision = executeViaBidiWebSocket(
                        apiKey = currentKey,
                        modelId = PRIMARY_LIVE_MODEL,
                        keyIdx = keyIdx,
                        goal = goal,
                        stepNumber = stepNumber,
                        t0 = t0
                    )
                    if (keyIdx != activeKeyIndex) {
                        activeKeyIndex = keyIdx
                        onActiveKeyRotated(keyIdx)
                    }
                    activeWorkingModel = PRIMARY_LIVE_MODEL
                    isConnected = true
                    return@withContext bidiDecision
                } catch (ce: CancellationException) {
                    throw ce
                } catch (auth: AuthFailException) {
                    deadKeyIndices.add(keyIdx)
                    lastErr = auth
                    closeBidiWebSocketLocked()
                    break
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Task Mode $PRIMARY_LIVE_MODEL WS turn failed (key#${keyIdx + 1}, attempt=$attempt): ${t.message}; re-pairing tunnel...")
                    closeBidiWebSocketLocked()
                    delay(300L)
                }
            }
        }

        isConnected = false
        throw IllegalStateException(
            "Task Mode $PRIMARY_LIVE_MODEL WebSocket failed across ${cleanKeys.size} key(s): ${lastErr?.message ?: "Connection error"}",
            lastErr
        )
    }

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
                batchPrefix = "Gemini4LiveWS"
            )
        }
        if (parsedObj["actions"] is JsonArray) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "execute_actions",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "Gemini4LiveWS"
            )
        }
        if (parsedObj["fields"] is JsonArray) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "request_upfront_inputs",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "Gemini4LiveWS"
            )
        }
        if (parsedObj["replyHindi"] != null && parsedObj["actions"] == null) {
            return LivePipeProtocol.parseToolCallToLiveTurn(
                toolName = "chat_reply",
                args = parsedObj,
                roundTripMs = rtt,
                stepNumber = stepNumber,
                modelTag = modelTag,
                batchPrefix = "Gemini4LiveWS"
            )
        }
        return null
    }

    private suspend fun ensureBidiWebSocketConnectedLocked(
        apiKey: String,
        modelId: String = PRIMARY_LIVE_MODEL
    ) {
        val cleanModel = modelId.removePrefix("models/").substringAfterLast("/models/").trim().ifBlank { PRIMARY_LIVE_MODEL }
        val needsNewSocket = bidiWebSocket == null ||
            bidiCloseError != null ||
            bidiNeedsReconnect ||
            bidiConnectedModel != cleanModel ||
            bidiConnectedKey != apiKey

        if (!needsNewSocket) return

        closeBidiWebSocketLocked()
        val modalities = listOf("AUDIO", "TEXT")
        val setupTiers = listOf(
            BidiSetupTier(mediaResolution = "MEDIA_RESOLUTION_MEDIUM", thinkingLevel = null, enableCompression = true),
            BidiSetupTier(mediaResolution = "MEDIA_RESOLUTION_HIGH", thinkingLevel = null, enableCompression = true),
            BidiSetupTier(mediaResolution = null, thinkingLevel = null, enableCompression = false)
        )
        val wsUrls = TapMindDirectAiFallback.buildBidiWebSocketUrls(apiKey)
        var connected = false
        var lastConnectErr: Throwable? = null

        for (wsUrl in wsUrls) {
            for (modality in modalities) {
                for (tier in setupTiers) {
                    try {
                        openBidiWebSocketAndSetup(
                            wsUrl = wsUrl,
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
            if (connected) break
        }
        if (!connected) {
            throw lastConnectErr ?: IOException("Gemini 4 Live WebSocket setup failed ($cleanModel)")
        }
    }

    private suspend fun executeViaBidiWebSocket(
        apiKey: String,
        modelId: String,
        keyIdx: Int,
        goal: String,
        stepNumber: Int,
        t0: Long
    ): LiveTurnDecision {
        val cleanModel = modelId.removePrefix("models/").substringAfterLast("/models/").trim().ifBlank { PRIMARY_LIVE_MODEL }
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
            if (!ws.send(toolRespFrame.toString())) {
                throw IOException("Failed sending toolResponse frame on $cleanModel WS")
            }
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
            if (!ws.send(userFrame.toString())) {
                throw IOException("Failed sending clientContent frame on $cleanModel WS")
            }
        }

        var nudged = false
        val textBuffer = StringBuilder()
        return withTimeout(50_000L) {
            while (true) {
                val res = ch.receiveCatching()
                if (res.isClosed) {
                    val cause = res.exceptionOrNull() ?: bidiCloseError
                    throw cause ?: IOException("Gemini 4 Live WebSocket closed unexpectedly")
                }
                val raw = res.getOrNull() ?: continue
                val msgObj = runCatching { jsonParser.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue

                if (msgObj.containsKey("goAway")) {
                    bidiNeedsReconnect = true
                }

                val toolCallObj = msgObj["toolCall"] as? JsonObject
                val fnCalls = toolCallObj?.get("functionCalls") as? JsonArray
                if (!fnCalls.isNullOrEmpty()) {
                    val firstFn = fnCalls.firstOrNull() as? JsonObject
                    if (firstFn != null) {
                        val callId = firstFn["id"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "bidi_call_$stepNumber" }
                        val fnName = firstFn["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val argsMap = (firstFn["args"] as? JsonObject) ?: JsonObject(emptyMap())

                        // Handle live web search mid-turn over the same persistent WS tunnel!
                        if (fnName == TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH ||
                            fnName == "google_search"
                        ) {
                            val query = argsMap["query"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().ifBlank { goal }
                            onLiveSearchStatus?.invoke("🌐 Live Google Search: $query...")
                            val searchRes = TapMindLiveGoogleSearchEngine.searchLiveGoogle(query)
                            onLiveSearchStatus?.invoke("")
                            val searchResp = buildJsonObject {
                                put(
                                    "toolResponse",
                                    buildJsonObject {
                                        put(
                                            "functionResponses",
                                            buildJsonArray {
                                                add(
                                                    buildJsonObject {
                                                        put("id", callId)
                                                        put("name", fnName)
                                                        put(
                                                            "response",
                                                            buildJsonObject {
                                                                put("status", if (searchRes.succeeded) "ok" else "error")
                                                                put("query", query)
                                                                put("results", searchRes.toToolPayloadText())
                                                            }
                                                        )
                                                    }
                                                )
                                            }
                                        )
                                    }
                                )
                            }
                            ws.send(searchResp.toString())
                            continue
                        }

                        totalLiveTurns++
                        val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        val modelTag = "$cleanModel (WS Key#${keyIdx + 1} • ${rtt}ms)"

                        val isTerminalTool = fnName.equals("finish_task", ignoreCase = true) ||
                            fnName.equals("chat_reply", ignoreCase = true) ||
                            fnName.equals("pause_for_user", ignoreCase = true)

                        if (isTerminalTool) {
                            // Acknowledge terminal tool immediately so this SAME persistent WS stays clean for the next task!
                            sendToolAckLocked(callId, fnName, "{\"status\":\"acknowledged_keepalive\"}")
                            bidiPendingCallId = null
                            bidiPendingCallName = null
                        } else {
                            bidiPendingCallId = callId
                            bidiPendingCallName = fnName
                        }

                        return@withTimeout LivePipeProtocol.parseToolCallToLiveTurn(
                            toolName = fnName,
                            args = argsMap,
                            roundTripMs = rtt,
                            stepNumber = stepNumber,
                            modelTag = modelTag,
                            batchPrefix = "Gemini4LiveWS"
                        )
                    }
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
                        val modelTag = "$cleanModel (WS Key#${keyIdx + 1} • ${rtt}ms)"
                        val inlineTurn = tryParseInlineJsonResponse(combined, rtt, stepNumber, modelTag)
                        if (inlineTurn != null) {
                            totalLiveTurns++
                            return@withTimeout inlineTurn
                        }
                        if (stepNumber == 1 && combined.isNotBlank() && LivePipeProtocol.isLikelyPureConversationalGoal(goal)) {
                            totalLiveTurns++
                            return@withTimeout LiveTurnDecision(
                                decision = AgentActionDecision(
                                    thought = "Gemini 4 Live WS reply",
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
                                                                            "Do NOT reply with plain text or audio only! Call `execute_actions`, `web_search_live`, `wait_and_watch`, `request_upfront_inputs`, or `chat_reply` NOW."
                                                                        } else {
                                                                            "Do NOT reply with plain text or audio only! Based on the latest step observation, call `execute_actions`, `web_search_live`, `wait_and_watch`, `pause_for_user`, or `finish_task` NOW."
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
                                        thought = "Gemini 4 Live WS reply",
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

    private fun sendToolAckLocked(callId: String, fnName: String, payloadJson: String) {
        val ws = bidiWebSocket ?: return
        val ack = buildJsonObject {
            put(
                "toolResponse",
                buildJsonObject {
                    put(
                        "functionResponses",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("id", callId)
                                    put("name", fnName)
                                    put(
                                        "response",
                                        buildJsonObject {
                                            put("status", payloadJson)
                                        }
                                    )
                                }
                            )
                        }
                    )
                }
            )
        }
        runCatching { ws.send(ack.toString()) }
    }

    private suspend fun openBidiWebSocketAndSetup(
        wsUrl: String,
        apiKey: String,
        cleanModel: String,
        responseModality: String,
        setupTier: BidiSetupTier = BidiSetupTier("MEDIA_RESOLUTION_MEDIUM", null, true)
    ) {
        val channel = Channel<String>(Channel.UNLIMITED)
        bidiIncoming = channel
        bidiCloseError = null
        bidiNeedsReconnect = false
        bidiPendingCallId = null
        bidiPendingCallName = null

        val req = Request.Builder()
            .url(wsUrl)
            .header("x-goog-api-key", apiKey)
            .build()

        val ws = bidiWsClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val setupObj = buildJsonObject {
                        put(
                            "setup",
                            buildJsonObject {
                                put("model", "models/$cleanModel")
                                put(
                                    "generationConfig",
                                    buildJsonObject {
                                        put("temperature", 0.35)
                                        put(
                                            "responseModalities",
                                            buildJsonArray { add(JsonPrimitive(responseModality)) }
                                        )
                                        if (setupTier.mediaResolution != null) {
                                            put("mediaResolution", setupTier.mediaResolution)
                                        }
                                        if (setupTier.thinkingLevel != null) {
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
                                put("tools", GEMINI_TOOLS_SCHEMA)
                            }
                        )
                    }
                    webSocket.send(setupObj.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    channel.trySend(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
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

        withTimeout(8_000L) {
            while (true) {
                val res = channel.receiveCatching()
                if (res.isClosed) {
                    throw res.exceptionOrNull() ?: bidiCloseError ?: IOException("Bidi WS setup rejected")
                }
                val txt = res.getOrNull() ?: continue
                if (txt.contains("setupComplete", ignoreCase = true)) {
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
        onLiveSearchStatus?.invoke("")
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

    private suspend fun encodeBitmapJpeg(bitmap: Bitmap?): String? {
        if (bitmap == null || bitmap.isRecycled) return null
        return withContext(Dispatchers.Default) {
            runCatching {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                }
            }.getOrNull()
        }
    }

    override suspend fun close() {
        mutex.withLock {
            isConnected = false
            lastTurnBitmap = null
            closeBidiWebSocketLocked()
        }
    }

    companion object {
        private const val TAG = "Gemini4LiveTaskWS"
        const val PRIMARY_LIVE_MODEL = AiProviderConfig.LIVE_MODEL_ID
        private const val MAX_GEMINI_SCREEN_CHARS = 64000
        private const val MAX_GEMINI_APPS_CHARS = 32000

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

        private val bidiWsClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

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

        internal fun supportsGenerativeLanguageBidi(apiKey: String): Boolean {
            return apiKey.trim().isNotBlank()
        }

        fun isUsableDirectKeyGeminiModel(modelId: String): Boolean {
            val clean = modelId.removePrefix("models/").substringAfterLast("/models/").trim()
            return clean.equals(PRIMARY_LIVE_MODEL, ignoreCase = true) || clean.lowercase().contains("gemini")
        }

        fun isFreeTierGeminiModel(modelId: String): Boolean {
            val clean = modelId.removePrefix("models/").substringAfterLast("/models/").trim()
            val lower = clean.lowercase()
            return lower == PRIMARY_LIVE_MODEL || (lower.contains("gemini") && (lower.contains("live") || lower.contains("flash")))
        }

        internal fun isBidiOnlyModel(modelId: String): Boolean {
            val clean = modelId.removePrefix("models/").substringAfterLast("/models/").trim()
            val lower = clean.lowercase()
            return lower == PRIMARY_LIVE_MODEL ||
                lower.contains("native-audio") ||
                lower.contains("gemini-live-") ||
                lower.contains("flash-live") ||
                lower.contains("live-extended") ||
                lower.endsWith("-live") ||
                lower.contains("-live-")
        }

        fun findHighestLiveModel(models: List<String>): String? {
            return if (models.any { it.contains(PRIMARY_LIVE_MODEL, ignoreCase = true) }) {
                PRIMARY_LIVE_MODEL
            } else {
                PRIMARY_LIVE_MODEL
            }
        }

        internal fun rankDiscoveredGeminiModels(@Suppress("UNUSED_PARAMETER") rawIds: List<String>): List<String> =
            listOf(PRIMARY_LIVE_MODEL)

        internal fun buildGenerateEndpoints(@Suppress("UNUSED_PARAMETER") apiKey: String, modelId: String): List<String> {
            val cleanModel = modelId.removePrefix("models/").substringAfterLast("/models/").trim().ifBlank { PRIMARY_LIVE_MODEL }
            return TapMindDirectAiFallback.buildBidiWebSocketUrls(apiKey).ifEmpty {
                listOf("https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent")
            }
        }

        private val RETRY_AFTER_REGEX = Regex("""(?:retry|try again) in\s+([0-9]+(?:\.[0-9]+)?)\s*s""", RegexOption.IGNORE_CASE)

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

        suspend fun fetchLiveGeminiModels(
            apiKeys: List<String>,
            selectedKeyIndex: Int = 0,
            forceRefresh: Boolean = false
        ): GeminiFetchModelsResult = withContext(Dispatchers.IO) {
            val cleaned = apiKeys.map { it.trim() }.filter { it.isNotBlank() }
            if (cleaned.isEmpty()) {
                throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
            }
            val fingerprint = "${cleaned.size}:$selectedKeyIndex:${cleaned.first().takeLast(6)}"
            val now = System.currentTimeMillis()
            val cached = cachedResult
            if (!forceRefresh && cached != null && cachedKeyFingerprint == fingerprint && (now - cachedTimestampMs) < 300_000L) {
                return@withContext cached
            }

            val testOutcome = TapMindDirectAiFallback.testGemini4LiveWebSocket(cleaned, selectedKeyIndex)
            val pair = testOutcome.getOrElse { err ->
                throw IllegalStateException("Gemini 4 Live WebSocket connect failed: ${err.message}", err)
            }

            val result = GeminiFetchModelsResult(
                models = listOf(PRIMARY_LIVE_MODEL),
                activeKeyIndex = pair.first,
                sourceLabel = "Gemini 4 Live ⚡ WS (${pair.second}ms)"
            )
            cachedKeyFingerprint = fingerprint
            cachedResult = result
            cachedTimestampMs = now
            result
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
                val clean = name.removePrefix("models/").substringAfterLast("/models/").trim()
                if (clean.isNotBlank()) {
                    outIds.add(clean)
                }
            }
        }

        internal val GEMINI_TOOLS_SCHEMA: JsonArray by lazy {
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
                                        put("description", "Execute 1 or more sequential Android UI & system actions. For multi-step UI tasks on Turn 1 include ordered milestones + successCriteria. Always verify lastStepVerified on Step 2+.")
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
                                                                                                    "SWIPE",
                                                                                                    "TAP_XY",
                                                                                                    "KEY_PRESS",
                                                                                                    "OPEN_APP",
                                                                                                    "OPEN_URL",
                                                                                                    "OPEN_ACTIVITY",
                                                                                                    "DIAL_NUMBER",
                                                                                                    "SEND_SMS",
                                                                                                    "SHARE_TEXT",
                                                                                                    "CLIPBOARD_SET",
                                                                                                    "CLIPBOARD_GET",
                                                                                                    "MEDIA_CONTROL",
                                                                                                    "SYSTEM_SETTINGS",
                                                                                                    "DEVICE_UTILITY",
                                                                                                    "PEEK_NOTIFICATIONS",
                                                                                                    "INSPECT_APP",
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
                                                                                put("phoneNumber", buildJsonObject { put("type", "STRING") })
                                                                                put("pressEnter", buildJsonObject { put("type", "BOOLEAN") })
                                                                                put("direction", buildJsonObject { put("type", "STRING") })
                                                                                put("scrollSteps", buildJsonObject { put("type", "INTEGER") })
                                                                                put("x", buildJsonObject { put("type", "INTEGER") })
                                                                                put("y", buildJsonObject { put("type", "INTEGER") })
                                                                                put("x2", buildJsonObject { put("type", "INTEGER") })
                                                                                put("y2", buildJsonObject { put("type", "INTEGER") })
                                                                                put("durationMs", buildJsonObject { put("type", "INTEGER") })
                                                                                put("waitSeconds", buildJsonObject { put("type", "INTEGER") })
                                                                                put("waitUntilText", buildJsonObject { put("type", "STRING") })
                                                                                put("appNameOrPackage", buildJsonObject { put("type", "STRING") })
                                                                                put("url", buildJsonObject { put("type", "STRING") })
                                                                                put("targetLabel", buildJsonObject { put("type", "STRING") })
                                                                                put("targetViewIdName", buildJsonObject { put("type", "STRING") })
                                                                                put("activityName", buildJsonObject { put("type", "STRING") })
                                                                                put("intentAction", buildJsonObject { put("type", "STRING") })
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
                                        put("description", "Smart dynamic wait for downloads/installs/loading with zero extra AI calls and early wake when waitUntilText appears.")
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
                                        put("description", "Turn 1 ONLY: ask for missing personal info or document not in USER_COMMAND or SAVED_USER_FIELDS before starting.")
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
                                                                                put("fieldType", buildJsonObject { put("type", "STRING") })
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
                                // 7. web_search_live
                                add(
                                    buildJsonObject {
                                        put("name", TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
                                        put("description", "Search live Google Search & Google News for current facts, app workflows, schedules, scores, news, or URLs.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("query", buildJsonObject { put("type", "STRING") })
                                                    }
                                                )
                                                put("required", buildJsonArray { add(JsonPrimitive("query")) })
                                            }
                                        )
                                    }
                                )
                                // 8. place_call
                                add(
                                    buildJsonObject {
                                        put("name", "place_call")
                                        put("description", "Open Phone Dialer pre-filled with a phone number or open Dialer/Contacts for a contact name so you can inspect the screen and tap Call.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("phoneNumberOrName", buildJsonObject { put("type", "STRING") })
                                                        put("thought", buildJsonObject { put("type", "STRING") })
                                                        put("spokenHindi", buildJsonObject { put("type", "STRING") })
                                                    }
                                                )
                                                put("required", buildJsonArray { add(JsonPrimitive("phoneNumberOrName")) })
                                            }
                                        )
                                    }
                                )
                                // 9. send_sms_message
                                add(
                                    buildJsonObject {
                                        put("name", "send_sms_message")
                                        put("description", "Open Android SMS composer pre-filled for single or multiple comma/semicolon-separated phone numbers and message body.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("phoneNumber", buildJsonObject { put("type", "STRING") })
                                                        put("messageText", buildJsonObject { put("type", "STRING") })
                                                        put("thought", buildJsonObject { put("type", "STRING") })
                                                        put("spokenHindi", buildJsonObject { put("type", "STRING") })
                                                    }
                                                )
                                                put(
                                                    "required",
                                                    buildJsonArray {
                                                        add(JsonPrimitive("phoneNumber"))
                                                        add(JsonPrimitive("messageText"))
                                                    }
                                                )
                                            }
                                        )
                                    }
                                )
                                // 10. device_clipboard
                                add(
                                    buildJsonObject {
                                        put("name", "device_clipboard")
                                        put("description", "Read (mode=GET) or set (mode=SET) text on the Android system clipboard.")
                                        put(
                                            "parameters",
                                            buildJsonObject {
                                                put("type", "OBJECT")
                                                put(
                                                    "properties",
                                                    buildJsonObject {
                                                        put("mode", buildJsonObject { put("type", "STRING") })
                                                        put("text", buildJsonObject { put("type", "STRING") })
                                                        put("thought", buildJsonObject { put("type", "STRING") })
                                                        put("spokenHindi", buildJsonObject { put("type", "STRING") })
                                                    }
                                                )
                                                put("required", buildJsonArray { add(JsonPrimitive("mode")) })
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
