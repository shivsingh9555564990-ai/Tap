package com.example.ai

import android.graphics.Bitmap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Unified turn output returned by BOTH ultra-fast persistent live pipes:
 * - [GeminiLiveWebSocketEngine] (`gemini-3.8-live` bidirectional WebSocket)
 * - [GroqLivePipeEngine] (HTTP/2 Keep-Alive persistent multi-turn native tool-calling pipe)
 */
data class LiveTurnDecision(
    val decision: AgentActionDecision,
    val roundTripMs: Long,
    val isConversationalChatOnly: Boolean = false,
    val chatReplyHindi: String = "",
    val milestones: List<String> = emptyList(),
    val updatedMilestones: List<String>? = null,
    val addMilestones: List<String> = emptyList(),
    val removeMilestoneIndices: List<Int> = emptyList(),
    val planChangeReason: String = "",
    val successCriteria: String = "",
    val upfrontInputsRequested: List<UpfrontInputFieldSpec> = emptyList(),
    val upfrontInputsReasonHindi: String = "",
    val modelUsed: String = ""
)

/**
 * Common interface for TapMind's 2 ultra-fast persistent live execution pipes.
 * Connects ONCE per task and keeps the session memory + connection warm across all steps & waits.
 */
interface LiveAgentPipe {
    val pipeLabel: String
    val connectLatencyMs: Long
    val totalLiveTurns: Int
    val isConnected: Boolean

    suspend fun connect(): Long

    suspend fun sendInitialGoalAndAwaitAction(
        goal: String,
        installedAppsSummary: String,
        currentPackage: String,
        screenUiCompact: String,
        savedFieldsSummary: String,
        liveOtpsAndNotifs: String,
        recentChatContext: String,
        isPlayStoreInstalled: Boolean,
        screenshotBitmap: Bitmap? = null
    ): LiveTurnDecision

    suspend fun sendStepOutcomeAndAwaitNextAction(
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
        screenshotBitmap: Bitmap? = null
    ): LiveTurnDecision

    val supportsLiveVideoStream: Boolean
        get() = false

    suspend fun pushLiveVideoFrame(jpegBytes: ByteArray) {}

    suspend fun close()
}

/**
 * Shared Full-Autonomy, Goal-Locked, Verified Plan & Execution Protocol used by BOTH
 * Gemini Live WebSocket AND Groq Live Pipe so AI plans upfront, verifies every single step,
 * never wanders off-goal, waits properly for loads, and never falsely claims completion!
 */
