package com.example.band

import com.example.ai.AgentActionType

/**
 * Distinguishes Single-Tap (mic + auto-open HUD), Double-Tap (Emergency SOS with live GPS),
 * and Triple-Tap (Offline battery / time / date / band status) from a single Bluetooth button.
 *
 * Pure Kotlin state machine so timing, debounce, and dispatch behavior are 100% JVM unit-testable.
 */
class BandButtonTapRouter(
    private val tapWindowMs: Long = 480L,
    private val bounceDebounceMs: Long = 65L,
    private val scheduleFlush: (delayMs: Long, action: () -> Unit) -> Unit,
    private val cancelPendingFlush: () -> Unit,
    private val onSingleTap: () -> Unit,
    private val onDoubleTap: () -> Unit,
    private val onTripleTap: () -> Unit
) {
    @Volatile
    private var tapCount: Int = 0

    @Volatile
    private var lastAcceptedTapMs: Long = 0L

    @Volatile
    private var generation: Int = 0

    @Synchronized
    fun registerTap(nowMs: Long = System.currentTimeMillis()): Int {
        if (lastAcceptedTapMs > 0L && (nowMs - lastAcceptedTapMs) in 0 until bounceDebounceMs) {
            // Ignore hardware contact bounce on cheap Bluetooth buttons
            return tapCount
        }
        lastAcceptedTapMs = nowMs
        tapCount = (tapCount + 1).coerceAtMost(3)
        generation++
        val myGen = generation
        cancelPendingFlush()

        if (tapCount >= 3) {
            tapCount = 0
            onTripleTap()
            return 3
        }

        val currentCount = tapCount
        scheduleFlush(tapWindowMs) {
            flushIfGenerationMatches(myGen)
        }
        return currentCount
    }

    @Synchronized
    private fun flushIfGenerationMatches(expectedGen: Int) {
        if (expectedGen != generation || tapCount <= 0) return
        val countToDispatch = tapCount
        tapCount = 0
        when (countToDispatch) {
            1 -> onSingleTap()
            2 -> onDoubleTap()
            else -> onTripleTap()
        }
    }

    @Synchronized
    fun reset() {
        generation++
        tapCount = 0
        lastAcceptedTapMs = 0L
        cancelPendingFlush()
    }
}

/**
 * Dynamically builds crisp Hindi spoken updates from ACTUAL verified tool executions and
 * real screen ground-truth diffs (real installed app label, actual clicked button text,
 * real typed search query, etc.) — ZERO hardcoded app names and ZERO fixed count limits.
 */
object DynamicTaskStepVoiceBuilder {

    private const val MAX_LABEL_CHARS = 38
    private val noiseOnlyRegex = Regex("^[\\s\\p{Punct}\\d_]+$")
    private val trailingSymbolsRegex = Regex("[*_`~#\\[\\]<>|]+")

    private fun cleanShortLabel(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val cleaned = raw
            .replace(trailingSymbolsRegex, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.length < 2 || noiseOnlyRegex.matches(cleaned)) return ""
        return if (cleaned.length > MAX_LABEL_CHARS) {
            cleaned.take(MAX_LABEL_CHARS).substringBeforeLast(' ').ifBlank { cleaned.take(MAX_LABEL_CHARS) }
        } else {
            cleaned
        }
    }

    fun buildStartAnnouncement(rawGoal: String): String {
        val goal = cleanShortLabel(rawGoal)
        return if (goal.isNotBlank()) {
            "काम शुरू कर रहा हूँ, $goal।"
        } else {
            "काम शुरू कर रहा हूँ।"
        }
    }

