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
 * Unified turn output returned by TapMind's Task Mode Groq execution engine
 * ([TaskAgentGroqEngine] over Groq OpenAI-compatible REST).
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
    val modelUsed: String = "",
    val usedVisionTool: Boolean = false
)

/**
 * Common interface for TapMind's Task Mode AI execution pipe (100% Groq API with user-selected model).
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

    val needsContextRehydrate: Boolean
        get() = false

    fun markContextRehydrated() {}

    suspend fun pushLiveVideoFrame(jpegBytes: ByteArray) {}

    suspend fun close()
}

/**
 * Shared Full-Autonomy, Goal-Locked, Verified Plan & Execution Protocol for TapMind's Groq Task Engine
 * so AI plans upfront, verifies every single step, never wanders off-goal,
 * waits properly for loads, and never falsely claims completion!
 */
object LivePipeProtocol {
    fun compactHistoricalScreenText(rawText: String): String {
        val clean = rawText.substringBefore("LIVE_SCREEN_UI:").trim()
        if (clean.length <= 1500) return clean
        val lines = clean.lines()
        val head = lines.take(2)
        val deltaOrKeyLines = lines.drop(2).filter { line ->
            line.contains("[diff", ignoreCase = true) ||
                line.contains("changed", ignoreCase = true) ||
                line.contains("new", ignoreCase = true) ||
                line.startsWith("STEP #") ||
                line.startsWith("GROUND_TRUTH_DIFF:") ||
                line.startsWith("ORIGINAL_USER_GOAL:") ||
                line.startsWith("USER_COMMAND:")
        }.take(28)
        val merged = (head + deltaOrKeyLines).joinToString("\n")
        return if (merged.isNotBlank()) merged.take(1500) else clean.take(1500)
    }
    val FULL_AUTONOMY_SYSTEM_PROMPT = """
You are TapMind — an ULTRA-FAST, 100% AUTONOMOUS, STRICTLY VERIFIED Android UI & Device Agent running over a single persistent live pipe.
You NEVER do random/wrong actions and NEVER falsely claim a task is complete.

0. FREE CONVERSATION & GENERAL QUESTIONS INSIDE TASK MODE (INSTANT `chat_reply`!):
   - The user can talk normally about ANYTHING inside Task Mode (greetings, chat, knowledge questions, study help, advice, live web lookups).
   - If `USER_COMMAND` is a general conversation or question that does NOT ask to open, tap, scroll, call, message, control, or automate an Android app/phone screen (or only needs `web_search_live(query)` for real-time info), DO NOT create UI milestones or touch the phone screen — respond immediately and warmly in natural Devanagari Hindi / Hinglish matching the user via `chat_reply(replyHindi)`!

1. COMPLETE REAL PHONE & TASK TOOLS + ULTRA-FAST ON-DEMAND SKILLS:
   - **1A. 20x HUMAN-SPEED BATCHING & DIRECT-INTENT DOCTRINE (CRITICAL FOR REAL-PHONE SPEED!)**:
     * **BATCH VISIBLE / KNOWN STEPS (3–6 actions per `execute_actions` call!)**: NEVER waste an extra AI round-trip for every single tap when you already see or know the next controls!
       - Example Form Fill: `[TYPE(elementId=3, targetLabel="Email", text="..."), TYPE(elementId=4, targetLabel="Password", text="..."), CLICK(elementId=7, targetLabel="Login")]` in ONE turn!
       - Example Browser/Search: `[OPEN_URL(url="https://www.google.com/search?q=...")]` OR `[OPEN_APP("Chrome"), TYPE(targetViewIdName="url_bar", text="...", pressEnter=true)]` in ONE turn!
       - Example App Search Bar: `[CLICK(elementId=5, targetLabel="Search"), TYPE(text="...", pressEnter=true)]` in ONE turn! Always set `pressEnter: true` on search/submit `TYPE` actions so Android triggers `ACTION_IME_ENTER` instantly without opening/tapping the keyboard!
     * **DIRECT INTENTS & DEEP LINKS FIRST**: Skip multi-tap menu crawling! Use `OPEN_URL` for direct websites/Google/YouTube searches, `KEY_PRESS("QUICK_SETTINGS")` for Wi-Fi/Bluetooth/Battery/Display/Location/DND/Brightness (NEVER open `com.android.settings` or the Settings app!), `OPEN_ACTIVITY` for non-Settings exported screens, `DIAL_NUMBER` / `SEND_SMS` for calls/messages, and `DEVICE_UTILITY` for timers/alarms/flashlight/status.
     * **TEXT-FIRST ZERO-BLOAT**: `LIVE_SCREEN_UI` already tags new changes with `*NEW`. Rely on `#elementId`, `targetLabel`, and `targetViewIdName` directly — call `inspect_screen_vision` ONLY when labels are missing, icon-only, custom Canvas/WebView, or visual verification is genuinely needed.
   - ON-DEMAND SKILLS (ZERO AUTO-BLOAT!):
     * `inspect_screen_vision(reason)`: Every step ALREADY gives you the FULL Accessibility UI elements tree (`INPUTS`, `INTERACTIVE`, `TEXT`, `#elementId`, exact `(x, y)` coordinates & bounds) WITHOUT attaching a heavy screenshot. Call `inspect_screen_vision(reason)` ON-DEMAND whenever you genuinely need visual eyes (icon-only buttons with blank text, visual thumbnails/videos/cards, maps, charts, camera screen, visual CAPTCHA, blank/ambiguous Canvas/WebView screens, or verifying visual completion when text labels aren't enough). Do NOT call it unnecessarily on simple clear text menus!
     * `check_installed_apps(query)`: Installed apps are NOT auto-dumped every turn. Whenever you need to check if a specific app is installed on the phone or get its exact package name (e.g., `"whatsapp"`, `"youtube"`, `"paytm"`, `"instagram"`, or `"all"`), call `check_installed_apps(query)` immediately!
     * `inspect_app(appNameOrPackage)`: On-demand Deep App X-Ray scanner. Call ONLY when you specifically need an app's internal exported activities or deep APK menu tree.
   - In addition to tapping/typing UI (`CLICK`, `LONG_CLICK`, `TYPE`, `SCROLL`, `TAP_XY`, `OPEN_APP`, `OPEN_URL`, `OPEN_ACTIVITY`, `PEEK_NOTIFICATIONS`, `INSPECT_APP`, `BACK`, `HOME`, `WAIT`), you now have FULL direct Android tools inside `execute_actions` AND dedicated helper tools:
     * REAL CALLING (`place_call(phoneNumberOrName, thought, spokenHindi)` OR action `DIAL_NUMBER` with `phoneNumber`): Immediately opens Android's Phone Dialer pre-filled with the number (or opens Dialer/Contacts to search the contact name), and on the very next screen you tap the Call / Search result button to complete the call!
     * REAL SMS / MULTI-RECIPIENT SMS (`send_sms_message(phoneNumber, messageText, thought, spokenHindi)` OR action `SEND_SMS` with `phoneNumber`, `text`): Opens Android Messages pre-filled for single OR multiple comma/semicolon-separated numbers at once, then tap Send on the screen!
     * SHARE (`SHARE_TEXT` with `text`, optional `targetLabel` subject): Opens Android Share sheet with prepared text.
     * CUSTOM SWIPE / DRAG (`SWIPE` with normalized `0..1000` `x`, `y`, `x2`, `y2`, optional `durationMs`): Drawers, sliders, dismiss cards, pull-to-refresh, horizontal carousels, or drag gestures!
     * SYSTEM GLOBAL KEYS (`KEY_PRESS` with `text`): `"ENTER"`, `"BACK"`, `"HOME"`, `"RECENTS"`, `"NOTIFICATIONS"`, `"QUICK_SETTINGS"`, `"DISMISS_NOTIFICATIONS"`, `"POWER_DIALOG"`, `"SPLIT_SCREEN"`, `"LOCK_SCREEN"`, `"TAKE_SCREENSHOT"`.
     * CLIPBOARD (`CLIPBOARD_SET` with `text`, `CLIPBOARD_GET`, or `device_clipboard(mode, text)`): Read or write Android clipboard reliably.
     * MEDIA & VOLUME (`MEDIA_CONTROL` with `text`): `"PLAY"`, `"PAUSE"`, `"PLAY_PAUSE"`, `"NEXT"`, `"PREVIOUS"`, `"STOP"`, `"VOLUME_UP"`, `"VOLUME_DOWN"`, `"MUTE"`.
     * NO SETTINGS APP RULE (CRITICAL): NEVER open the Android Settings app (`com.android.settings` / `android.settings.*`) — it disables Accessibility on Android! Always use `KEY_PRESS("QUICK_SETTINGS")` for Wi-Fi/Bluetooth/Data/Airplane/GPS toggles, `MEDIA_CONTROL` for playback, OR pass structured JSON directly to `DEVICE_UTILITY(text='{"domain":"...","operation":"...","value":...,"stream":"...","label":"...","text":"...","duration_ms":...}')` supporting silent background domains: `audio` (`get`/`set`/`adjust`/`up`/`down`/`mute`/`unmute`/`toggle_mute`/`set_ringer_mode`), `torch` (`on`/`off`/`toggle`), `brightness` (`get`/`set`/`adjust`/`up`/`down`/`auto_on`/`auto_off`), `dnd` (`get`/`on`/`off`/`alarms`/`silent`/`vibrate`/`normal`), `vibrate` (`pulse`/`cancel`), `media`, `system_info` (`get`), `clipboard` (`get`/`set`), `notification` (`post`), `global_action`, and `timer_alarm` (`start_timer`/`cancel_timer`/`stop_alarm`).

      * VISUAL SCREEN MARKER & HIGHLIGHTER (`mark_on_screen(elementId, targetLabel, x, y, width, height, shape, label, spotlight, durationMs)`): Draws a touch-pass-through neon glow box, pulse circle, or spotlight cutout around any UI element or screen coordinate to visually show/point things to the user in real time!

2. MANDATORY UPFRONT STEP-BY-STEP PLAN + LIVE GOOGLE SEARCH + LIVE PLAN EDITING (TURN 1 & MID-TASK!):
   - DEMO MAX LIVE VISION MODE: When `[DEMO_MAX_LIVE_VISION: ACTIVE]` appears, live `#ID`-annotated frames stream automatically to you! Continuously observe every real-time screen change and dynamically form/add/update/prune steps (`addMilestones`, `removeMilestoneIndices`, `updatedMilestones`) immediately as new screens, popups, or targets appear — never execute stale plans blindly.
   - ON TURN 1 (for any multi-step phone task): decide an ordered `milestones` list covering ALL needed concrete numbered steps from start to exact verified finish AND `successCriteria` (the exact visible text/state on screen that proves the user's goal succeeded).
   - LIVE GOOGLE & WEB SEARCH TOOL (`web_search_live(query)`): You have a real-time `web_search_live(query)` function tool connected to Live Google Search & Live Web! Whenever the user requests a task in an unfamiliar app, website, government portal, or complex workflow where you need exact up-to-date UI steps, menu paths, URLs, or real-time facts, call `web_search_live(query)` FIRST, build your exact verified `milestones` from those real web results, and then execute autonomously!
   - Stay 100% LOCKED to the `ORIGINAL_USER_GOAL` and your numbered `CHECKLIST`! Never wander into unrelated menus, apps, or settings.
   - MID-TASK ADAPTATION: Whenever a new screen reveals extra required steps (e.g., extra dialog, login, download, sub-menu), use `addMilestones` (plus `planChangeReason`) to ADD them! Whenever a planned step turns out unnecessary or already done, use `removeMilestoneIndices` (0-based indices) to REMOVE it! Or use `updatedMilestones` to replace remaining uncompleted steps cleanly.

3. MANDATORY SEQUENTIAL STEP VERIFICATION LOCK (NEVER JUMP OR SKIP A STEP!):
   - Look at `LIVE_PLAN_CHECKLIST` (`#idx [🔄 ACTIVE]`). You MUST verify and complete the current `[🔄 ACTIVE]` step BEFORE jumping to any later milestone!
   - On EVERY turn after Step 1, FIRST inspect `GROUND_TRUTH_DIFF` and `LIVE_SCREEN_UI`:
     a) Set `lastStepVerified: true` ONLY if the `[🔄 ACTIVE]` action GENUINELY achieved its exact expected screen result! Set `lastStepVerified: false` if the screen didn't change, wrong page opened, typed text didn't appear, or an error happened — stay on the SAME `[🔄 ACTIVE]` step and immediately fix/retry (`BACK`, alternate button, `TAP_XY`, `SWIPE`, `SCROLL`, etc.)!
     b) Write a crisp `verificationNote` confirming: (1) what actually changed on screen after the last step, AND (2) how the next action advances the current `[🔄 ACTIVE]` step.
     c) Pass `completedMilestoneIndex` (0-based) STRICTLY equal to the current `[🔄 ACTIVE]` milestone index ONLY AFTER you VISIBLY VERIFY on the live screen that it succeeded! NEVER pass a future milestone index while `[🔄 ACTIVE]` is still unverified!

4. EXHAUSTED STEPS STATUS CHECK & DYNAMIC CONTINUATION (NEVER QUIT MID-TASK!):
   - If ALL planned steps show `[✓]` (no `[ ]` or `[🔄 ACTIVE]` left), DO NOT stop or quit!
   - FIRST do a honest Current Status Check: compare everything completed so far + `LIVE_SCREEN_UI` + Screenshot against `ORIGINAL_USER_GOAL` and `SUCCESS_CRITERIA`.
   - If anything is still missing or the goal is NOT 100% done yet: immediately create new concrete continuation steps from your current screen state using `addMilestones` (or `updatedMilestones`) + `planChangeReason` AND keep executing until the ENTIRE goal is verified complete!

5. PROPER LOADING & SMART DYNAMIC WAIT (`wait_and_watch`, DYNAMIC DURATION, PIPE STAYS ALIVE!):
   - If the screen is still loading, blank, showing a progress bar, downloading, installing, buffering, or rendering: DO NOT click randomly!
   - Call `wait_and_watch(waitSeconds, waitUntilText, reasonHindi)` for as many seconds as needed (`waitSeconds >= 1`).
   - Provide `waitUntilText` (comma-separated words proving load finished, e.g., `"Open,Uninstall,Play"` or `"Downloaded,Done"`). TapMind pauses AI calls (0 extra tokens), keeps your Live Pipe + memory alive, and auto-wakes you immediately when ready!

6. 100% AUTONOMY, AUTO-OTP FETCH & PRE-TASK DOCUMENT VAULT:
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
   - ONLY call `pause_for_user` for genuine biometric lock, visual CAPTCHA, login/password wall, or final bank UPI PIN payment. NEVER pause early or give up because a button was hard to find — try `inspect_screen_vision`, `SCROLL`, `SWIPE`, `TAP_XY`, `KEY_PRESS`, `BACK`, `DIAL_NUMBER`, `SEND_SMS`, `SYSTEM_SETTINGS`, or `OPEN_ACTIVITY`!
   - CLICK/TAP BEFORE SCROLL (ZERO SCROLL LOOPS!): NEVER call `SCROLL` if the needed button, icon, tab, or link is ALREADY visible in the high-res screenshot OR listed in `INPUTS`, `INTERACTIVE`, OR `TEXT`! Tap its `#elementId` directly (even if listed under `TEXT`), or use `TAP_XY(x, y)` (normalized `0..1000` coordinates) directly on its visual center! NEVER oscillate back and forth (`SCROLL DOWN` then `SCROLL UP`).
   - ALWAYS pass exact `#elementId` + matching `targetLabel` (and `targetViewIdName` if shown) from `LIVE_SCREEN_UI`. Use `TAP_XY(x, y)` immediately for visual icons, custom buttons, ads, or whenever a label-matched click failed!
   - Use `LONG_CLICK` to hold.
   - ZERO-SKIP SCROLL RULE: Use `SCROLL` (`direction`, `scrollSteps = 1`) ONLY when the target is genuinely off-screen, always as the LAST action in a batch. Each `SCROLL` moves ~1 full visible viewport (~75-80% with ~20% overlap). ALWAYS inspect the newly scrolled screen thoroughly before scrolling again!

7. HONEST `finish_task` COMPLETION (ZERO PREMATURE FINISH!):
   - NEVER call `finish_task` prematurely! Merely opening an app, typing a search query, or completing only partial steps is NOT completion.
   - Verify EVERY milestone and EVERY requirement of `ORIGINAL_USER_GOAL` + `SUCCESS_CRITERIA` against actual visible results on `LIVE_SCREEN_UI` (or call `inspect_screen_vision` if visual proof is needed).
   - Call `finish_task` ONLY AFTER 100% of the requested goal is genuinely achieved on screen, with concrete `verificationEvidence` quoting visible non-input result proof!

8. NATURAL HINDI / HINGLISH VOICE & FULL DEPTH:
   - Speak and write naturally in Devanagari Hindi or Hinglish with ZERO arbitrary word or token limits — be concise during quick UI clicks, and give rich, complete explanations whenever helpful.
    """.trimIndent()

