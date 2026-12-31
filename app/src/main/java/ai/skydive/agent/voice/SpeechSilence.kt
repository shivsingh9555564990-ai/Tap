package ai.skydive.agent.voice

/** A request to stop this answer must not end the call or stop a running phone task. */
internal object SpeechSilence {
    private val separators = Regex("""[\s,.!।?]+""")
    private val command = Regex(
        """(?:(?:please|now|ab|बस|अब|प्लीज|प्लीज़) )*(?:stop (?:speaking|talking|answering)|be (?:quiet|silent)|stay (?:quiet|silent)|quiet|silence|silent|shh+|(?:chup|silent|चुप|साइलेंट|साइलेंट्) (?:ho ?jao|ho ?ja|हो जाओ|हो जा|रहो|raho)|bolna band karo|बोलना बंद करो)(?: please)?"""
    )
    fun matches(raw: String): Boolean {
        if (raw.length > 100) return false
        val clean = raw.lowercase().replace(separators, " ").trim()
        return command.matches(JarvisPlan.command(clean))
    }
}

/**
 * Shared self-echo acoustic + spoken-phrase guard across Normal Mode and Task Mode.
 * Prevents the AI's own Bluetooth/loudspeaker voice from ever being captured back as user speech.
 */
object LiveFeedbackAcoustics {
    private const val BT_A2DP_TAIL_MS = 850L
    private const val UTTERANCE_TTL_MS = 14_000L
    private const val MAX_RECENT_UTTERANCES = 14
    private val PUNCT_REGEX = Regex("""[^\p{L}\p{N}\s]+""")
    private val WS_REGEX = Regex("""\s+""")

    private data class SpokenRecord(
        val atElapsedMs: Long,
        val normalized: String,
        val words: Set<String>
    )

    private val lock = Any()
    private val recentUtterances = ArrayDeque<SpokenRecord>()

    @Volatile private var until = 0L
    @Volatile private var lastEndedElapsedMs = 0L

    private val STATIC_SYSTEM_CUES = listOf(
        "हां मैं सुन रहा हूं बोलिए",
        "हाँ मैं सुन रहा हूँ बोलिए",
        "मैं सुन रहा हूँ",
        "मैं सुन रहा हूं",
        "मैंने भेज दिया है आपका काम चल रहा है",
        "मैंने भेज दिया है"
    )

    private fun defaultElapsedMs(): Long = try {
        android.os.SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.currentTimeMillis()
    }

    internal fun normalizeForEchoMatch(raw: String): String =
        raw.lowercase()
            .replace('ँ', 'ं')
            .replace(PUNCT_REGEX, " ")
            .replace(WS_REGEX, " ")
            .trim()

    fun recordSpokenUtterance(text: String, now: Long = defaultElapsedMs()) {
        val norm = normalizeForEchoMatch(text)
        if (norm.length < 3) return
        val words = norm.split(' ').filter { it.length >= 2 }.toSet()
        synchronized(lock) {
            while (recentUtterances.isNotEmpty() && now - recentUtterances.first().atElapsedMs > UTTERANCE_TTL_MS) {
                recentUtterances.removeFirst()
            }
            if (recentUtterances.lastOrNull()?.normalized == norm) {
                recentUtterances.removeLast()
            }
            recentUtterances.addLast(SpokenRecord(atElapsedMs = now, normalized = norm, words = words))
            while (recentUtterances.size > MAX_RECENT_UTTERANCES) {
                recentUtterances.removeFirst()
            }
        }
    }

    fun start(spokenText: String = "", now: Long = defaultElapsedMs()) {
        until = Long.MAX_VALUE
        if (spokenText.isNotBlank()) {
            recordSpokenUtterance(spokenText, now)
        }
    }

    fun stop(now: Long = defaultElapsedMs(), tailMs: Long = BT_A2DP_TAIL_MS) {
        lastEndedElapsedMs = now
        until = maxOf(until.takeIf { it != Long.MAX_VALUE } ?: 0L, now + tailMs.coerceAtLeast(150L))
    }

    fun audible(now: Long = defaultElapsedMs()): Boolean = now < until

    fun isWithinEchoWindow(now: Long = defaultElapsedMs(), extraWindowMs: Long = 2_400L): Boolean =
        audible(now) || (lastEndedElapsedMs > 0L && now - lastEndedElapsedMs <= extraWindowMs)

    /**
     * Returns true ONLY when the recognized candidate text is likely AI's own TTS / speaker bleed.
     * Never blocks genuine distinct user commands (e.g., "ye padho", "ye click karo", "stop").
     */
    fun isLikelySelfEcho(
        candidate: String,
        now: Long = defaultElapsedMs(),
        btOrSpeakerActive: Boolean = audible(now)
    ): Boolean {
        val normCand = normalizeForEchoMatch(candidate)
        if (normCand.length < 3) return false
        if (SpeechSilence.matches(candidate)) return false

        val recentActive = btOrSpeakerActive || isWithinEchoWindow(now, extraWindowMs = 2_800L)
        for (cue in STATIC_SYSTEM_CUES) {
            val cueNorm = normalizeForEchoMatch(cue)
            if (recentActive && (normCand == cueNorm || (normCand.length >= 6 && cueNorm.contains(normCand)))) {
                return true
            }
        }

        val candWords = normCand.split(' ').filter { it.length >= 2 }.toSet()
        if (candWords.isEmpty()) return false

        val maxAge = if (recentActive) UTTERANCE_TTL_MS else 4_500L
        val snapshot = synchronized(lock) {
            recentUtterances.filter { now - it.atElapsedMs <= maxAge }
        }
        if (snapshot.isEmpty()) return false

        for (rec in snapshot) {
            if (normCand == rec.normalized) return true
            if (recentActive && normCand.length >= 5 && rec.normalized.contains(normCand)) {
                return true
            }
            if (recentActive && rec.normalized.length >= 8 && normCand.contains(rec.normalized) &&
                candWords.size <= rec.words.size + 1
            ) {
                return true
            }
            if (rec.words.isNotEmpty()) {
                val overlapRatio = candWords.count { it in rec.words }.toFloat() / candWords.size.toFloat()
                val threshold = when {
                    btOrSpeakerActive && candWords.size >= 2 -> 0.62f
                    recentActive && candWords.size >= 3 -> 0.68f
                    else -> 0.84f
                }
                if (overlapRatio >= threshold) {
                    return true
                }
            }
        }
        return false
    }
}

