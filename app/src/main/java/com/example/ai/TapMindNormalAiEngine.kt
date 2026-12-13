package com.example.ai

import android.content.Context
import android.util.Log
import com.example.agent.TranslatorDirection
import com.example.data.ChatRepository
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class NormalAiTurnResult(
    val displayText: String,
    val spokenText: String,
    val spokenLanguageTag: String = "hi-IN",
    val savedMemories: List<Pair<String, String>> = emptyList(),
    val modelUsed: String = "Firebase Gemini Live",
    val usedLiveSearch: Boolean = false
)

/**
 * Mode 2 — Normal Mode (Direct Firebase AI Logic + Live Google Search + Long-Term Personal Memory).
 *
 * Bypasses AccessibilityService and screenshots completely for ultra-fast, lag-free,
 * screen-off pocket conversation strictly through the TapMind Smart Band.
 */
class TapMindNormalAiEngine(
    private val context: Context,
    private val chatRepository: ChatRepository
) {
    private data class ModelSlot(val modelId: String, val thinkingLevel: ThinkingLevel, val timeoutMs: Long)

    private val modelSlots = listOf(
        ModelSlot("gemini-4-hydrogen", ThinkingLevel.LOW, 25_000L),
        ModelSlot("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, 35_000L)
    )

    suspend fun respondToUser(
        userMessage: String,
        translatorDirection: TranslatorDirection = TranslatorDirection.OFF
    ): NormalAiTurnResult = withContext(Dispatchers.IO) {
        val cleanInput = userMessage.trim()
        if (cleanInput.isBlank()) {
            return@withContext NormalAiTurnResult(
                displayText = "कृपया कुछ पूछिए।",
                spokenText = "कृपया कुछ पूछिए।"
            )
        }

        if (translatorDirection != TranslatorDirection.OFF) {
            return@withContext translateText(cleanInput, translatorDirection)
        }

        val savedMemoryContext = chatRepository.getFormattedPersonalMemories(limit = 30)
        val recentConversation = chatRepository.getRecentNormalConversationForAi(limit = 10)
        val systemInstructionText = buildString {
            appendLine("You are TapMind Smart Band AI — an ultra-fast, warm, natural Indian personal AI companion speaking directly through the user's wrist smart band.")
            appendLine("RESPONSE RULES:")
            appendLine("1. Reply naturally in Devanagari Hindi (or Hinglish/English matching the user's language). Adapt length freely to the user's request — give a quick natural reply for simple chat, and give a COMPLETE, thorough, full-detail answer (full schedules, complete lists, deep explanations) whenever the user asks for details!")
            appendLine("2. Keep text clean without cluttered markdown symbols (*, #, **, backticks) so voice output sounds natural.")
            appendLine("3. ALWAYS use live Google Search grounding for the ACTUAL current real-world date whenever the user asks about live news, exam timetables, weather, cricket/sports matches & scores, current affairs, prices, or real-time facts.")
            appendLine("4. LONG-TERM PERSONAL MEMORY: If the user shares a lasting personal fact (their name, class/exam, goal, school/college, subject, city, preference, or asks you to remember something), append a hidden tag at the very end on its own line: [MEMORY_SAVE: Key=Value]. Only emit this tag when there is a genuine personal fact to remember.")
            if (savedMemoryContext.isNotBlank()) {
                appendLine("\nKNOWN LONG-TERM USER MEMORIES (remember & personalize naturally):")
                appendLine(savedMemoryContext)
            }
        }

        val promptBody = buildString {
            if (recentConversation.isNotBlank()) {
                appendLine("RECENT CONVERSATION:")
                appendLine(recentConversation)
                appendLine()
            }
            append("USER (via Smart Band): ")
            append(cleanInput)
        }

        val (initialRawReply, initialUsedModel) = callFirebaseWithFailover(
            systemPrompt = systemInstructionText,
            userPrompt = promptBody,
            enableGoogleSearch = true
        )

        var rawReply = initialRawReply
        var usedModel = initialUsedModel
        var usedLiveSearch = false

        // Guaranteed zero-hardcoding rescue in fallback path too!
        if (rawReply.isNotBlank()) {
            val rescue = TapMindLiveGoogleSearchEngine.evaluateIfReplyNeedsLiveWebRescue(
                userMessage = cleanInput,
                draftReply = rawReply,
                recentConversation = recentConversation
            )
            if (rescue.needsLiveSearch) {
                val liveRes = TapMindLiveGoogleSearchEngine.searchLiveGoogle(rescue.searchQuery.ifBlank { cleanInput })
                if (liveRes.succeeded && liveRes.summaryText.isNotBlank()) {
                    val rescued = TapMindLiveGoogleSearchEngine.synthesizeLiveReplyForUser(
                        userMessage = cleanInput,
                        searchResult = liveRes,
                        recentConversation = recentConversation
                    ).trim()
                    if (rescued.isNotBlank()) {
                        rawReply = rescued
                        usedModel = liveRes.modelUsed.ifBlank { usedModel }
                        usedLiveSearch = true
                    }
                }
            }
        }

        val (cleanedReply, extractedMemories) = extractAndStripMemoryDirectives(rawReply)
        for ((k, v) in extractedMemories) {
            runCatching {
                chatRepository.savePersonalMemory(factKey = k, factValue = v, category = "Smart Band")
            }
        }

        val finalReply = cleanedReply.ifBlank { "माफ़ कीजिए, अभी जवाब तैयार नहीं हो पाया। कृपया दुबारा पूछें।" }
        val spokenLang = if (isPredominantlyAsciiEnglish(finalReply)) "en-IN" else "hi-IN"

        NormalAiTurnResult(
            displayText = finalReply,
            spokenText = finalReply,
            spokenLanguageTag = spokenLang,
            savedMemories = extractedMemories,
            modelUsed = usedModel,
            usedLiveSearch = usedLiveSearch
        )
    }

    private suspend fun translateText(
        sourceText: String,
        direction: TranslatorDirection
    ): NormalAiTurnResult {
        val (targetLangName, spokenLangTag) = when (direction) {
            TranslatorDirection.HI_TO_EN -> "natural, fluent English" to "en-IN"
            TranslatorDirection.EN_TO_HI -> "natural, clear Devanagari Hindi" to "hi-IN"
            TranslatorDirection.OFF -> "natural Hindi" to "hi-IN"
        }
        val sysPrompt = "You are a real-time pocket voice translator on TapMind Smart Band. " +
            "Translate the user's utterance strictly into $targetLangName. " +
            "Output ONLY the clean translated text with zero explanations, zero quotes, and zero markdown."

        val (translated, usedModel) = callFirebaseWithFailover(
            systemPrompt = sysPrompt,
            userPrompt = sourceText,
            enableGoogleSearch = false
        )
        val cleanTranslation = translated.trim().ifBlank { sourceText }
        return NormalAiTurnResult(
            displayText = "🌐 ${direction.label}\n$cleanTranslation",
            spokenText = cleanTranslation,
            spokenLanguageTag = spokenLangTag,
            modelUsed = "$usedModel • Translator"
        )
    }

    private suspend fun callFirebaseWithFailover(
        systemPrompt: String,
        userPrompt: String,
        enableGoogleSearch: Boolean
    ): Pair<String, String> {
        // 1. If user entered their own Gemini/Groq API key OR Firebase isn't initialized in this APK, route directly!
        if (TapMindDirectAiFallback.shouldPreferDirectUserKey(context)) {
            if (TapMindDirectAiFallback.hasUserDirectApiKey()) {
                return TapMindDirectAiFallback.generateTextWithUserKey(
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    enableGoogleSearch = enableGoogleSearch,
                    temperature = 0.4
                )
            }
            if (!TapMindDirectAiFallback.isFirebaseReady(context)) {
                throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
            }
        }

        var lastError: Throwable? = null
        for ((index, slot) in modelSlots.withIndex()) {
            try {
                val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
                    modelName = slot.modelId,
                    generationConfig = generationConfig {
                        temperature = 0.4f
                        thinkingConfig = thinkingConfig {
                            thinkingLevel = slot.thinkingLevel
                        }
                    },
                    tools = if (enableGoogleSearch) listOf(Tool.googleSearch()) else null,
                    systemInstruction = content { text(systemPrompt) }
                )
                val fullText = withTimeout(slot.timeoutMs) {
                    val sb = StringBuilder()
                    model.generateContentStream(content { text(userPrompt) }).collect { chunk ->
                        coroutineContext.ensureActive()
                        chunk.text?.let { sb.append(it) }
                    }
                    sb.toString().trim()
                }
                if (fullText.isNotBlank()) {
                    return fullText to slot.modelId
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                Log.w(TAG, "Firebase Normal AI slot ${slot.modelId} failed: ${e.message}")
                // If search tool caused a schema error on this model, retry once without search tool
                if (enableGoogleSearch && e.message?.contains("tool", ignoreCase = true) == true) {
                    runCatching {
                        val plainModel = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
                            modelName = slot.modelId,
                            generationConfig = generationConfig {
                                temperature = 0.4f
                                thinkingConfig = thinkingConfig {
                                    thinkingLevel = slot.thinkingLevel
                                }
                            },
                            systemInstruction = content { text(systemPrompt) }
                        )
                        val plainText = withTimeout(slot.timeoutMs) {
                            val sb = StringBuilder()
                            plainModel.generateContentStream(content { text(userPrompt) }).collect { chunk ->
                                coroutineContext.ensureActive()
                                chunk.text?.let { sb.append(it) }
                            }
                            sb.toString().trim()
                        }
                        if (plainText.isNotBlank()) {
                            return plainText to slot.modelId
                        }
                    }
                }
                val msg = e.message.orEmpty()
                val isNonTransient = (msg.contains("400") || msg.contains("401") || msg.contains("403")) &&
                    !msg.contains("quota", ignoreCase = true) &&
                    !msg.contains("429")
                if (isNonTransient && index == modelSlots.lastIndex) break
            }
        }
        // Final fallback to user's direct key if Firebase attestation/network failed
        if (TapMindDirectAiFallback.hasUserDirectApiKey()) {
            return TapMindDirectAiFallback.generateTextWithUserKey(
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                enableGoogleSearch = enableGoogleSearch,
                temperature = 0.4
            )
        }
        throw IllegalStateException(
            "Normal AI connection error: ${lastError?.message?.take(140) ?: TapMindDirectAiFallback.missingSetupGuidanceHindi()}"
        )
    }

    companion object {
        private const val TAG = "TapMindNormalAI"
        private val MEMORY_TAG_REGEX = Regex("\\[MEMORY_SAVE:\\s*([^=\\]]+?)\\s*=\\s*([^\\]]+?)\\]", RegexOption.IGNORE_CASE)

        fun extractAndStripMemoryDirectives(rawText: String): Pair<String, List<Pair<String, String>>> {
            val memories = mutableListOf<Pair<String, String>>()
            val cleaned = MEMORY_TAG_REGEX.replace(rawText) { match ->
                val key = match.groupValues[1].trim()
                val value = match.groupValues[2].trim()
                if (key.isNotBlank() && value.isNotBlank()) {
                    memories.add(key to value)
                }
                ""
            }.trim()
            return cleaned to memories
        }

        private fun isPredominantlyAsciiEnglish(text: String): Boolean {
            val letters = text.filter { it.isLetter() }
            if (letters.isEmpty()) return false
            val devanagariCount = letters.count { it in '\u0900'..'\u097F' }
            return devanagariCount == 0
        }
    }
}