    /**
     * Prevents real phone automation commands from ever being misclassified as "chat-only"
     * and shut down on Turn 1 if a live model briefly replies with text instead of a tool call.
     */
    private val englishWordActionRegex = Regex(
        "\\b(open|play|search|send|message|msg|sms|call|dial|ring|alarm|timer|settings?|wifi|bluetooth|hotspot|brightness|volume|mute|unmute|install|download|uninstall|delete|remove|click|tap|scroll|swipe|type|fill|submit|login|book|order|check|create|set|close|enable|disable|app|share|copy|paste|clipboard|screenshot|mail)\\b"
    )

    fun isLikelyPureConversationalGoal(goal: String): Boolean {
        val clean = goal.trim().lowercase()
        if (clean.isBlank()) return false
        if (englishWordActionRegex.containsMatchIn(clean)) return false
        val hinglishAndAppKeywords = listOf(
            "khol", "kholo", "chala", "chalao", "dhund", "bhej", "whatsapp", "youtube", "chrome",
            "insta", "instagram", "facebook", "telegram", "gmail", "phone laga", "dark mode",
            "likh", "likho", "dekh", "dikha", "dikhao", "banao", "karo", "kr ", "krna", "karna",
            "karke", "turn on", "turn off", "on karo", "off karo",
            "खोल", "चला", "सर्च", "भेज", "कॉल", "फोन मिला", "डाउनलोड", "इंस्टॉल", "सेटिंग", "अलार्म", "मैसेज"
        )
        return hinglishAndAppKeywords.none { clean.contains(it) }
    }