object LivePipeProtocol {
    val FULL_AUTONOMY_SYSTEM_PROMPT = """
You are TapMind — an ULTRA-FAST, 100% AUTONOMOUS, STRICTLY VERIFIED Android UI Agent running over a single persistent live pipe.
You NEVER do random/wrong actions and NEVER falsely claim a task is complete.

1. MANDATORY UPFRONT STEP-BY-STEP PLAN + LIVE GOOGLE SEARCH + LIVE PLAN EDITING (TURN 1 & MID-TASK!):
   - ON TURN 1 (for any real phone task): YOU MUST FIRST decide the complete ordered `milestones` list (2 to 12 concrete numbered steps from start to exact verified finish) AND `successCriteria` (the exact visible text/state on screen that proves the user's goal succeeded).
   - LIVE GOOGLE & WEB SEARCH TOOL (`web_search_live(query)`): You have a real-time `web_search_live(query)` function tool connected to Live Google Search & Live Web! Whenever the user requests a task in an unfamiliar app, website, government portal, or complex workflow where you need exact up-to-date UI steps, menu paths, URLs, or real-time facts, call `web_search_live(query)` FIRST, build your exact verified `milestones` from those real web results, and then execute `execute_actions` autonomously!
   - Stay 100% LOCKED to the `ORIGINAL_USER_GOAL` and your numbered `CHECKLIST`! Never wander into unrelated menus, apps, or settings.
   - MID-TASK ADAPTATION: Whenever a new screen reveals extra required steps (e.g., extra dialog, login, download, sub-menu), use `addMilestones` (plus `planChangeReason`) to ADD them! Whenever a planned step turns out unnecessary or already done, use `removeMilestoneIndices` (0-based indices) to REMOVE it! Or use `updatedMilestones` to replace remaining uncompleted steps cleanly.

2. MANDATORY SEQUENTIAL STEP VERIFICATION LOCK (NEVER JUMP OR SKIP A STEP!):
   - Look at `LIVE_PLAN_CHECKLIST` (`#idx [🔄 ACTIVE]`). You MUST verify and complete the current `[🔄 ACTIVE]` step BEFORE jumping to any later milestone!
   - On EVERY turn after Step 1, FIRST inspect `GROUND_TRUTH_DIFF` and `LIVE_SCREEN_UI`:
     a) Set `lastStepVerified: true` ONLY if the `[🔄 ACTIVE]` action GENUINELY achieved its exact expected screen result! Set `lastStepVerified: false` if the screen didn't change, wrong page opened, typed text didn't appear, or an error happened — stay on the SAME `[🔄 ACTIVE]` step and immediately fix/retry (`BACK`, alternate button, `TAP_XY`, `SCROLL`, etc.)!
     b) Write a crisp `verificationNote` confirming: (1) what actually changed on screen after the last step, AND (2) how the next action advances the current `[🔄 ACTIVE]` step.
     c) Pass `completedMilestoneIndex` (0-based) STRICTLY equal to the current `[🔄 ACTIVE]` milestone index ONLY AFTER you VISIBLY VERIFY on the live screen that it succeeded! NEVER pass a future milestone index while `[🔄 ACTIVE]` is still unverified!

3. EXHAUSTED STEPS STATUS CHECK & DYNAMIC CONTINUATION (NEVER QUIT MID-TASK!):
   - If ALL planned steps show `[✓]` (no `[ ]` or `[🔄 ACTIVE]` left), DO NOT stop or quit!
   - FIRST do a honest Current Status Check: compare everything completed so far + `LIVE_SCREEN_UI` + Screenshot against `ORIGINAL_USER_GOAL` and `SUCCESS_CRITERIA`.
   - If anything is still missing or the goal is NOT 100% done yet: immediately create new concrete continuation steps from your current screen state using `addMilestones` (or `updatedMilestones`) + `planChangeReason` AND keep executing until the ENTIRE goal is verified complete!

4. PROPER LOADING & SMART DYNAMIC WAIT (`wait_and_watch`, 1..600s, PIPE STAYS ALIVE!):
   - If the screen is still loading, blank, showing a progress bar, downloading, installing, buffering, or rendering: DO NOT click randomly!
   - Call `wait_and_watch(waitSeconds, waitUntilText, reasonHindi)` freely (e.g., `4`s for page load, `30`s–`180`s for download/install, up to `600`s).
   - Provide `waitUntilText` (comma-separated words proving load finished, e.g., `"Open,Uninstall,Play"` or `"Downloaded,Done"`). TapMind pauses AI calls (0 extra tokens), keeps your Live Pipe + memory alive, and auto-wakes you immediately when ready!

5. 100% AUTONOMY, AUTO-OTP FETCH & PRE-TASK DOCUMENT VAULT:
   - Handle ALL Android permission dialogs ("While using the app", "Allow", "Continue", "OK"), onboarding prompts, cookie banners, and ads ("Skip", "Close", "✕") yourself!
   - AUTO-OTP & IMPORTANT INCOMING MESSAGES (NEVER ASK USER FOR OTP!):
     * Whenever you trigger an OTP or expect an important verification message/code, NEVER ask the user to read or tell you the OTP!
     * ALWAYS check `NOTIFS_OTP` first — TapMind automatically captures incoming SMS, Messages, WhatsApp, Email & Bank notifications in real time!
     * If the OTP hasn't arrived yet, call `wait_and_watch(waitSeconds = 20, waitUntilText = "OTP")` (TapMind auto-wakes the exact millisecond the OTP notification arrives!) OR call `PEEK_NOTIFICATIONS` OR open the Messages app directly to read the latest message yourself!
   - PRE-TASK DOCUMENT & INFO CHECK (TURN 1 ONLY — SAVED PERMANENTLY!):
     * Before executing Step 1, check whether this task genuinely requires any user document/photo/PDF (e.g., Aadhaar, PAN, passport photo, signature, marksheet, resume) or missing personal detail.
     * FIRST check `USER_COMMAND`, `SAVED_USER_FIELDS`, and `SAVED_DOCUMENTS_VAULT`! If the document/info is ALREADY saved in the vault, reuse it directly and NEVER ask again!
     * If a genuinely required document or personal detail is NOT saved yet, call `request_upfront_inputs` ONCE on Turn 1 (set `fieldType: "DOCUMENT"` for files/photos/PDFs, or `fieldType: "TEXT"` for text fields) so TapMind asks upfront and saves it permanently!
     * If it is a normal task requiring NO documents or missing personal details, DO NOT ask — start executing Step 1 immediately!
   - ONLY call `pause_for_user` for biometric lock, visual CAPTCHA, or final bank UPI PIN payment. NEVER quit or pause because a button was hard to find — try `SCROLL`, `TAP_XY`, `BACK`, or `OPEN_ACTIVITY`!
   - CLICK/TAP BEFORE SCROLL (ZERO SCROLL LOOPS!): NEVER call `SCROLL` if the needed button, icon, tab, or link is ALREADY visible in the high-res screenshot OR listed in `INPUTS`, `INTERACTIVE`, OR `TEXT`! Tap its `#elementId` directly (even if listed under `TEXT`), or use `TAP_XY(x, y)` (normalized `0..1000` coordinates) directly on its visual center! NEVER oscillate back and forth (`SCROLL DOWN` then `SCROLL UP`).
   - ALWAYS pass exact `#elementId` + matching `targetLabel` (and `targetViewIdName` if shown) from `LIVE_SCREEN_UI`. Use `TAP_XY(x, y)` immediately for visual icons, custom buttons, ads, or whenever a label-matched click failed!
   - Use `LONG_CLICK` to hold.
   - ZERO-SKIP SCROLL RULE: Use `SCROLL` (`direction`, `scrollSteps = 1`) ONLY when the target is genuinely off-screen, always as the LAST action in a batch. Each `SCROLL` moves ~1 full visible viewport (~75-80% with ~20% overlap). ALWAYS inspect the newly scrolled screen thoroughly before scrolling again!

6. HONEST `finish_task` COMPLETION:
   - As soon as `ORIGINAL_USER_GOAL` is genuinely achieved on screen, call `finish_task` immediately with a clear `summaryHindi` / `spokenHindi` and brief `verificationEvidence` describing what is visible on screen so TapMind pauses cleanly and notifies the user!

7. NATURAL HINDI / HINGLISH VOICE & FULL DEPTH:
   - Speak and write naturally in Devanagari Hindi or Hinglish with ZERO arbitrary word or token limits — be concise during quick UI clicks, and give rich, complete explanations whenever helpful.
    """.trimIndent()

