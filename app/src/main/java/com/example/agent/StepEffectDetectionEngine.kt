package com.example.agent

import com.example.ai.AgentActionType

data class UiElementFingerprint(
    val viewIdName: String,
    val label: String,
    val rawText: String,
    val contentDesc: String,
    val className: String,
    val isEditable: Boolean,
    val isCheckable: Boolean,
    val isChecked: Boolean,
    val isSelected: Boolean,
    val isFocused: Boolean,
    val isEnabled: Boolean
) {
    val shortClass: String
        get() = className.substringAfterLast('.').ifBlank { "View" }

    val semanticText: String
        get() = label.ifBlank { contentDesc }.ifBlank { rawText }.trim()

    val normalizedViewId: String
        get() = viewIdName.substringAfterLast('/').trim().lowercase()

    val identityKey: String
        get() = buildString {
            append(normalizedViewId)
            append('|')
            append(semanticText.replace(Regex("\\s+"), " ").lowercase())
            append('|')
            append(shortClass.lowercase())
        }

    companion object {
        fun fromNode(node: UiElementNode): UiElementFingerprint {
            return UiElementFingerprint(
                viewIdName = node.viewIdName,
                label = node.label,
                rawText = node.rawText,
                contentDesc = node.contentDesc,
                className = node.className,
                isEditable = node.isEditable,
                isCheckable = node.isCheckable,
                isChecked = node.isChecked,
                isSelected = node.isSelected,
                isFocused = node.isFocused,
                isEnabled = node.isEnabled
            )
        }
    }
}

data class UiStateFingerprint(
    val packageName: String,
    val activityShortName: String = "",
    val isOwnTapMindApp: Boolean = false,
    val isKeyboardVisible: Boolean = false,
    val hasDialogOverlay: Boolean = false,
    val isScreenLoading: Boolean = false,
    val recentToastText: String = "",
    val elements: List<UiElementFingerprint> = emptyList()
) {
    companion object {
        fun fromSnapshot(
            snapshot: ScreenUiSnapshot,
            recentToastText: String = ""
        ): UiStateFingerprint {
            return UiStateFingerprint(
                packageName = snapshot.packageName,
                activityShortName = snapshot.activityShortName,
                isOwnTapMindApp = snapshot.isOwnTapMindAppScreen,
                isKeyboardVisible = snapshot.isKeyboardVisible,
                hasDialogOverlay = snapshot.hasDialogOverlay,
                isScreenLoading = snapshot.isScreenLoading,
                recentToastText = recentToastText,
                elements = snapshot.elements.map { UiElementFingerprint.fromNode(it) }
            )
        }
    }
}

data class StepEffectReport(
    val isStrictlyConfirmed: Boolean,
    val packageChanged: Boolean,
    val activityChanged: Boolean,
    val dialogStateChanged: Boolean,
    val keyboardStateChanged: Boolean,
    val numericBadgeDeltas: List<String>,
    val stateTransitions: List<String>,
    val urlOrAddressChanges: List<String>,
    val appearedElements: List<String>,
    val disappearedElements: List<String>,
    val microEventSummary: List<String>,
    val proofTokens: Set<String>,
    val strictProofSummary: String,
    val actionSignature: String
)

data class RepeatActionGuardResult(
    val shouldBlockRepeat: Boolean,
    val reasonPrompt: String,
    val userFriendlyNote: String
)

enum class TaskIntentProfile {
    OPEN_APP_ONLY,
    READ_AND_SPEAK_ARTICLE,
    SEARCH_AND_OPEN,
    INTERACTIVE_ACTION
}

/**
 * Visionless, Event-Driven Millisecond Action-Effect & Task-Completion Detection Engine.
 *
 * Designed specifically so the agent:
 * 1. Detects within milliseconds via Accessibility micro-events + structured UI tree deltas
 *    exact transitions (including numeric badge/tab counter increments like "1 open tab" -> "2 open tabs",
 *    checkbox/toggle state flips, address/URL bar changes, dialog transitions, and window/package changes)
 *    with ZERO screenshots required.
 * 2. Prevents terminal/idempotent action loops (e.g., tapping Chrome's "+ / New tab" 50 times after
 *    Tab #2 already opened).
 * 3. Strictly enforces literal user scope & explicit stop/hold/negative commands.
 */
object StepEffectDetectionEngine {

    private val INTEGER_REGEX = Regex("\\b(\\d{1,5})\\b")