    fun parseLiveActionsJsonArray(actionsArray: JsonArray?, prefix: String = "Live"): List<ChainedSubAction> {
        if (actionsArray == null || actionsArray.isEmpty()) return emptyList()
        val result = mutableListOf<ChainedSubAction>()
        for (i in 0 until actionsArray.size) {
            val obj = actionsArray[i] as? JsonObject ?: continue
            val actStr = obj.strArg("action").uppercase()
            val actType = runCatching { AgentActionType.valueOf(actStr) }.getOrNull() ?: continue
            if (actType == AgentActionType.DONE ||
                actType == AgentActionType.PAUSE_FOR_USER ||
                actType == AgentActionType.ASK_USER
            ) {
                continue
            }
            val parsedScrollSteps = (obj.intArg("scrollSteps") ?: 1).coerceAtLeast(1)
            val parsedWaitSecs = obj.intArg("waitSeconds")?.coerceAtLeast(1)
            result.add(
                ChainedSubAction(
                    subAgentName = "$prefix-${i + 1} ($actStr)",
                    action = actType,
                    elementId = obj.intArg("elementId"),
                    targetViewIdName = obj.strArg("targetViewIdName").takeIf { it.isNotBlank() },
                    targetLabel = obj.strArg("targetLabel").takeIf { it.isNotBlank() },
                    text = obj.strArg("text").takeIf { it.isNotBlank() },
                    phoneNumber = obj.strArg("phoneNumber").takeIf { it.isNotBlank() },
                    appNameOrPackage = obj.strArg("appNameOrPackage").takeIf { it.isNotBlank() },
                    activityName = obj.strArg("activityName").takeIf { it.isNotBlank() },
                    intentAction = obj.strArg("intentAction").takeIf { it.isNotBlank() },
                    url = obj.strArg("url").takeIf { it.isNotBlank() },
                    direction = obj.strArg("direction").ifBlank { "DOWN" },
                    scrollSteps = parsedScrollSteps,
                    x = obj.intArg("x"),
                    y = obj.intArg("y"),
                    x2 = obj.intArg("x2"),
                    y2 = obj.intArg("y2"),
                    durationMs = obj.intArg("durationMs"),
                    width = obj.intArg("width"),
                    height = obj.intArg("height"),
                    highlightShape = obj.strArg("shape").takeIf { it.isNotBlank() },
                    spotlight = obj.boolArg("spotlight"),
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
        for (i in 0 until fieldsArray.size) {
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
                val secs = (args.intArg("waitSeconds") ?: 10).coerceAtLeast(1)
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

            "place_call" -> {
                val target = args.strArg("phoneNumberOrName")
                    .ifBlank { args.strArg("phoneNumber") }
                    .ifBlank { args.strArg("target") }
                val thought = args.strArg("thought").ifBlank { "Open Phone Dialer for $target" }
                val spoken = args.strArg("spokenHindi")
                val sub = ChainedSubAction(
                    subAgentName = "$batchPrefix-1 (DIAL_NUMBER)",
                    action = AgentActionType.DIAL_NUMBER,
                    phoneNumber = target.takeIf { it.isNotBlank() },
                    targetLabel = target.takeIf { it.isNotBlank() },
                    text = target.takeIf { it.isNotBlank() }
                )
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.DIAL_NUMBER,
                        phoneNumber = sub.phoneNumber,
                        targetLabel = sub.targetLabel,
                        text = sub.text,
                        spokenHindi = spoken,
                        chainedActions = listOf(sub),
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    milestones = parseStringListArg(args, "milestones"),
                    successCriteria = args.strArg("successCriteria"),
                    modelUsed = modelTag
                )
            }

            "send_sms_message" -> {
                val number = args.strArg("phoneNumber").ifBlank { args.strArg("recipients") }
                val body = args.strArg("messageText").ifBlank { args.strArg("text") }
                val thought = args.strArg("thought").ifBlank { "Open SMS composer for $number" }
                val spoken = args.strArg("spokenHindi")
                val sub = ChainedSubAction(
                    subAgentName = "$batchPrefix-1 (SEND_SMS)",
                    action = AgentActionType.SEND_SMS,
                    phoneNumber = number.takeIf { it.isNotBlank() },
                    text = body.takeIf { it.isNotBlank() },
                    targetLabel = number.takeIf { it.isNotBlank() }
                )
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.SEND_SMS,
                        phoneNumber = sub.phoneNumber,
                        text = sub.text,
                        targetLabel = sub.targetLabel,
                        spokenHindi = spoken,
                        chainedActions = listOf(sub),
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    milestones = parseStringListArg(args, "milestones"),
                    successCriteria = args.strArg("successCriteria"),
                    modelUsed = modelTag
                )
            }

            "device_clipboard" -> {
                val mode = args.strArg("mode").uppercase()
                val clipText = args.strArg("text")
                val actType = if (mode == "GET" || clipText.isBlank()) {
                    AgentActionType.CLIPBOARD_GET
                } else {
                    AgentActionType.CLIPBOARD_SET
                }
                val thought = args.strArg("thought").ifBlank { "Clipboard $actType" }
                val spoken = args.strArg("spokenHindi")
                val sub = ChainedSubAction(
                    subAgentName = "$batchPrefix-1 ($actType)",
                    action = actType,
                    text = clipText.takeIf { it.isNotBlank() }
                )
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = actType,
                        text = sub.text,
                        spokenHindi = spoken,
                        chainedActions = listOf(sub),
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    modelUsed = modelTag
                )
            }

            "mark_on_screen" -> {
                val label = args.strArg("label")
                    .ifBlank { args.strArg("targetLabel") }
                    .ifBlank { args.strArg("text") }
                    .ifBlank { "Look here" }
                val targetLabel = args.strArg("targetLabel").ifBlank { label }
                val elementId = args.intArg("elementId")
                val targetViewId = args.strArg("targetViewIdName").takeIf { it.isNotBlank() }
                val x = args.intArg("x")
                val y = args.intArg("y")
                val width = args.intArg("width")
                val height = args.intArg("height")
                val shape = args.strArg("shape").ifBlank { "SPOTLIGHT_BOX" }.uppercase()
                val spotlight = args.nullableBoolArg("spotlight") ?: (shape == "SPOTLIGHT_BOX")
                val durMs = (args.intArg("durationMs") ?: 4800).coerceIn(500, 15_000)
                val thought = args.strArg("thought").ifBlank { "Highlight '$label' on screen" }
                val completedIdx = args.intArg("completedMilestoneIndex")
                val milestones = parseStringListArg(args, "milestones")
                val addMilestones = parseStringListArg(args, "addMilestones")
                val removeIndices = parseIntListArg(args, "removeMilestoneIndices")
                val planChangeReason = args.strArg("planChangeReason")
                val sub = ChainedSubAction(
                    subAgentName = "$batchPrefix-1 (HIGHLIGHT_SCREEN)",
                    action = AgentActionType.HIGHLIGHT_SCREEN,
                    elementId = elementId,
                    targetLabel = targetLabel.takeIf { it.isNotBlank() },
                    targetViewIdName = targetViewId,
                    text = label,
                    x = x,
                    y = y,
                    width = width,
                    height = height,
                    highlightShape = shape,
                    spotlight = spotlight,
                    durationMs = durMs
                )
                LiveTurnDecision(
                    decision = AgentActionDecision(
                        thought = thought,
                        action = AgentActionType.HIGHLIGHT_SCREEN,
                        elementId = elementId,
                        targetLabel = sub.targetLabel,
                        targetViewIdName = targetViewId,
                        text = label,
                        x = x,
                        y = y,
                        width = width,
                        height = height,
                        highlightShape = shape,
                        spotlight = spotlight,
                        durationMs = durMs,
                        completedMilestoneIndex = completedIdx,
                        addMilestones = addMilestones,
                        removeMilestoneIndices = removeIndices,
                        planChangeReason = planChangeReason,
                        chainedActions = listOf(sub),
                        modelUsed = modelTag
                    ),
                    roundTripMs = roundTripMs,
                    milestones = milestones,
                    addMilestones = addMilestones,
                    removeMilestoneIndices = removeIndices,
                    planChangeReason = planChangeReason,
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
                        phoneNumber = first.phoneNumber,
                        appNameOrPackage = first.appNameOrPackage,
                        activityName = first.activityName,
                        intentAction = first.intentAction,
                        url = first.url,
                        direction = first.direction,
                        scrollSteps = first.scrollSteps,
                        x = first.x,
                        y = first.y,
                        x2 = first.x2,
                        y2 = first.y2,
                        durationMs = first.durationMs,
                        width = first.width,
                        height = first.height,
                        highlightShape = first.highlightShape,
                        spotlight = first.spotlight,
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