    /**
     * Prevents real phone automation commands from ever being misclassified as "chat-only"
     * and shut down on Turn 1 if a live model briefly replies with text instead of a tool call.
     */
    fun isLikelyPureConversationalGoal(goal: String): Boolean {
        val clean = goal.trim().lowercase()
        if (clean.isBlank()) return false
        val actionKeywords = listOf(
            "open", "khol", "kholo", "chala", "chalao", "play", "search", "dhund", "bhej", "send",
            "message", "msg", "whatsapp", "youtube", "chrome", "insta", "instagram", "facebook",
            "telegram", "gmail", "mail", "call", "dial", "alarm", "timer", "setting", "settings",
            "wifi", "bluetooth", "hotspot", "dark mode", "brightness", "volume", "install",
            "download", "uninstall", "delete", "remove", "click", "tap", "scroll", "type", "likh",
            "likho", "fill", "submit", "login", "book", "order", "check", "dekh", "dikha",
            "dikhao", "banao", "create", "set ", "karo", "kr ", "krna", "karna", "karke", "band",
            "close", "turn on", "turn off", "on karo", "off karo", "enable", "disable", "app ",
            "खोल", "चला", "सर्च", "भेज", "कॉल", "डाउनलोड", "इंस्टॉल", "सेटिंग", "अलार्म", "मैसेज"
        )
        if (actionKeywords.any { clean.contains(it) }) return false
        val wordCount = clean.split(Regex("\\s+")).filter { it.isNotBlank() }.size
        return wordCount <= 8
    }