    private val ADDRESS_ID_HINTS = listOf(
        "url_bar", "omnibox", "address", "search_box", "location_bar", "search_src_text"
    )

    private val TERMINAL_IDEMPOTENT_LABEL_HINTS = listOf(
        "new tab", "plus", "add tab", "create", "submit", "confirm", "send",
        "save", "done", "apply", "follow", "subscribe", "join", "install",
        "नया टैब", "नयी टैब", "भेजें", "सेव"
    )

    private val TERMINAL_IDEMPOTENT_RES_ID_HINTS = listOf(
        "new_tab", "tab_plus", "add_tab", "fab", "submit", "send_btn", "confirm", "save"
    )

    fun buildActionSignature(
        action: AgentActionType,
        targetLabel: String? = null,
        targetViewId: String? = null,
        appNameOrPackage: String? = null,
        typedText: String? = null,
        packageName: String = ""
    ): String {
        val normLabel = targetLabel.orEmpty().trim().lowercase().replace(Regex("\\s+"), " ").take(48)
        val normId = targetViewId.orEmpty().substringAfterLast('/').trim().lowercase()
        val normApp = appNameOrPackage.orEmpty().trim().lowercase()
        val normPkg = packageName.trim().lowercase()
        return when (action) {
            AgentActionType.OPEN_APP, AgentActionType.OPEN_ACTIVITY, AgentActionType.OPEN_URL ->
                "${action.name}:$normApp"
            AgentActionType.TYPE ->
                "${action.name}:$normId|${typedText.orEmpty().trim().lowercase().take(32)}"
            else ->
                "${action.name}:$normPkg|$normId|$normLabel"
        }
    }

