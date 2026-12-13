package com.example.ai

import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.FunctionDeclaration
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class LiveGoogleSearchResult(
    val query: String,
    val summaryText: String,
    val sources: List<String> = emptyList(),
    val modelUsed: String = "",
    val succeeded: Boolean = true,
    val groundedViaWeb: Boolean = false
) {
    fun toToolPayloadText(): String = buildString {
        appendLine("LIVE WEB SEARCH RESULTS FOR: \"$query\"")
        appendLine(summaryText.trim())
        if (sources.isNotEmpty()) {
            appendLine("\nVERIFIED LIVE SOURCES:")
            sources.take(5).forEach { src -> appendLine("- $src") }
        }
    }.trim()
}

data class LiveSearchRescueEvaluation(
    val needsLiveSearch: Boolean,
    val searchQuery: String = "",
    val reason: String = ""
)

data class FetchedWebSnippet(
    val title: String,
    val snippet: String,
    val source: String,
    val publishedAt: String = "",
    val url: String = ""
)

/**
 * Dual-Tier Guaranteed Live Google & Web Search Engine for BOTH Normal AI Mode and Task Mode.
 *
 * Tier 1: Firebase AI Logic native `Tool.googleSearch()` grounding (verified via real `groundingChunks`!).
 * Tier 2: Direct real-time HTTPS Live Web Search (`Google News Live RSS` + `DuckDuckGo HTML Web Search`)
 *         with real server-date awareness (immune to wrong emulator/device clocks!) + Gemini synthesis.
 *
 * Also uses non-reserved tool name `web_search_live` to prevent collisions with Gemini's reserved
 * internal `google_search` identifier inside Live WebSocket tool declarations.
 */
object TapMindLiveGoogleSearchEngine {
    private const val TAG = "TapMindLiveSearch"
    const val TOOL_NAME_WEB_SEARCH = "web_search_live"

    private data class SearchModelSlot(
        val modelId: String,
        val thinkingLevel: ThinkingLevel,
        val timeoutMs: Long
    )

    // Strictly obeys Firebase AI Logic ThinkingLevel rules:
    // - gemini-4-hydrogen & gemini-3.8-flash require ThinkingLevel.LOW (MINIMAL throws HTTP 400!)
    // - gemini-3.5-flash-lite supports ThinkingLevel.MINIMAL
    private val searchModelSlots = listOf(
        SearchModelSlot("gemini-4-hydrogen", ThinkingLevel.LOW, 16_000L),
        SearchModelSlot("gemini-3.8-flash", ThinkingLevel.LOW, 16_000L),
        SearchModelSlot("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, 18_000L)
    )

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(9, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun buildWebSearchToolDeclaration(): FunctionDeclaration {
        return FunctionDeclaration(
            name = TOOL_NAME_WEB_SEARCH,
            description = "Perform a REAL-TIME LIVE GOOGLE & WEB SEARCH to fetch today's live facts, live cricket/sports matches & scores, current news, live weather, current prices, latest events, official URLs, or up-to-date app/website steps. ALWAYS call this tool whenever live, recent, or external web information is needed!",
            parameters = mapOf(
                "query" to Schema.string(
                    description = "Clear, concise English search query for live Google/web search (e.g., 'today live cricket match schedule India', 'Delhi weather today live', 'gold rate India today', 'how to download Aadhaar card mAadhaar steps')"
                )
            ),
            optionalParameters = emptyList()
        )
    }

    /**
     * Executes guaranteed live Google/Web search:
     * 1. Tries Firebase AI Logic `Tool.googleSearch()` and verifies real `groundingChunks`.
     * 2. If Tier 1 fails or returns 0 grounding chunks (ungrounded), automatically fetches real-time
     *    Google News RSS + Web Search HTML over HTTPS and synthesizes verified live facts with Gemini!
     */
    suspend fun searchLiveGoogle(query: String): LiveGoogleSearchResult = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) {
            return@withContext LiveGoogleSearchResult(
                query = "",
                summaryText = "Empty search query.",
                succeeded = false
            )
        }

        // Tier 1: Firebase AI Logic native Tool.googleSearch() (NEVER inject device Date() which may be wrong!)
        val tier1Result = runFirebaseGoogleSearchGrounding(cleanQuery)
        if (tier1Result != null && tier1Result.succeeded && tier1Result.groundedViaWeb) {
            return@withContext tier1Result
        }

        // Tier 2: Guaranteed Real-Time HTTPS Web Fetch (Google News Live RSS + DuckDuckGo Web HTML) + Synthesis
        val tier2Result = runDirectLiveWebSearchAndSynthesize(cleanQuery)
        if (tier2Result != null && tier2Result.succeeded) {
            return@withContext tier2Result
        }

        // Last resort: if Tier 1 returned non-empty text even without chunk metadata, return it
        if (tier1Result != null && tier1Result.summaryText.isNotBlank()) {
            return@withContext tier1Result
        }

        LiveGoogleSearchResult(
            query = cleanQuery,
            summaryText = "Could not reach live web search right now. Please check internet connection.",
            succeeded = false,
            groundedViaWeb = false
        )
    }