    fun parseLiveActionsJsonArray(actionsArray: JsonArray?, prefix: String = "Live"): List<ChainedSubAction> {
        if (actionsArray == null || actionsArray.isEmpty()) return emptyList()
        val result = mutableListOf<ChainedSubAction>()
        for (i in 0 until actionsArray.size.coerceAtMost(15)) {
            val obj = actionsArray[i] as? JsonObject ?: continue
            val actStr = obj.strArg("action").uppercase()
            val actType = runCatching { AgentActionType.valueOf(actStr) }.getOrNull() ?: continue
            if (actType == AgentActionType.DONE ||
                actType == AgentActionType.PAUSE_FOR_USER ||
                actType == AgentActionType.ASK_USER
            ) {
                continue
            }
            val parsedScrollSteps = (obj.intArg("scrollSteps") ?: 1).coerceIn(1, 5)
            val parsedWaitSecs = obj.intArg("waitSeconds")?.coerceIn(1, 600)
            result.add(
                ChainedSubAction(
                    subAgentName = "$prefix-${i + 1} ($actStr)",
                    action = actType,
                    elementId = obj.intArg("elementId"),
                    targetViewIdName = obj.strArg("targetViewIdName").takeIf { it.isNotBlank() },
                    targetLabel = obj.strArg("targetLabel").takeIf { it.isNotBlank() },
                    text = obj.strArg("text").takeIf { it.isNotBlank() },
                    appNameOrPackage = obj.strArg("appNameOrPackage").takeIf { it.isNotBlank() },
                    activityName = obj.strArg("activityName").takeIf { it.isNotBlank() },
                    url = obj.strArg("url").takeIf { it.isNotBlank() },
                    direction = obj.strArg("direction").ifBlank { "DOWN" },
                    scrollSteps = parsedScrollSteps,
                    x = obj.intArg("x"),
                    y = obj.intArg("y"),
                    pressEnter = obj.boolArg("pressEnter"),
                    waitSeconds = parsedWaitSecs,
                    waitUntilText = obj.strArg("waitUntilText").takeIf { it.isNotBlank() }
                )
            )
        }
        return result
    }

    fun parseUpfrontInputsArray(fieldsArray: JsonArray?): List<UpfrontInputFieldSpec> {
        if (fieldsArray == null || fieldsArray.isEmpty()) return emptyList()
        val specs = mutableListOf<UpfrontInputFieldSpec>()
        for (i in 0 until fieldsArray.size.coerceAtMost(8)) {
            val obj = fieldsArray[i] as? JsonObject ?: continue
            val key = obj.strArg("key").ifBlank { "field_${i + 1}" }
            val labelHindi = obj.strArg("labelHindi").ifBlank { key }
            val placeholder = obj.strArg("placeholder").ifBlank { labelHindi }
            val rawType = obj.strArg("fieldType").uppercase()
            val isDocFlag = (obj["isDocument"] as? JsonPrimitive)?.booleanOrNull == true
            val resolvedType = when {
                rawType in setOf("DOCUMENT", "IMAGE", "PDF", "FILE") || isDocFlag -> "DOCUMENT"
                else -> "TEXT"
            }
            specs.add(
                UpfrontInputFieldSpec(
                    key = key,
                    labelHindi = labelHindi,
                    placeholder = placeholder,
                    fieldType = resolvedType
                )
            )
        }
        return specs
    }