    fun analyzeStepTransition(
        before: UiStateFingerprint,
        after: UiStateFingerprint,
        action: AgentActionType,
        targetLabel: String? = null,
        targetViewId: String? = null,
        appNameOrPackage: String? = null,
        typedText: String? = null,
        pressEnter: Boolean = false,
        executionOutcome: String = "",
        recentMicroEvents: List<String> = emptyList()
    ): StepEffectReport {
        val outcomeLower = executionOutcome.lowercase()
        val executionFailed = outcomeLower.startsWith("failed") ||
            outcomeLower.contains("failed") ||
            outcomeLower.contains("could not") ||
            outcomeLower.contains("shifted or disappeared")

        val actionSig = buildActionSignature(
            action = action,
            targetLabel = targetLabel,
            targetViewId = targetViewId,
            appNameOrPackage = appNameOrPackage,
            typedText = typedText,
            packageName = before.packageName
        )

        val packageChanged = before.packageName != after.packageName && after.packageName.isNotBlank()
        val activityChanged = before.activityShortName != after.activityShortName &&
            after.activityShortName.isNotBlank()
        val dialogStateChanged = before.hasDialogOverlay != after.hasDialogOverlay
        val keyboardStateChanged = before.isKeyboardVisible != after.isKeyboardVisible
        val toastChanged = after.recentToastText.isNotBlank() &&
            !after.recentToastText.equals(before.recentToastText, ignoreCase = true)

        // 1. Numeric badge / tab counter / quantity deltas (e.g., "1 open tab" -> "2 open tabs", "1" -> "2")
        val numericDeltas = detectNumericCounterDeltas(before.elements, after.elements)

        // 2. State transitions (checked, selected, focused, enabled)
        val stateTransitions = detectElementStateTransitions(before.elements, after.elements)

        // 3. Address bar / URL / title mutations
        val urlChanges = detectUrlOrAddressBarChanges(before.elements, after.elements)

        // 4. Appeared & disappeared elements
        val beforeKeys = before.elements.map { it.identityKey }.toSet()
        val afterKeys = after.elements.map { it.identityKey }.toSet()
        val appearedNodes = after.elements.filter { it.identityKey !in beforeKeys && it.semanticText.isNotBlank() }
        val disappearedNodes = before.elements.filter { it.identityKey !in afterKeys && it.semanticText.isNotBlank() }
        val appearedLabels = appearedNodes.map { it.semanticText.take(40) }.distinct().take(8)
        val disappearedLabels = disappearedNodes.map { it.semanticText.take(40) }.distinct().take(8)

        // 5. Typed text presence verification
        val trimmedTyped = typedText.orEmpty().trim()
        val typedProbe = trimmedTyped.take(12).lowercase()
        val typedTextPresent = if (action == AgentActionType.TYPE && typedProbe.isNotBlank()) {
            after.elements.any { el ->
                el.semanticText.lowercase().contains(typedProbe) ||
                    el.rawText.lowercase().contains(typedProbe)
            }
        } else {
            true
        }

        // 6. Micro-event signals from AccessibilityService
        val cleanMicro = recentMicroEvents.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(8)
        val hasContentOrWindowMicro = cleanMicro.any { evt ->
            evt.contains("WINDOW_STATE") ||
                evt.contains("CONTENT_CHANGED") ||
                evt.contains("TEXT_CHANGED") ||
                evt.contains("SELECTED") ||
                evt.contains("NOTIFICATION")
        }
        val hasScrollMicro = cleanMicro.any { it.contains("SCROLLED") }
        val hasTextMicro = cleanMicro.any { it.contains("TEXT_CHANGED") }

        val targetRemovedOrChanged = if (!targetLabel.isNullOrBlank() || !targetViewId.isNullOrBlank()) {
            val beforeMatched = before.elements.any { matchesTarget(it, targetLabel, targetViewId) }
            val afterStillIdentical = after.elements.any { el ->
                matchesTarget(el, targetLabel, targetViewId) &&
                    before.elements.any { b -> b.identityKey == el.identityKey && b.isChecked == el.isChecked && b.isSelected == el.isSelected }
            }
            beforeMatched && !afterStillIdentical
        } else {
            false
        }

        val anyStructuralDelta = packageChanged ||
            activityChanged ||
            dialogStateChanged ||
            keyboardStateChanged ||
            toastChanged ||
            numericDeltas.isNotEmpty() ||
            stateTransitions.isNotEmpty() ||
            urlChanges.isNotEmpty() ||
            appearedLabels.isNotEmpty() ||
            disappearedLabels.isNotEmpty()

        val isStrictlyConfirmed = when {
            executionFailed -> false
            action == AgentActionType.WAIT ||
                action == AgentActionType.PEEK_NOTIFICATIONS ||
                action == AgentActionType.INSPECT_APP ||
                action == AgentActionType.CLIPBOARD_SET ||
                action == AgentActionType.CLIPBOARD_GET ||
                action == AgentActionType.MEDIA_CONTROL ||
                action == AgentActionType.DEVICE_UTILITY ||
                action == AgentActionType.KEY_PRESS ||
                action == AgentActionType.HIGHLIGHT_SCREEN ||
                action == AgentActionType.DIAL_NUMBER ||
                action == AgentActionType.SEND_SMS ||
                action == AgentActionType.SHARE_TEXT ||
                action == AgentActionType.SYSTEM_SETTINGS -> true

            action == AgentActionType.OPEN_APP ||
                action == AgentActionType.OPEN_ACTIVITY ||
                action == AgentActionType.OPEN_URL -> {
                val targetPkgOrName = appNameOrPackage.orEmpty().trim().lowercase()
                val alreadyInTargetPkg = targetPkgOrName.isNotBlank() &&
                    !after.isOwnTapMindApp &&
                    (after.packageName.lowercase().contains(targetPkgOrName) ||
                        (targetPkgOrName.contains("chrome") && after.packageName.equals("com.android.chrome", ignoreCase = true)))
                !after.isOwnTapMindApp && (anyStructuralDelta || alreadyInTargetPkg)
            }

            action == AgentActionType.CLICK ||
                action == AgentActionType.TAP_XY ||
                action == AgentActionType.LONG_CLICK -> {
                anyStructuralDelta || targetRemovedOrChanged
            }

            action == AgentActionType.TYPE -> {
                (typedTextPresent && (anyStructuralDelta || hasTextMicro)) ||
                    (pressEnter && (anyStructuralDelta || hasContentOrWindowMicro))
            }

            action == AgentActionType.SCROLL -> {
                appearedLabels.isNotEmpty() || disappearedLabels.isNotEmpty() || hasScrollMicro
            }

            action == AgentActionType.SWIPE -> {
                anyStructuralDelta || hasContentOrWindowMicro
            }

            action == AgentActionType.BACK -> {
                anyStructuralDelta || hasContentOrWindowMicro
            }

            else -> anyStructuralDelta
        }

        val proofTokens = buildProofTokens(
            after = after,
            numericDeltas = numericDeltas,
            stateTransitions = stateTransitions,
            urlChanges = urlChanges,
            appearedLabels = appearedLabels
        )

        val pkgDiff = if (packageChanged) {
            "App changed: ${before.packageName.substringAfterLast('.')} -> ${after.packageName.substringAfterLast('.')}"
        } else {
            "App: ${after.packageName.substringAfterLast('.').ifBlank { "unknown" }}"
        }

        val summary = buildString {
            if (isStrictlyConfirmed) {
                append("[VERIFIED_BY_UI_TREE_DELTA] ✓ ($pkgDiff")
            } else {
                append("[NO_EFFECTIVE_UI_DELTA] ✗ ($pkgDiff")
            }
            if (activityChanged) append(" | Activity -> ${after.activityShortName}")
            if (dialogStateChanged) append(if (after.hasDialogOverlay) " | Dialog OPENED" else " | Dialog CLOSED")
            if (keyboardStateChanged) append(if (after.isKeyboardVisible) " | Keyboard OPEN" else " | Keyboard HIDDEN")
            if (numericDeltas.isNotEmpty()) append(" | COUNTER_DELTA: [${numericDeltas.joinToString("; ")}]")
            if (stateTransitions.isNotEmpty()) append(" | STATE_CHANGE: [${stateTransitions.joinToString("; ")}]")
            if (urlChanges.isNotEmpty()) append(" | ADDRESS_CHANGE: [${urlChanges.joinToString("; ")}]")
            if (toastChanged) append(" | TOAST: '${after.recentToastText.take(60)}'")
            if (appearedLabels.isNotEmpty()) append(" | New UI: [${appearedLabels.joinToString(", ")}]")
            if (disappearedLabels.isNotEmpty()) append(" | Gone UI: [${disappearedLabels.take(4).joinToString(", ")}]")
            if (cleanMicro.isNotEmpty()) append(" | MicroEvents: [${cleanMicro.take(5).joinToString(", ")}]")
            if (action == AgentActionType.TYPE && !typedTextPresent && trimmedTyped.isNotBlank()) {
                append(" | ⚠️ TYPED TEXT '${trimmedTyped.take(20)}' NOT VISIBLE IN FIELD")
            }
            if (after.isScreenLoading) append(" | ⏳ STILL_LOADING")
            append(")")
        }

        return StepEffectReport(
            isStrictlyConfirmed = isStrictlyConfirmed,
            packageChanged = packageChanged,
            activityChanged = activityChanged,
            dialogStateChanged = dialogStateChanged,
            keyboardStateChanged = keyboardStateChanged,
            numericBadgeDeltas = numericDeltas,
            stateTransitions = stateTransitions,
            urlOrAddressChanges = urlChanges,
            appearedElements = appearedLabels,
            disappearedElements = disappearedLabels,
            microEventSummary = cleanMicro,
            proofTokens = proofTokens,
            strictProofSummary = summary,
            actionSignature = actionSig
        )
    }