    private suspend fun runFirebaseGoogleSearchGrounding(cleanQuery: String): LiveGoogleSearchResult? {
        val systemInstruction = """
You are a real-time Google Search research engine with full output capacity.
INSTRUCTIONS:
1. ALWAYS execute live Google Search grounding for the ACTUAL current real-world date right now on the internet (never assume a static or outdated date).
2. Return COMPLETE, factual, accurate live Google results — include every relevant detail such as full schedules/timetables, all dates & subjects, exact match names, teams, scores, temperatures, prices, official URLs, or full step-by-step instructions. Never artificially truncate useful details.
        """.trimIndent()

        if (TapMindDirectAiFallback.shouldPreferDirectUserKey() || !TapMindDirectAiFallback.isFirebaseReady()) {
            val cfg = AiProviderConfigStore.current()
            if (cfg.geminiProfile.orderedKeysForFailover().isNotEmpty()) {
                val directResult = runCatching {
                    withTimeout(22_000L) {
                        TapMindDirectAiFallback.generateTextWithUserKey(
                            systemPrompt = systemInstruction,
                            userPrompt = "Search live Google right now for: $cleanQuery",
                            enableGoogleSearch = true,
                            temperature = 0.1
                        )
                    }
                }.getOrNull()
                if (directResult != null && directResult.first.isNotBlank() &&
                    directResult.second.contains("Gemini", ignoreCase = true)
                ) {
                    val isGrounded = directResult.second.contains("Live Search", ignoreCase = true)
                    return LiveGoogleSearchResult(
                        query = cleanQuery,
                        summaryText = directResult.first.trim(),
                        sources = emptyList(),
                        modelUsed = directResult.second,
                        succeeded = isGrounded,
                        groundedViaWeb = isGrounded
                    )
                }
            }
            if (!TapMindDirectAiFallback.isFirebaseReady()) {
                // Skip Firebase tier cleanly so Tier-2 real HTTPS Live Web + Google News RSS runs immediately
                return null
            }
        }

        var bestUngroundedFallback: LiveGoogleSearchResult? = null
        for (slot in searchModelSlots) {
            currentCoroutineContext().ensureActive()
            try {
                val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
                    modelName = slot.modelId,
                    generationConfig = generationConfig {
                        temperature = 0.1f
                        thinkingConfig = thinkingConfig {
                            thinkingLevel = slot.thinkingLevel
                        }
                    },
                    tools = listOf(Tool.googleSearch()),
                    systemInstruction = content { text(systemInstruction) }
                )

                val response = withTimeout(slot.timeoutMs) {
                    model.generateContent(
                        content {
                            text("Search live Google right now for: $cleanQuery")
                        }
                    )
                }

                val answerText = response.text.orEmpty().trim()
                val sources = extractGroundingSources(response)

                if (answerText.isNotBlank() && sources.isNotEmpty()) {
                    Log.i(TAG, "Tier-1 Firebase Google Search GROUNDED via ${slot.modelId} for '$cleanQuery' (${sources.size} sources)")
                    return LiveGoogleSearchResult(
                        query = cleanQuery,
                        summaryText = answerText,
                        sources = sources,
                        modelUsed = "${slot.modelId} (Google Search)",
                        succeeded = true,
                        groundedViaWeb = true
                    )
                } else if (answerText.isNotBlank() && bestUngroundedFallback == null) {
                    Log.w(TAG, "Tier-1 ${slot.modelId} returned text with 0 grounding chunks for '$cleanQuery'; will verify via Tier-2 Live Web.")
                    bestUngroundedFallback = LiveGoogleSearchResult(
                        query = cleanQuery,
                        summaryText = answerText,
                        sources = emptyList(),
                        modelUsed = slot.modelId,
                        succeeded = false,
                        groundedViaWeb = false
                    )
                }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Tier-1 Google Search slot ${slot.modelId} timed out after ${slot.timeoutMs}ms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Tier-1 Google Search slot ${slot.modelId} failed: ${e.message}")
            }
        }
        return bestUngroundedFallback
    }

    private suspend fun runDirectLiveWebSearchAndSynthesize(cleanQuery: String): LiveGoogleSearchResult? = coroutineScope {
        val newsDeferred = async(Dispatchers.IO) { fetchGoogleNewsRss(cleanQuery) }
        val webDeferred = async(Dispatchers.IO) { fetchDuckDuckGoHtml(cleanQuery) }

        val (newsSnippets, serverDate) = newsDeferred.await()
        val webSnippets = webDeferred.await()

        val combined = (newsSnippets.take(6) + webSnippets.take(6)).distinctBy { it.title.lowercase() }
        if (combined.isEmpty()) {
            Log.w(TAG, "Tier-2 Direct Live Web returned 0 snippets for '$cleanQuery'")
            return@coroutineScope null
        }

        val sources = combined.mapNotNull { item ->
            when {
                item.source.isNotBlank() && item.title.isNotBlank() -> "${item.source}: ${item.title.take(80)}"
                item.title.isNotBlank() -> item.title.take(90)
                else -> null
            }
        }.distinct().take(6)

        val rawDigest = buildString {
            if (serverDate.isNotBlank()) {
                appendLine("REAL LIVE INTERNET DATE (HTTP Server): $serverDate")
            }
            appendLine("LIVE FETCHED WEB & GOOGLE NEWS RESULTS FOR: \"$cleanQuery\"")
            combined.forEachIndexed { idx, item ->
                append("${idx + 1}. ${item.title}")
                if (item.source.isNotBlank()) append(" [${item.source}]")
                if (item.publishedAt.isNotBlank()) append(" (${item.publishedAt})")
                appendLine()
                if (item.snippet.isNotBlank()) {
                    appendLine("   ${item.snippet.take(240)}")
                }
            }
        }.trim()

        val synthesized = synthesizeDigestWithGemini(cleanQuery, rawDigest)
        val finalSummary = synthesized.ifBlank {
            combined.take(5).joinToString("\n") { item ->
                val dateSuffix = if (item.publishedAt.isNotBlank()) " (${item.publishedAt})" else ""
                val srcSuffix = if (item.source.isNotBlank()) " - ${item.source}" else ""
                "• ${item.title}$srcSuffix$dateSuffix"
            }
        }

        Log.i(TAG, "Tier-2 Direct Live Web Search OK for '$cleanQuery' (${combined.size} live snippets, serverDate='$serverDate')")
        LiveGoogleSearchResult(
            query = cleanQuery,
            summaryText = finalSummary,
            sources = sources,
            modelUsed = "Live Web + Google News RSS",
            succeeded = true,
            groundedViaWeb = true
        )
    }

    private suspend fun synthesizeDigestWithGemini(query: String, rawDigest: String): String {
        val digestSystemPrompt =
            "You are a factual live-web research synthesizer. Using the LIVE FETCHED WEB & GOOGLE NEWS RESULTS below, extract ALL accurate, up-to-date facts that answer the user's search query completely (including full lists, dates, schedules, team names, scores, numbers, prices, or steps found in the results). Never artificially cut off useful facts."

        if (TapMindDirectAiFallback.shouldPreferDirectUserKey() || !TapMindDirectAiFallback.isFirebaseReady()) {
            if (TapMindDirectAiFallback.hasUserDirectApiKey()) {
                val direct = runCatching {
                    withTimeout(18_000L) {
                        TapMindDirectAiFallback.generateTextWithUserKey(
                            systemPrompt = digestSystemPrompt,
                            userPrompt = "SEARCH QUERY: $query\n\n$rawDigest",
                            enableGoogleSearch = false,
                            temperature = 0.1
                        ).first.trim()
                    }
                }.getOrDefault("")
                if (direct.isNotBlank()) return direct
            }
            if (!TapMindDirectAiFallback.isFirebaseReady()) return ""
        }

        val slots = listOf(
            SearchModelSlot("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, 10_000L),
            SearchModelSlot("gemini-4-hydrogen", ThinkingLevel.LOW, 12_000L)
        )
        for (slot in slots) {
            currentCoroutineContext().ensureActive()
            try {
                val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
                    modelName = slot.modelId,
                    generationConfig = generationConfig {
                        temperature = 0.1f
                        thinkingConfig = thinkingConfig {
                            thinkingLevel = slot.thinkingLevel
                        }
                    },
                    systemInstruction = content {
                        text(
                            "You are a factual live-web research synthesizer. Using the LIVE FETCHED WEB & GOOGLE NEWS RESULTS below, extract ALL accurate, up-to-date facts that answer the user's search query completely (including full lists, dates, schedules, team names, scores, numbers, prices, or steps found in the results). Never artificially cut off useful facts."
                        )
                    }
                )
                val response = withTimeout(slot.timeoutMs) {
                    model.generateContent(
                        content {
                            text("SEARCH QUERY: $query\n\n$rawDigest")
                        }
                    )
                }
                val text = response.text.orEmpty().trim()
                if (text.isNotBlank()) return text
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Tier-2 synthesis slot ${slot.modelId} warning: ${e.message}")
            }
        }
        return ""
    }

    /**
     * Zero-hardcoding AI rescue gate: dynamically checks whether a Live WebSocket draft reply
     * failed to answer a real-time/live/detailed web question (including follow-ups like "tum btao"
     * using recent conversation context!), and if so returns the optimal English search query!
     */
    suspend fun evaluateIfReplyNeedsLiveWebRescue(
        userMessage: String,
        draftReply: String,
        recentConversation: String = ""
    ): LiveSearchRescueEvaluation = withContext(Dispatchers.IO) {
        val cleanUser = userMessage.trim()
        val cleanDraft = draftReply.trim()
        if (cleanUser.isBlank() || cleanDraft.isBlank()) {
            return@withContext LiveSearchRescueEvaluation(needsLiveSearch = false)
        }

        val contextBlock = if (recentConversation.isNotBlank()) {
            "RECENT_CONVERSATION_CONTEXT:\n${recentConversation.takeLast(1200)}\n\n"
        } else ""

        val prompt = """
Analyze RECENT_CONVERSATION_CONTEXT (if provided), USER_MESSAGE, and AI_DRAFT_REPLY.
Determine if AI_DRAFT_REPLY FAILED to provide requested real-time, live, current, or detailed factual web information (for example: apologized, said it cannot guess, said live info is unavailable, told the user to check an official website or sports/news app, or refused a full list/schedule/timetable that can be looked up live on the web).

Return ONLY strict JSON:
{"needsLiveSearch": true or false, "searchQuery": "clear English Google search query resolving any follow-up pronouns from recent conversation", "reason": "short reason"}

Rules:
- If USER_MESSAGE is a short follow-up (like "tum btao jo bhi ho", "poora btao", "complete list do"), use RECENT_CONVERSATION_CONTEXT to understand the exact topic and build a complete English searchQuery!
- If AI_DRAFT_REPLY already gave a complete, concrete, helpful answer, set "needsLiveSearch": false.
- If USER_MESSAGE is pure casual greeting, personal chat, math, or coding already answered properly, set "needsLiveSearch": false.
- If AI_DRAFT_REPLY deferred to external websites/apps or refused live/schedule/current facts, set "needsLiveSearch": true.

${contextBlock}USER_MESSAGE: $cleanUser
AI_DRAFT_REPLY: $cleanDraft
        """.trimIndent()

        if (TapMindDirectAiFallback.shouldPreferDirectUserKey() || !TapMindDirectAiFallback.isFirebaseReady()) {
            if (TapMindDirectAiFallback.hasUserDirectApiKey()) {
                val direct = runCatching {
                    withTimeout(10_000L) {
                        TapMindDirectAiFallback.generateTextWithUserKey(
                            systemPrompt = "Return ONLY strict JSON matching the requested schema.",
                            userPrompt = prompt,
                            enableGoogleSearch = false,
                            temperature = 0.0
                        ).first
                    }
                }.getOrNull()
                val parsed = direct?.let { parseRescueEvaluationJson(it) }
                if (parsed != null) return@withContext parsed
            }
            if (!TapMindDirectAiFallback.isFirebaseReady()) {
                return@withContext LiveSearchRescueEvaluation(needsLiveSearch = false)
            }
        }

        val slots = listOf(
            SearchModelSlot("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, 7_000L),
            SearchModelSlot("gemini-4-hydrogen", ThinkingLevel.LOW, 9_000L)
        )
        for (slot in slots) {
            currentCoroutineContext().ensureActive()
            try {
                val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
                    modelName = slot.modelId,
                    generationConfig = generationConfig {
                        temperature = 0.0f
                        responseMimeType = "application/json"
                        thinkingConfig = thinkingConfig {
                            thinkingLevel = slot.thinkingLevel
                        }
                    }
                )
                val response = withTimeout(slot.timeoutMs) {
                    model.generateContent(content { text(prompt) })
                }
                val parsed = parseRescueEvaluationJson(response.text.orEmpty())
                if (parsed != null) return@withContext parsed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Live search rescue eval slot ${slot.modelId} failed: ${e.message}")
            }
        }
        LiveSearchRescueEvaluation(needsLiveSearch = false)
    }

    /**
     * Synthesizes a natural, full-potential reply in the user's language (Devanagari Hindi or English)
     * directly from verified live web search results — with ZERO artificial token or sentence caps!
     */
    suspend fun synthesizeLiveReplyForUser(
        userMessage: String,
        searchResult: LiveGoogleSearchResult,
        recentConversation: String = ""
    ): String = withContext(Dispatchers.IO) {
        val sysPrompt = """
You are TapMind Live AI with full unrestricted knowledge and live web access.
RULES:
1. Answer the USER_QUESTION completely and accurately using the VERIFIED LIVE WEB SEARCH RESULTS below (and recent conversation context if the user sent a follow-up).
2. Reply naturally in Devanagari Hindi (or fluent English matching the user's language).
3. Adapt your depth freely to what the user wants: give a crisp natural reply for quick questions, and give the COMPLETE, THOROUGH, FULL-DETAIL answer (every date, full timetable/list, all steps, full scores, deep explanation) whenever the user asks for detailed or complete info! NEVER artificially cut answers short.
4. Keep text clean without cluttered markdown formatting (*, **, #, backticks).
5. State the exact live facts found in the results — NEVER say live info is unavailable or tell the user to check another website when real facts are present below!
        """.trimIndent()

        val slots = listOf(
            SearchModelSlot("gemini-4-hydrogen", ThinkingLevel.LOW, 18_000L),
            SearchModelSlot("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, 18_000L)
        )
        val contextSection = if (recentConversation.isNotBlank()) {
            "RECENT CONVERSATION:\n${recentConversation.takeLast(1200)}\n\n"
        } else ""

        if (TapMindDirectAiFallback.shouldPreferDirectUserKey() || !TapMindDirectAiFallback.isFirebaseReady()) {
            if (TapMindDirectAiFallback.hasUserDirectApiKey()) {
                val directReply = runCatching {
                    withTimeout(22_000L) {
                        TapMindDirectAiFallback.generateTextWithUserKey(
                            systemPrompt = sysPrompt,
                            userPrompt = "${contextSection}USER_QUESTION: $userMessage\n\nVERIFIED LIVE WEB SEARCH RESULTS:\n${searchResult.toToolPayloadText()}",
                            enableGoogleSearch = false,
                            temperature = 0.35
                        ).first.trim()
                    }
                }.getOrDefault("")
                if (directReply.isNotBlank()) return@withContext directReply
            }
            if (!TapMindDirectAiFallback.isFirebaseReady()) {
                return@withContext searchResult.summaryText
            }
        }

        for (slot in slots) {
            currentCoroutineContext().ensureActive()
            try {
                val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
                    modelName = slot.modelId,
                    generationConfig = generationConfig {
                        temperature = 0.35f
                        thinkingConfig = thinkingConfig {
                            thinkingLevel = slot.thinkingLevel
                        }
                    },
                    systemInstruction = content { text(sysPrompt) }
                )
                val response = withTimeout(slot.timeoutMs) {
                    model.generateContent(
                        content {
                            text(
                                "${contextSection}USER_QUESTION: $userMessage\n\nVERIFIED LIVE WEB SEARCH RESULTS:\n${searchResult.toToolPayloadText()}"
                            )
                        }
                    )
                }
                val reply = response.text.orEmpty().trim()
                if (reply.isNotBlank()) return@withContext reply
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Live reply synthesis slot ${slot.modelId} failed: ${e.message}")
            }
        }
        searchResult.summaryText
    }

    /**
     * Dynamically generates 3 context-aware, task-related follow-up suggestions via AI whenever
     * an automation task is paused (manually by the user OR automatically by the agent). Zero hardcoding!
     */
    suspend fun generateDynamicPauseSuggestions(
        goal: String,
        currentPackage: String,
        remainingMilestones: List<String>,
        pauseReason: String
    ): List<String> = withContext(Dispatchers.IO) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isBlank()) return@withContext emptyList()
        val prompt = """
The user's Android automation task is currently PAUSED.
Generate 3 short, immediately actionable, task-related suggestions (max 7 words each, natural Hinglish or English) that the user can tap right now to continue, adjust, or complete this specific task!

Return ONLY strict JSON:
{"suggestions": ["suggestion 1", "suggestion 2", "suggestion 3"]}

TASK_GOAL: $cleanGoal
CURRENT_APP: ${currentPackage.ifBlank { "Unknown" }}
PAUSE_REASON: $pauseReason
REMAINING_STEPS: ${remainingMilestones.take(4).joinToString(" -> ").ifBlank { "None" }}
        """.trimIndent()
        if (TapMindDirectAiFallback.shouldPreferDirectUserKey() || !TapMindDirectAiFallback.isFirebaseReady()) {
            if (TapMindDirectAiFallback.hasUserDirectApiKey()) {
                val directList = runCatching {
                    withTimeout(8_000L) {
                        val raw = TapMindDirectAiFallback.generateTextWithUserKey(
                            systemPrompt = "Return ONLY strict JSON matching {\"suggestions\": [...]}.",
                            userPrompt = prompt,
                            enableGoogleSearch = false,
                            temperature = 0.25
                        ).first
                        parsePauseSuggestionsJson(raw)
                    }
                }.getOrDefault(emptyList())
                if (directList.isNotEmpty()) return@withContext directList
            }
            if (!TapMindDirectAiFallback.isFirebaseReady()) return@withContext emptyList()
        }

        return@withContext runCatching {
            val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
                modelName = "gemini-3.5-flash-lite",
                generationConfig = generationConfig {
                    temperature = 0.25f
                    responseMimeType = "application/json"
                    thinkingConfig = thinkingConfig {
                        thinkingLevel = ThinkingLevel.MINIMAL
                    }
                }
            )
            val response = withTimeout(5_500L) {
                model.generateContent(content { text(prompt) })
            }
            parsePauseSuggestionsJson(response.text.orEmpty())
        }.getOrDefault(emptyList())
    }

    internal fun parsePauseSuggestionsJson(rawText: String): List<String> {
        val cleaned = rawText
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyList()
        return runCatching {
            val obj = Json.parseToJsonElement(cleaned.substring(start, end + 1)).jsonObject
            val arr = obj["suggestions"] as? kotlinx.serialization.json.JsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() } }
                .distinct()
                .take(3)
        }.getOrDefault(emptyList())
    }

    internal fun parseRescueEvaluationJson(rawText: String): LiveSearchRescueEvaluation? {
        val cleaned = rawText
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            val obj = Json.parseToJsonElement(cleaned.substring(start, end + 1)).jsonObject
            LiveSearchRescueEvaluation(
                needsLiveSearch = obj["needsLiveSearch"]?.jsonPrimitive?.booleanOrNull ?: false,
                searchQuery = obj["searchQuery"]?.jsonPrimitive?.contentOrNull.orEmpty().trim(),
                reason = obj["reason"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            )
        }.getOrNull()
    }

    internal fun fetchGoogleNewsRss(query: String): Pair<List<FetchedWebSnippet>, String> {
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://news.google.com/rss/search?q=$encoded&hl=en-IN&gl=IN&ceid=IN:en"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList<FetchedWebSnippet>() to ""
                val serverDate = resp.header("Date").orEmpty().trim()
                val xml = resp.body?.string().orEmpty()
                parseGoogleNewsRssXml(xml) to serverDate
            }
        }.getOrDefault(emptyList<FetchedWebSnippet>() to "")
    }

    internal fun parseGoogleNewsRssXml(xml: String): List<FetchedWebSnippet> {
        if (xml.isBlank()) return emptyList()
        val items = mutableListOf<FetchedWebSnippet>()
        val itemRegex = Regex("<item>(.*?)</item>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val titleRegex = Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val pubDateRegex = Regex("<pubDate>(.*?)</pubDate>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val sourceRegex = Regex("<source[^>]*>(.*?)</source>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val linkRegex = Regex("<link>(.*?)</link>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

        for (match in itemRegex.findAll(xml).take(8)) {
            val block = match.groupValues[1]
            val title = decodeHtmlEntities(titleRegex.find(block)?.groupValues?.get(1).orEmpty()).trim()
            if (title.isBlank()) continue
            val pubDate = decodeHtmlEntities(pubDateRegex.find(block)?.groupValues?.get(1).orEmpty()).trim()
            val source = decodeHtmlEntities(sourceRegex.find(block)?.groupValues?.get(1).orEmpty()).trim()
            val link = linkRegex.find(block)?.groupValues?.get(1).orEmpty().trim()
            items.add(
                FetchedWebSnippet(
                    title = title,
                    snippet = "",
                    source = source.ifBlank { "Google News" },
                    publishedAt = pubDate,
                    url = link
                )
            )
        }
        return items
    }

    internal fun fetchDuckDuckGoHtml(query: String): List<FetchedWebSnippet> {
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://html.duckduckgo.com/html/?q=$encoded"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                .header("Accept-Language", "en-IN,en;q=0.9,hi;q=0.8")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                val html = resp.body?.string().orEmpty()
                parseDuckDuckGoHtml(html)
            }
        }.getOrDefault(emptyList())
    }

    internal fun parseDuckDuckGoHtml(html: String): List<FetchedWebSnippet> {
        if (html.isBlank()) return emptyList()
        val results = mutableListOf<FetchedWebSnippet>()
        val titleRegex = Regex(
            """<a[^>]*class="result__a"[^>]*href="([^"]*)"[^>]*>(.*?)</a>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        val snippetRegex = Regex(
            """<a[^>]*class="result__snippet"[^>]*>(.*?)</a>|<div[^>]*class="result__snippet"[^>]*>(.*?)</div>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        val titles = titleRegex.findAll(html).take(8).toList()
        val snippets = snippetRegex.findAll(html).take(8).toList()

        titles.forEachIndexed { idx, match ->
            val rawUrl = match.groupValues[1]
            val title = stripHtmlTags(match.groupValues[2]).trim()
            val snippetRaw = snippets.getOrNull(idx)?.let { m ->
                m.groupValues[1].ifBlank { m.groupValues[2] }
            }.orEmpty()
            val snippet = stripHtmlTags(snippetRaw).trim()
            if (title.isNotBlank()) {
                results.add(
                    FetchedWebSnippet(
                        title = title,
                        snippet = snippet,
                        source = "Live Web",
                        url = rawUrl
                    )
                )
            }
        }
        return results
    }

    private fun stripHtmlTags(raw: String): String {
        val noTags = raw.replace(Regex("<[^>]+>"), " ")
        return decodeHtmlEntities(noTags).replace(Regex("\\s+"), " ").trim()
    }

    private fun decodeHtmlEntities(text: String): String {
        return text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&#x27;", "'")
            .replace("&nbsp;", " ")
    }

    private fun extractGroundingSources(response: com.google.firebase.ai.type.GenerateContentResponse): List<String> {
        return runCatching {
            val chunks = response.candidates.firstOrNull()?.groundingMetadata?.groundingChunks.orEmpty()
            chunks.mapNotNull { chunk ->
                val web = chunk.web
                val title = web?.title?.trim().orEmpty()
                val uri = web?.uri?.trim().orEmpty()
                when {
                    title.isNotBlank() && uri.isNotBlank() -> "$title ($uri)"
                    title.isNotBlank() -> title
                    uri.isNotBlank() -> uri
                    else -> null
                }
            }.distinct()
        }.getOrDefault(emptyList())
    }
}