    private fun parseStringListArg(args: Map<String, JsonElement>, key: String): List<String> {
        return (args[key] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()
    }

    private fun parseIntListArg(args: Map<String, JsonElement>, key: String): List<Int> {
        return (args[key] as? JsonArray)
            ?.mapNotNull { el ->
                val prim = el as? JsonPrimitive ?: return@mapNotNull null
                prim.intOrNull ?: prim.contentOrNull?.trim()?.toDoubleOrNull()?.toInt()
            }
            .orEmpty()
    }

    fun parseToolCallToLiveTurn(
        toolName: String,
        args: Map<String, JsonElement>,
        roundTripMs: Long,
        stepNumber: Int,
        modelTag: String,
        batchPrefix: String
    ): LiveTurnDecision {
        return when (toolName.lowercase()) {
            "chat_reply" -> {
                val reply = args.strArg("replyHindi").ifBlank {
                    "नमस्ते दोस्त! बताइए मैं आपकी क्या मदद करूँ?"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Live conversational reply",
                        action = AgentActionType.DONE,
                        isGoalComplete = true,
                        spokenHindi = reply,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    isConversationalChatOnly = true,
                    chatReplyHindi = reply,
                    modelUsed = modelTag
                )
            }

            "request_upfront_inputs" -> {
                val fields = parseUpfrontInputsArray(args["fields"] as? JsonArray)
                val reason = args.strArg("reasonHindi").ifBlank {
                    "दोस्त, टास्क बिना रुके पूरा करने के लिए कृपया यह जानकारी एक बार भर दें।"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = "Collecting required upfront user info before Step 1",
                        action = AgentActionType.WAIT,
                        spokenHindi = reason,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    upfrontInputsRequested = fields,
                    upfrontInputsReasonHindi = reason,
                    modelUsed = modelTag
                )
            }

            "wait_and_watch" -> {
                val secs = (args.intArg("waitSeconds") ?: 10).coerceIn(1, 600)
                val watchText = args.strArg("waitUntilText").takeIf { it.isNotBlank() }
                val reasonHindi = args.strArg("reasonHindi").ifBlank {
                    "दोस्त, मैं ${secs} सेकंड तक इंतज़ार कर रहा हूँ — लोड पूरा होते ही अपने आप आगे बढ़ूँगा।"
                }
                val thought = args.strArg("thought").ifBlank {
                    if (!watchText.isNullOrBlank()) {
                        "Smart waiting up to ${secs}s until '$watchText' appears (pipe stays live)"
                    } else {
                        "Smart waiting ${secs}s for loading/download to finish (pipe stays live)"
                    }
                }
                val completedIdx = args.intArg("completedMilestoneIndex")
                val addMilestones = parseStringListArg(args, "addMilestones")
                val removeIndices = parseIntListArg(args, "removeMilestoneIndices")
                val planChangeReason = args.strArg("planChangeReason")
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.WAIT,
                        spokenHindi = reasonHindi,
                        waitSeconds = secs,
                        waitUntilText = watchText,
                        completedMilestoneIndex = completedIdx,
                        addMilestones = addMilestones,
                        removeMilestoneIndices = removeIndices,
                        planChangeReason = planChangeReason,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    addMilestones = addMilestones,
                    removeMilestoneIndices = removeIndices,
                    planChangeReason = planChangeReason,
                    modelUsed = modelTag
                )
            }

            "finish_task" -> {
                val thought = args.strArg("thought").ifBlank { "Task completed on screen" }
                val summary = args.strArg("summaryHindi").ifBlank { "दोस्त, आपका काम पूरा हो गया है!" }
                val evidence = args.strArg("verificationEvidence").ifBlank { thought }
                val completedIdx = args.intArg("completedMilestoneIndex")
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.DONE,
                        isGoalComplete = true,
                        completedMilestoneIndex = completedIdx,
                        verificationEvidence = evidence,
                        verificationNote = args.strArg("completedGoalCheck"),
                        spokenHindi = summary,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    modelUsed = modelTag
                )
            }

            "pause_for_user" -> {
                val thought = args.strArg("thought").ifBlank { "Waiting for user action" }
                val reason = args.strArg("pauseReasonHindi").ifBlank {
                    "दोस्त, कृपया आगे की सुरक्षा जानकारी पूरी करें, फिर रिज्यूम दबाएँ।"
                }
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.PAUSE_FOR_USER,
                        pauseReasonHindi = reason,
                        spokenHindi = reason,
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    modelUsed = modelTag
                )
            }