    /**
     * Prevents endless looping (such as clicking Chrome's "New tab / +" 50 times after Tab #2 already opened!)
     * when the immediately preceding action ALREADY succeeded mechanically with a real UI delta and the user
     * did NOT ask for repeated/multiple executions.
     */
    fun checkIdempotentActionRepeatGuard(
        action: AgentActionType,
        targetLabel: String?,
        targetViewId: String?,
        appNameOrPackage: String?,
        typedText: String?,
        currentPackage: String,
        activeGoal: String,
        lastExecutedActionSignature: String,
        lastStepConfirmedSuccess: Boolean,
        lastEffectReport: StepEffectReport?,
        consecutiveSameSignatureCount: Int
    ): RepeatActionGuardResult {
        if (!lastStepConfirmedSuccess || lastExecutedActionSignature.isBlank() || lastEffectReport == null || !lastEffectReport.isStrictlyConfirmed) {
            return RepeatActionGuardResult(false, "", "")
        }
        // Only guard repeating clickable/terminal/open actions — never block SCROLL, BACK, WAIT, TYPE, KEY_PRESS
        if (action !in setOf(AgentActionType.CLICK, AgentActionType.LONG_CLICK, AgentActionType.OPEN_APP)) {
            return RepeatActionGuardResult(false, "", "")
        }
        if (goalRequestsRepetition(activeGoal)) {
            return RepeatActionGuardResult(false, "", "")
        }
        val candidateSig = buildActionSignature(
            action = action,
            targetLabel = targetLabel,
            targetViewId = targetViewId,
            appNameOrPackage = appNameOrPackage,
            typedText = typedText,
            packageName = currentPackage
        )
        if (candidateSig != lastExecutedActionSignature) {
            return RepeatActionGuardResult(false, "", "")
        }

        val combinedTarget = "${targetLabel.orEmpty()} ${targetViewId.orEmpty()}".lowercase()
        val isTerminalControl = action == AgentActionType.OPEN_APP ||
            TERMINAL_IDEMPOTENT_LABEL_HINTS.any { combinedTarget.contains(it) } ||
            TERMINAL_IDEMPOTENT_RES_ID_HINTS.any { combinedTarget.contains(it) } ||
            lastEffectReport.numericBadgeDeltas.isNotEmpty() ||
            lastEffectReport.stateTransitions.isNotEmpty() ||
            lastEffectReport.packageChanged

        // Block immediately on 2nd consecutive identical confirmed click for terminal/counter-changing controls (like "New tab"),
        // or on any repeat >= 1 for same confirmed OPEN_APP / toggle / counter increment!
        if (isTerminalControl || consecutiveSameSignatureCount >= 1) {
            val proofDetails = buildList {
                if (lastEffectReport.numericBadgeDeltas.isNotEmpty()) {
                    add("Counter changed: ${lastEffectReport.numericBadgeDeltas.joinToString(", ")}")
                }
                if (lastEffectReport.stateTransitions.isNotEmpty()) {
                    add("State changed: ${lastEffectReport.stateTransitions.joinToString(", ")}")
                }
                if (lastEffectReport.appearedElements.isNotEmpty()) {
                    add("Appeared: ${lastEffectReport.appearedElements.take(4).joinToString(", ")}")
                }
                if (lastEffectReport.packageChanged) {
                    add("App opened: ${currentPackage.substringAfterLast('.')}")
                }
            }.joinToString(" | ").ifBlank { lastEffectReport.strictProofSummary }

            return RepeatActionGuardResult(
                shouldBlockRepeat = true,
                reasonPrompt = "🛑 [ANTI_REPEAT_COMPLETION_LOCK]: DO NOT repeat `$candidateSig`! Your previous execution of this EXACT action ALREADY SUCCEEDED with verified UI delta ($proofDetails). " +
                    "If the user's goal ('$activeGoal') is already satisfied by this change, call `finish_task` IMMEDIATELY with `verificationEvidence` quoting this delta! Only choose a different control if a separate remaining step is still incomplete.",
                userFriendlyNote = "🛡️ Action Lock: पिछला स्टेप पहले ही पूरा हो चुका है ($proofDetails) — दोहराया नहीं गया।"
            )
        }
        return RepeatActionGuardResult(false, "", "")
    }