    /**
     * Generates a concise dynamic Hindi update for every meaningful verified task action.
     * Returns null for low-signal actions or exact back-to-back duplicates so playback stays clean.
     */
    fun buildVerifiedStepAnnouncement(
        action: AgentActionType,
        afterAppDisplayLabel: String?,
        beforePackage: String?,
        afterPackage: String?,
        targetElementLabel: String?,
        typedText: String?,
        isSearchSubmit: Boolean,
        newlyAppearedLabels: List<String> = emptyList(),
        lastSpokenStepLine: String? = null
    ): String? {
        val pkgChanged = !afterPackage.isNullOrBlank() &&
            !beforePackage.isNullOrBlank() &&
            afterPackage != beforePackage
        val cleanApp = cleanShortLabel(afterAppDisplayLabel)
        val cleanTarget = cleanShortLabel(targetElementLabel)
        val cleanTyped = cleanShortLabel(typedText)

        val candidate: String? = when (action) {
            AgentActionType.OPEN_APP,
            AgentActionType.OPEN_ACTIVITY,
            AgentActionType.OPEN_URL -> {
                when {
                    cleanApp.isNotBlank() -> "$cleanApp खुल चुका है।"
                    cleanTarget.isNotBlank() -> "$cleanTarget खुल चुका है।"
                    else -> "नया ऐप खुल चुका है।"
                }
            }
            AgentActionType.TYPE -> {
                when {
                    cleanTyped.isNotBlank() && isSearchSubmit -> "$cleanTyped सर्च हो रहा है।"
                    cleanTyped.isNotBlank() -> "$cleanTyped टाइप कर दिया है।"
                    else -> "टेक्स्ट दर्ज कर दिया है।"
                }
            }
            AgentActionType.CLICK,
            AgentActionType.TAP_XY,
            AgentActionType.LONG_CLICK -> {
                when {
                    pkgChanged && cleanApp.isNotBlank() -> "$cleanApp खुल चुका है।"
                    cleanTarget.isNotBlank() -> "$cleanTarget पर क्लिक किया।"
                    newlyAppearedLabels.isNotEmpty() -> {
                        val firstNew = cleanShortLabel(newlyAppearedLabels.firstOrNull())
                        if (firstNew.isNotBlank()) "$firstNew खुल गया है।" else null
                    }
                    else -> null
                }
            }
            AgentActionType.DIAL_NUMBER -> "कॉल स्क्रीन खोल दी है।"
            AgentActionType.SEND_SMS -> "मैसेज स्क्रीन खोल दी है।"
            AgentActionType.SHARE_TEXT -> "शेयर स्क्रीन खोल दी है।"
            AgentActionType.MEDIA_CONTROL -> "मीडिया कंट्रोल लागू किया।"
            AgentActionType.CLIPBOARD_SET -> "क्लिपबोर्ड में कॉपी कर दिया।"
            AgentActionType.CLIPBOARD_GET,
            AgentActionType.PEEK_NOTIFICATIONS,
            AgentActionType.INSPECT_APP,
            AgentActionType.DEVICE_UTILITY -> if (pkgChanged && cleanApp.isNotBlank()) "$cleanApp खुल चुका है।" else null
            AgentActionType.KEY_PRESS -> if (cleanTarget.isNotBlank()) "$cleanTarget दबाया।" else null
            AgentActionType.SCROLL,
            AgentActionType.SWIPE -> {
                // Only speak scroll/swipe if it actually navigated into a different app/screen header
                if (pkgChanged && cleanApp.isNotBlank()) "$cleanApp खुल चुका है।" else null
            }
            AgentActionType.BACK -> {
                if (pkgChanged && cleanApp.isNotBlank()) "$cleanApp पर वापस आ गए।" else "पीछे आ गए।"
            }
            AgentActionType.HOME -> "होम स्क्रीन पर आ गए।"
            AgentActionType.SYSTEM_SETTINGS -> "सेटिंग खोल दी है।"
            AgentActionType.WAIT,
            AgentActionType.DONE,
            AgentActionType.PAUSE_FOR_USER,
            AgentActionType.ASK_USER,
            AgentActionType.PROPOSE_ERROR_SOLUTION,
            AgentActionType.ASK_RISKY_STEP_PERMISSION -> null
        }

        val normalizedCandidate = candidate?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (!lastSpokenStepLine.isNullOrBlank() &&
            normalizedCandidate.equals(lastSpokenStepLine.trim(), ignoreCase = true)
        ) {
            return null
        }
        return normalizedCandidate
    }

    fun buildFinalDoneAnnouncement(
        rawGoal: String,
        verificationEvidence: String,
        fallbackHindi: String
    ): String {
        val cleanGoal = cleanShortLabel(rawGoal)
        val cleanFallback = cleanShortLabel(fallbackHindi)
        val cleanEvidence = cleanShortLabel(verificationEvidence)
        return when {
            cleanFallback.isNotBlank() && !cleanFallback.equals("Task Complete", ignoreCase = true) -> {
                "$cleanFallback आप देख सकते हैं।"
            }
            cleanGoal.isNotBlank() -> {
                "$cleanGoal पूरा हो चुका है, आप देख सकते हैं।"
            }
            cleanEvidence.isNotBlank() -> {
                "$cleanEvidence पूरा हो गया है, आप देख सकते हैं।"
            }
            else -> "काम पूरा हो चुका है, आप देख सकते हैं।"
        }
    }
}
