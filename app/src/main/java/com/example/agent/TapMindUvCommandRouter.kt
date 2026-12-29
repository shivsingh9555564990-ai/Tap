package com.example.agent

import com.example.ai.TapMindDirectAiFallback

/**
 * Pure, testable command router for Task Mode's UV Always-Live Skydive Engine.
 *
 * Keeps complex/multi-step commands routed cleanly to `gemini-4-live` with ALL 24 tools,
 * while resolving unambiguous instant UI controls (`neeche karo`, `back`, `send button click karo`)
 * locally in milliseconds without extra round trips.
 */
sealed class UvRouteAction {
    data object StopUvMode : UvRouteAction()
    data class HeyMindBargeIn(val inlineCommand: String) : UvRouteAction()
    data class InstantLocalScroll(val direction: String) : UvRouteAction()
    data class InstantLocalGlobalNav(val actionName: String) : UvRouteAction()
    data class InstantLocalPauseResume(val pause: Boolean) : UvRouteAction()
    data class InstantLocalClickTarget(val targetText: String) : UvRouteAction()
    data class ExecuteOrSteerWithAi(val commandText: String) : UvRouteAction()
}

object TapMindUvCommandRouter {

    private val STOP_UV_PHRASES = listOf(
        "uv band karo",
        "uv band kar do",
        "uv band",
        "uv off",
        "uv off karo",
        "uv off kar do",
        "stop uv",
        "turn off uv",
        "close uv",
        "uv stop",
        "mic band karo",
        "uv mic band"
    )

    private val CLICK_SUFFIX_REGEX = Regex(
        "^(?:please\\s+|abhi\\s+|turant\\s+)?(.+?)\\s+(?:pe|par|per|ko)?\\s*(?:click|tap|dabao|dabana|daba\\s+do|press)(?:\\s+(?:karo|kar\\s+do|kardo|karna))?$",
        RegexOption.IGNORE_CASE
    )

    private val CLICK_PREFIX_REGEX = Regex(
        "^(?:please\\s+|abhi\\s+|turant\\s+)?(?:click|tap|press|dabao)\\s+(?:on\\s+|the\\s+|pe\\s+|par\\s+)?(.+?)(?:\\s+(?:karo|kar\\s+do|kardo|pe|par))?$",
        RegexOption.IGNORE_CASE
    )

    private val NON_INSTANT_MULTI_STEP_WORDS = listOf(
        "aur ", "and ", "phir ", "then ", "baad ", "likho", "type ", "bhejo", "search",
        "dhundo", "open ", "kholo", "research", "btao", "batao", "samjhao", "kaise"
    )

