package com.example.ai

import android.content.Context
import com.example.agent.TranslatorDirection
import com.example.data.ChatRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class NormalAiTurnResult(
    val displayText: String,
    val spokenText: String,
    val spokenLanguageTag: String = "hi-IN",
    val savedMemories: List<Pair<String, String>> = emptyList(),
    val modelUsed: String = "${AiProviderConfig.LIVE_MODEL_ID} ⚡ WS",
    val usedLiveSearch: Boolean = false
)

/**
 * Helper utility + memory parser for Normal AI replies (`gemini-4-live` WebSocket only).
 */
class TapMindNormalAiEngine(
    @Suppress("UNUSED_PARAMETER") private val context: Context,
    private val chatRepository: ChatRepository
) {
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
            appendLine("1. Reply naturally in Devanagari Hindi (or Hinglish/English matching the user's language). Adapt length freely to the user's request — give a quick natural reply for simple chat, and give a COMPLETE, thorough, full-detail answer whenever the user asks for details!")
            appendLine("2. Keep text clean without cluttered markdown symbols (*, #, **, backticks) so voice output sounds natural.")
            appendLine("3. ALWAYS use `web_search_live` whenever the user asks about live news, exam timetables, weather, cricket/sports matches & scores, current affairs, prices, or real-time facts.")
            appendLine("4. LONG-TERM PERSONAL MEMORY: If the user shares a lasting personal fact, append a hidden tag at the very end on its own line: [MEMORY_SAVE: Key=Value].")
            if (savedMemoryContext.isNotBlank()) {
                appendLine("\nKNOWN LONG-TERM USER MEMORIES:")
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

        val (initialRawReply, initialUsedModel) = TapMindDirectAiFallback.generateTextWithUserKey(
            systemPrompt = systemInstructionText,
            userPrompt = promptBody,
            enableGoogleSearch = true,
            temperature = 0.4
        )

        var rawReply = initialRawReply
        var usedModel = initialUsedModel
        var usedLiveSearch = false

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

        val (translated, usedModel) = TapMindDirectAiFallback.generateTextWithUserKey(
            systemPrompt = sysPrompt,
            userPrompt = sourceText,
            enableGoogleSearch = false,
            temperature = 0.2
        )
        val cleanTranslation = translated.trim().ifBlank { sourceText }
        return NormalAiTurnResult(
            displayText = "🌐 ${direction.label}\n$cleanTranslation",
            spokenText = cleanTranslation,
            spokenLanguageTag = spokenLangTag,
            modelUsed = "$usedModel • Translator"
        )
    }

    companion object {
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