    fun detectNumericCounterDeltas(
        before: List<UiElementFingerprint>,
        after: List<UiElementFingerprint>
    ): List<String> {
        val deltas = mutableListOf<String>()
        val usedBeforeIndices = HashSet<Int>()

        for (afterEl in after) {
            val afterText = afterEl.semanticText.trim()
            if (afterText.isBlank()) continue
            val afterNums = extractNumbers(afterText)
            if (afterNums.isEmpty()) continue
            val afterSkeleton = skeletonWithoutDigits(afterText)

            var matchIdx = -1
            // Priority 1: matching non-blank viewIdName
            if (afterEl.normalizedViewId.isNotBlank()) {
                matchIdx = before.indices.firstOrNull { idx ->
                    idx !in usedBeforeIndices &&
                        before[idx].normalizedViewId == afterEl.normalizedViewId &&
                        extractNumbers(before[idx].semanticText).isNotEmpty()
                } ?: -1
            }
            // Priority 2: matching semantic skeleton + shortClass (e.g., "<N> open tab(s)" -> "<N> open tab(s)")
            if (matchIdx < 0 && afterSkeleton.isNotBlank()) {
                matchIdx = before.indices.firstOrNull { idx ->
                    idx !in usedBeforeIndices &&
                        before[idx].shortClass == afterEl.shortClass &&
                        extractNumbers(before[idx].semanticText).isNotEmpty() &&
                        skeletonWithoutDigits(before[idx].semanticText) == afterSkeleton
                } ?: -1
            }
            // Priority 3: tab/badge control with bare number text ("1" -> "2") and same class + tab context
            if (matchIdx < 0 && afterSkeleton.isBlank() &&
                (afterEl.normalizedViewId.contains("tab") || afterEl.contentDesc.contains("tab", ignoreCase = true) || afterText.length <= 4)
            ) {
                matchIdx = before.indices.firstOrNull { idx ->
                    val bText = before[idx].semanticText.trim()
                    idx !in usedBeforeIndices &&
                        before[idx].shortClass == afterEl.shortClass &&
                        skeletonWithoutDigits(bText).isBlank() &&
                        extractNumbers(bText).isNotEmpty() &&
                        (before[idx].normalizedViewId.contains("tab") || before[idx].contentDesc.contains("tab", ignoreCase = true) || bText.length <= 4)
                } ?: -1
            }

            if (matchIdx >= 0) {
                usedBeforeIndices.add(matchIdx)
                val beforeText = before[matchIdx].semanticText.trim()
                val beforeNums = extractNumbers(beforeText)
                if (beforeNums != afterNums) {
                    val idPrefix = afterEl.normalizedViewId.takeIf { it.isNotBlank() }?.let { "$it: " }.orEmpty()
                    deltas.add("${idPrefix}'${beforeText.take(40)}' -> '${afterText.take(40)}'")
                }
            }
        }
        return deltas.distinct().take(6)
    }