    fun classifyUvUtterance(
        rawTranscript: String,
        allowWakeTrigger: Boolean = true
    ): UvRouteAction? {
        val clean = rawTranscript.replace(Regex("\\s+"), " ").trim()
        if (clean.isBlank() || !TapMindVoiceController.isValidVoiceUtterance(clean)) {
            return null
        }
        val lower = clean.lowercase()
            .replace("'", "")
            .replace(".", " ")
            .replace(",", " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // 1. Explicit Stop UV voice directive
        if (STOP_UV_PHRASES.any { lower == it || lower.contains(it) }) {
            return UvRouteAction.StopUvMode
        }

        // 2. Hard Barge-In Wake Word ("Hey Mind ...")
        if (allowWakeTrigger) {
            val wakeMatch = TapMindVoiceController.detectHeyMindWakeWord(clean)
            if (wakeMatch.detected ||
                lower == "hey mind" ||
                lower == "he mind" ||
                lower.startsWith("hey mind ") ||
                lower.startsWith("he mind ") ||
                lower.startsWith("hey mind,")
            ) {
                val inline = wakeMatch.inlineCommand.ifBlank {
                    clean.replaceFirst(Regex("^(?:hey|he|hai|hi|oye|ok)\\s+mind[,:\\s-]*", RegexOption.IGNORE_CASE), "")
                        .trim()
                }
                if (STOP_UV_PHRASES.any { inline.lowercase() == it || inline.lowercase().contains(it) }) {
                    return UvRouteAction.StopUvMode
                }
                return UvRouteAction.HeyMindBargeIn(inlineCommand = inline)
            }
        }

        // Multi-clause / rich goal commands ALWAYS go to full gemini-4-live engine
        if (NON_INSTANT_MULTI_STEP_WORDS.any { lower.contains(it) }) {
            return UvRouteAction.ExecuteOrSteerWithAi(clean)
        }

        // 3. Instant local Pause / Resume
        when {
            lower == "ruko" || lower == "ruk jao" || lower == "pause" || lower == "pause karo" ||
                lower == "stop task" || lower == "task roko" || lower == "wait" -> {
                return UvRouteAction.InstantLocalPauseResume(pause = true)
            }
            lower == "chalu karo" || lower == "chalao" || lower == "aage badho" ||
                lower == "resume" || lower == "resume karo" || lower == "continue" -> {
                return UvRouteAction.InstantLocalPauseResume(pause = false)
            }
        }

        // 4. Instant local directional Scroll (< 50ms)
        when {
            lower in setOf("neeche karo", "niche karo", "scroll down", "neeche", "niche", "down karo", "neeche scroll karo", "niche scroll karo") -> {
                return UvRouteAction.InstantLocalScroll("DOWN")
            }
            lower in setOf("upar karo", "ooper karo", "scroll up", "upar", "up karo", "upar scroll karo") -> {
                return UvRouteAction.InstantLocalScroll("UP")
            }
            lower in setOf("left karo", "left swipe", "bayein karo") -> {
                return UvRouteAction.InstantLocalScroll("LEFT")
            }
            lower in setOf("right karo", "right swipe", "dayein karo") -> {
                return UvRouteAction.InstantLocalScroll("RIGHT")
            }
        }

        // 5. Instant local OS global navigation
        when {
            lower in setOf("back", "back jao", "piche jao", "peeche jao", "wapas jao", "go back") -> {
                return UvRouteAction.InstantLocalGlobalNav("BACK")
            }
            lower in setOf("home", "home jao", "home screen", "home pe jao", "go home") -> {
                return UvRouteAction.InstantLocalGlobalNav("HOME")
            }
            lower in setOf("recents", "recent apps", "recent kholo") -> {
                return UvRouteAction.InstantLocalGlobalNav("RECENTS")
            }
            lower in setOf("notifications", "notification kholo", "notification panel") -> {
                return UvRouteAction.InstantLocalGlobalNav("NOTIFICATIONS")
            }
        }

        // 6. Instant local UI click cue (verified later against unique visible clickable UI element; falls through to AI if ambiguous)
        val extractedClickTarget = extractClickTargetPhrase(clean)
        if (!extractedClickTarget.isNullOrBlank()) {
            return UvRouteAction.InstantLocalClickTarget(extractedClickTarget)
        }

        return UvRouteAction.ExecuteOrSteerWithAi(clean)
    }

    internal fun extractClickTargetPhrase(rawCommand: String): String? {
        val clean = rawCommand.replace(Regex("\\s+"), " ").trim()
        if (clean.isBlank()) return null
        val match = CLICK_SUFFIX_REGEX.matchEntire(clean) ?: CLICK_PREFIX_REGEX.matchEntire(clean) ?: return null
        var target = match.groupValues[1].trim()
        target = target
            .replace(Regex("\\b(?:button|btn|icon|wala|wali|option|pe|par|per|ko)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (target.length < 2) return null
        return target
    }

    /**
     * Finds a clickable [UiElementNode] matching [targetPhrase] ONLY if it is unambiguously unique on the screen.
     * If zero matches or 2+ ambiguous matches exist, returns `null` so `gemini-4-live` resolves with full visual context.
     */
    fun matchUniqueClickableElementNode(
        elements: List<UiElementNode>,
        targetPhrase: String
    ): UiElementNode? {
        val targetNorm = targetPhrase.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (targetNorm.length < 2) return null

        val clickable = elements.filter { el ->
            el.isEnabled && (el.isClickable || el.isCheckable || el.isActionKeywordButton || el.isLongClickable)
        }
        if (clickable.isEmpty()) return null

        fun candidateStrings(el: UiElementNode): List<String> = listOf(
            el.label,
            el.rawText,
            el.contentDesc,
            el.viewIdName.substringAfterLast(":id/")
        ).map {
            it.lowercase()
                .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }.filter { it.isNotBlank() }

        val exactMatches = clickable.filter { el ->
            candidateStrings(el).any { cand -> cand == targetNorm }
        }
        if (exactMatches.size == 1) return exactMatches.first()
        if (exactMatches.size > 1) return null

        val containsMatches = clickable.filter { el ->
            candidateStrings(el).any { cand ->
                cand.contains(targetNorm) || (cand.length >= 3 && targetNorm.contains(cand))
            }
        }
        return if (containsMatches.size == 1) containsMatches.first() else null
    }

    /**
     * Filters out residual loudspeaker bleed resembling TapMind's own recently spoken TTS prompt.
     */
    fun isLikelyTtsEcho(transcript: String, recentSpokenText: String): Boolean {
        val cleanT = transcript.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val cleanS = recentSpokenText.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleanT.isBlank() || cleanS.isBlank()) return false

        // Never filter explicit wake word or explicit UV stop phrase!
        if (TapMindVoiceController.detectHeyMindWakeWord(transcript).detected ||
            cleanT.contains("hey mind") ||
            cleanT.contains("he mind") ||
            cleanT.contains("uv band")
        ) {
            return false
        }
        if (cleanS.contains(cleanT) || cleanT.contains(cleanS)) return true

        val tTokens = cleanT.split(" ").filter { it.length >= 2 }.toSet()
        val sTokens = cleanS.split(" ").filter { it.length >= 2 }.toSet()
        if (tTokens.isEmpty() || sTokens.isEmpty()) return false
        val overlap = tTokens.count { it in sTokens }
        return overlap.toFloat() / tTokens.size.toFloat() >= 0.7f
    }

    /**
     * Wraps raw 16kHz MONO PCM-16LE samples into a standard RIFF WAVE byte array.
     */
    fun buildWavPcm16Mono16k(pcmBytes: ByteArray, sampleRate: Int = 16000): ByteArray {
        val totalAudioLen = pcmBytes.size
        val totalDataLen = totalAudioLen + 36
        val byteRate = sampleRate * 2
        val header = ByteArray(44)

        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte()
        header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte()
        header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0
        header[20] = 1; header[21] = 0
        header[22] = 1; header[23] = 0
        header[24] = (sampleRate and 0xff).toByte()
        header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte()
        header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = 2; header[33] = 0
        header[34] = 16; header[35] = 0
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        header[40] = (totalAudioLen and 0xff).toByte()
        header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
        header[42] = ((totalAudioLen shr 16) and 0xff).toByte()
        header[43] = ((totalAudioLen shr 24) and 0xff).toByte()

        return header + pcmBytes
    }

    suspend fun transcribeClauseWav(wavBytes: ByteArray, languageTag: String = "hi-IN"): String {
        return TapMindDirectAiFallback.transcribeUvShortSpeechWav(wavBytes = wavBytes, languageTag = languageTag)
    }
}