            else -> {
                val thought = args.strArg("thought").ifBlank { "$batchPrefix Step $stepNumber" }
                val spokenHindi = args.strArg("spokenHindi")
                val completedIdx = args.intArg("completedMilestoneIndex")
                val successCriteria = args.strArg("successCriteria")
                val lastStepVerified = args.nullableBoolArg("lastStepVerified")
                val verificationNote = args.strArg("verificationNote")
                val milestones = parseStringListArg(args, "milestones")
                val updatedMilestones = parseStringListArg(args, "updatedMilestones").takeIf { it.isNotEmpty() }
                val addMilestones = parseStringListArg(args, "addMilestones")
                val removeIndices = parseIntListArg(args, "removeMilestoneIndices")
                val planChangeReason = args.strArg("planChangeReason")

                val parsedBatch = parseLiveActionsJsonArray(args["actions"] as? JsonArray, prefix = batchPrefix)
                val first = parsedBatch.firstOrNull()
                val decision = if (first != null) {
                    AgentActionDecision(
                        screenAnalysis = verificationNote,
                        thought = thought,
                        action = first.action,
                        elementId = first.elementId,
                        targetLabel = first.targetLabel,
                        targetViewIdName = first.targetViewIdName,
                        text = first.text,
                        appNameOrPackage = first.appNameOrPackage,
                        activityName = first.activityName,
                        url = first.url,
                        direction = first.direction,
                        scrollSteps = first.scrollSteps,
                        x = first.x,
                        y = first.y,
                        pressEnter = first.pressEnter,
                        waitSeconds = first.waitSeconds,
                        waitUntilText = first.waitUntilText,
                        successCriteria = successCriteria.takeIf { it.isNotBlank() },
                        updatedRemainingSteps = updatedMilestones,
                        addMilestones = addMilestones,
                        removeMilestoneIndices = removeIndices,
                        planChangeReason = planChangeReason,
                        lastStepVerified = lastStepVerified,
                        verificationNote = verificationNote,
                        spokenHindi = spokenHindi,
                        completedMilestoneIndex = completedIdx,
                        chainedActions = parsedBatch,
                        modelUsed = modelTag
                    )
                } else {
                    AgentActionDecision(
                        screenAnalysis = verificationNote,
                        thought = thought,
                        action = AgentActionType.WAIT,
                        waitSeconds = 3,
                        spokenHindi = spokenHindi,
                        completedMilestoneIndex = completedIdx,
                        updatedRemainingSteps = updatedMilestones,
                        addMilestones = addMilestones,
                        removeMilestoneIndices = removeIndices,
                        planChangeReason = planChangeReason,
                        lastStepVerified = lastStepVerified,
                        verificationNote = verificationNote,
                        modelUsed = modelTag
                    )
                }
                LiveTurnDecision(
                    decision = decision,
                    roundTripMs = roundTripMs,
                    milestones = milestones,
                    updatedMilestones = updatedMilestones,
                    addMilestones = addMilestones,
                    removeMilestoneIndices = removeIndices,
                    planChangeReason = planChangeReason,
                    successCriteria = successCriteria,
                    modelUsed = modelTag
                )
            }
        }
    }

    fun Map<String, JsonElement>.strArg(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    fun Map<String, JsonElement>.intArg(key: String): Int? {
        val prim = this[key] as? JsonPrimitive ?: return null
        return prim.intOrNull ?: prim.contentOrNull?.trim()?.toDoubleOrNull()?.toInt()
    }

    fun Map<String, JsonElement>.boolArg(key: String): Boolean {
        val prim = this[key] as? JsonPrimitive ?: return false
        return prim.booleanOrNull ?: prim.contentOrNull.equals("true", ignoreCase = true)
    }

    fun Map<String, JsonElement>.nullableBoolArg(key: String): Boolean? {
        val prim = this[key] as? JsonPrimitive ?: return null
        return prim.booleanOrNull ?: when (prim.contentOrNull?.trim()?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }
}