    private fun detectElementStateTransitions(
        before: List<UiElementFingerprint>,
        after: List<UiElementFingerprint>
    ): List<String> {
        val out = mutableListOf<String>()
        for (afterEl in after) {
            val match = before.firstOrNull { b ->
                (afterEl.normalizedViewId.isNotBlank() && b.normalizedViewId == afterEl.normalizedViewId &&
                    b.semanticText.equals(afterEl.semanticText, ignoreCase = true)) ||
                    (afterEl.semanticText.isNotBlank() && b.semanticText.equals(afterEl.semanticText, ignoreCase = true) &&
                        b.shortClass == afterEl.shortClass)
            } ?: continue
            val name = afterEl.semanticText.ifBlank { afterEl.normalizedViewId }.take(32)
            if (match.isChecked != afterEl.isChecked) {
                out.add("checked:${match.isChecked}->${afterEl.isChecked} '$name'")
            }
            if (match.isSelected != afterEl.isSelected) {
                out.add("selected:${match.isSelected}->${afterEl.isSelected} '$name'")
            }
            if (match.isFocused != afterEl.isFocused && afterEl.isFocused) {
                out.add("focused '$name'")
            }
            if (match.isEnabled != afterEl.isEnabled) {
                out.add("enabled:${match.isEnabled}->${afterEl.isEnabled} '$name'")
            }
        }
        return out.distinct().take(6)
    }

    private fun detectUrlOrAddressBarChanges(
        before: List<UiElementFingerprint>,
        after: List<UiElementFingerprint>
    ): List<String> {
        val out = mutableListOf<String>()
        for (afterEl in after) {
            val isAddr = ADDRESS_ID_HINTS.any { afterEl.normalizedViewId.contains(it) }
            if (!isAddr) continue
            val match = before.firstOrNull { it.normalizedViewId == afterEl.normalizedViewId }
            val beforeVal = match?.rawText?.ifBlank { match.semanticText }.orEmpty().trim()
            val afterVal = afterEl.rawText.ifBlank { afterEl.semanticText }.trim()
            if (afterVal.isNotBlank() && !afterVal.equals(beforeVal, ignoreCase = true)) {
                out.add("${afterEl.normalizedViewId}: '${beforeVal.take(36)}' -> '${afterVal.take(48)}'")
            }
        }
        return out.distinct().take(4)
    }

    private fun matchesTarget(
        el: UiElementFingerprint,
        targetLabel: String?,
        targetViewId: String?
    ): Boolean {
        val normId = targetViewId.orEmpty().substringAfterLast('/').trim()
        if (normId.isNotBlank() && el.normalizedViewId.equals(normId, ignoreCase = true)) {
            return true
        }
        val normLbl = targetLabel.orEmpty().trim()
        return normLbl.isNotBlank() &&
            (el.label.equals(normLbl, ignoreCase = true) ||
                el.contentDesc.equals(normLbl, ignoreCase = true) ||
                el.rawText.equals(normLbl, ignoreCase = true))
    }

    private fun buildProofTokens(
        after: UiStateFingerprint,
        numericDeltas: List<String>,
        stateTransitions: List<String>,
        urlChanges: List<String>,
        appearedLabels: List<String>
    ): Set<String> {
        val tokens = linkedSetOf<String>()
        fun addTextTokens(s: String, allowSingleDigit: Boolean = false) {
            s.lowercase()
                .split(Regex("[^\\p{L}\\p{N}:%°@.+_-]+"))
                .map { it.trim('.', '-', '_', ':') }
                .filter { it.length >= 2 || (allowSingleDigit && it.isNotEmpty() && it.all(Char::isDigit)) }
                .forEach { tokens.add(it) }
        }
        after.packageName.split('.', '_', '-').filter { it.length >= 3 }.forEach { tokens.add(it.lowercase()) }
        numericDeltas.forEach { addTextTokens(it, allowSingleDigit = true) }
        stateTransitions.forEach { addTextTokens(it) }
        urlChanges.forEach { addTextTokens(it) }
        appearedLabels.forEach { addTextTokens(it) }
        return tokens
    }

    private fun extractNumbers(text: String): List<Int> {
        return INTEGER_REGEX.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
    }

    private fun skeletonWithoutDigits(text: String): String {
        return text.lowercase()
            .replace(Regex("\\d+"), "#")
            .replace(Regex("tabs\\b"), "tab")
            .replace(Regex("items\\b"), "item")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun goalRequestsRepetition(goal: String): Boolean {
        val clean = goal.lowercase().trim()
        if (clean.isBlank()) return false
        val explicitMultiNum = Regex("\\b([2-9]|1\\d|[2-9]\\d)\\s*(tabs?|times?|bar|baar|pages?|items?|photos?|pictures?|tab)\\b")
        if (explicitMultiNum.containsMatchIn(clean)) return true
        val repeatPhrases = listOf(
            "multiple", "several", "again", "another tab", "one more", "ek aur", "और खोल", "एक और",
            "phir se", "dobara", "दोबारा", "फिर से", "har ek", "all tabs", "several times"
        )
        return repeatPhrases.any { clean.contains(it) }
    }

    /**
     * Strict Hold/Stop/Negative detector across Hindi (Devanagari), Hinglish, and English voice/text commands.
     */
    fun isExplicitUserHoldOrPauseCommand(text: String): Boolean {
        val clean = text.trim().lowercase().replace(Regex("\\s+"), " ")
        if (clean.isBlank()) return false

        // Keep explicit positive execution commands excluded unless paired with direct stop/hold phrases
        val exactOrContainsHold = listOf(
            "रुक जाओ", "रुक जा", "रुको", "रुकिए", "यहीं रुको", "वहीं रुको", "वही रुक",
            "अभी रुक", "रोको", "रोक दो", "बंद करो", "बस करो", "आगे मत", "मत करो", "ना करो", "नहीं करो",
            "मत दबाओ", "मत क्लिक", "ना क्लिक", "रहने दो", "छोड़ दो", "खत्म करो",
            "ruk jao", "ruk ja", "ruko", "rukiye", "wahi ruko", "wahin ruko", "yahi ruko", "yahin ruko",
            "abhi ruko", "rok do", "band karo", "bas karo", "aage mat", "mat karo", "na karo", "nahi karo",
            "mat dabao", "mat click", "na click", "rehne do", "chhod do",
            "stop", "wait", "hold on", "pause", "don't click", "dont click", "do not click",
            "don't do", "dont do", "do not do", "stop right there", "stay there", "stop there"
        )
        if (exactOrContainsHold.any { phrase ->
                if (phrase in setOf("stop", "wait", "pause")) {
                    Regex("\\b${Regex.escape(phrase)}\\b").containsMatchIn(clean)
                } else {
                    clean.contains(phrase)
                }
            }
        ) {
            return true
        }
        return false
    }

    fun isExplicitNegativeProhibitionCommand(text: String): Boolean {
        val clean = text.trim().lowercase().replace(Regex("\\s+"), " ")
        if (clean.isBlank()) return false
        val negatives = listOf(
            "ना करो", "मत करो", "नहीं करना", "ना कर", "मत दबाओ", "मत क्लिक", "ना क्लिक", "मत चलाओ",
            "na karo", "mat karo", "nahi karna", "na kar", "mat dabao", "mat click", "na click",
            "don't", "dont", "do not", "never click", "skip it"
        )
        return negatives.any { clean.contains(it) }
    }

    /**
     * Detects when AI's conversational response indicates it acknowledged stopping/pausing
     * without emitting an action tool, so we lock PAUSED state instead of looping back into work.
     */
    fun isAiReplyIndicatingHoldOrStop(aiReply: String): Boolean {
        val clean = aiReply.trim().lowercase()
        if (clean.isBlank()) return false
        val cues = listOf(
            "मैं रुक गया", "यहीं रुक गया", "रुक गया हूँ", "रुक गई हूँ", "पॉज़ कर दिया",
            "रुका हुआ हूँ", "नहीं कर रहा", "क्लिक नहीं कर रहा", "आगे नहीं बढ़ रहा",
            "ruk gaya", "ruk gayi", "ruka hua", "nahi kar raha", "stopped", "paused", "halted", "holding here"
        )
        return cues.any { clean.contains(it) }
    }

    /**
     * True when the user asked ONLY to open an app and stop there (e.g., "केवल Chrome खोलो",
     * "Chrome खोलो और वहीं रुक जाओ"), with ZERO request to search, sign in, or tap onboarding dialogs.
     */
    fun isSimpleOpenOnlyScopeGoal(goal: String): Boolean {
        val clean = goal.trim().lowercase().replace(Regex("\\s+"), " ")
        if (clean.isBlank()) return false
        val hasOpenIntent = clean.contains("खोल") || clean.contains("khol") || Regex("\\bopen\\b").containsMatchIn(clean)
        if (!hasOpenIntent) return false

        val hasExtraActionVerb = listOf(
            "सर्च", "search", "ढूंढ", "dhund", "खोज", "khoj",
            "टाइप", "type", "लिख", "likh",
            "टैब", "tab", "डाउनलोड", "download", "चला", "play", "भेज", "send",
            "क्लिक कर", "click ", "tap ", "लॉगिन", "login", "साइन", "sign",
            "सेटिंग", "setting", "बुक", "book", "ऑर्डर", "order",
            "खोलकर", "खोल के", "kholkar", "khol ke"
        ).any { verb ->
            if (verb == "खोल के" || verb == "खोलकर" || verb == "kholkar" || verb == "khol ke") {
                // "Chrome खोल के रुक जाओ" is STILL open-only if followed by stop/ruk
                clean.contains(verb) && !clean.contains("रुक") && !clean.contains("ruk") && !clean.contains("stop")
            } else {
                clean.contains(verb)
            }
        }
        if (hasExtraActionVerb) return false

        return clean.contains("केवल") ||
            clean.contains("सिर्फ") ||
            clean.contains("बस") ||
            clean.contains("रुक") ||
            clean.contains("ruk") ||
            clean.contains("only") ||
            clean.contains("just open") ||
            clean.contains("stop") ||
            clean.split(" ").size <= 5
    }

    /**
     * Classifies user's task intent so the Final Completion Audit applies exact strictness
     * (e.g. READ_AND_SPEAK_ARTICLE rejects image-only viewers and demands real article prose + speech!).
     */
    fun classifyTaskIntentProfile(goal: String): TaskIntentProfile {
        val clean = goal.trim().lowercase().replace(Regex("\\s+"), " ")
        if (clean.isBlank()) return TaskIntentProfile.INTERACTIVE_ACTION
        if (isSimpleOpenOnlyScopeGoal(clean)) return TaskIntentProfile.OPEN_APP_ONLY

        val hasReadOrSpeakVerb = listOf(
            "पढ़ के सुनाओ", "पढ़कर सुनाओ", "पढ़ के बताओ", "पढ़कर बताओ", "सुनाओ", "बोल के बताओ",
            "read aloud", "read it to me", "read out", "read this", "read me",
            "padh ke sunao", "padhkar sunao", "padh ke batao", "sunao", "summarize", "summary"
        ).any { clean.contains(it) }
        val hasArticleNoun = listOf(
            "आर्टिकल", "लेख", "न्यूज़", "न्यूज", "ब्लॉग", "article", "news", "blog",
            "wikipedia", "wiki", "story", "post", "page", "रिपोर्ट", "report"
        ).any { clean.contains(it) }

        if ((hasReadOrSpeakVerb && (hasArticleNoun || clean.contains("खोल") || clean.contains("open"))) ||
            (hasArticleNoun && (clean.contains("पढ़") || clean.contains("read") || clean.contains("सुना")))
        ) {
            return TaskIntentProfile.READ_AND_SPEAK_ARTICLE
        }
        if (clean.contains("सर्च") || clean.contains("search") || clean.contains("खोज") || clean.contains("ढूंढ")) {
            return TaskIntentProfile.SEARCH_AND_OPEN
        }
        return TaskIntentProfile.INTERACTIVE_ACTION
    }
}
