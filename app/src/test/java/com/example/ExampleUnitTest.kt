package com.example

import com.example.agent.AppLauncherHelper
import com.example.agent.TapMindAccessibilityService
import com.example.agent.TapMindVoiceController
import com.example.ai.AgentActionDecision
import com.example.ai.AgentActionType
import com.example.ai.AgentPlanResult
import com.example.ai.AiProviderConfig
import com.example.ai.AiProviderConfigStore
import com.example.ai.AiProviderMode
import com.example.ai.ChainedSubAction
import com.example.ai.SuperAvonAiClient
import com.example.ai.UpfrontInputFieldSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {
    @Test
    fun rankModels_returnsOnlyLiveChatModelsWithZeroHardcodedFallback() {
        // Zero hardcoded fallback when live list is empty
        assertTrue(SuperAvonAiClient.rankModels(emptyList()).isEmpty())

        val ranked = SuperAvonAiClient.rankModels(
            listOf(
                "whisper-large-v3-turbo",
                "llama-3.1-8b-instant",
                "llama-3.3-70b-versatile",
                "meta-llama/llama-4-scout-17b-16e-instruct",
                "playai-tts"
            )
        )
        assertEquals(3, ranked.size)
        assertFalse(ranked.any { it.contains("whisper") || it.contains("tts") })
        assertEquals(
            listOf(
                "llama-3.1-8b-instant",
                "llama-3.3-70b-versatile",
                "meta-llama/llama-4-scout-17b-16e-instruct"
            ),
            ranked
        )
    }

    @Test
    fun rankModels_keepsAllUserSelectableGroqChatModels() {
        val ranked = SuperAvonAiClient.rankModels(
            listOf(
                "qwen/qwen3-32b",
                "openai/gpt-oss-120b",
                "llama-3.3-70b-versatile"
            )
        )
        assertEquals(3, ranked.size)
        assertTrue(ranked.contains("qwen/qwen3-32b"))
        assertTrue(ranked.contains("openai/gpt-oss-120b"))
    }

    @Test
    fun aiProviderConfigStore_resolvesSeparateGroqAndGemini4LiveTaskRouting() {
        val cfg = AiProviderConfig(
            mode = AiProviderMode.GROQ_API,
            groqProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("gsk_test_key_1", "gsk_backup_key_2"),
                selectedModel = "qwen/qwen3-32b"
            ),
            geminiTaskProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AQ.test_gemini_key_1", "AIzaTestBackup2")
            )
        )
        // Normal AI & PDF route strictly to Groq with user-selected dynamic model
        val groqResolved = AiProviderConfigStore.resolveEndpoint(cfg)
        assertTrue(groqResolved.useGroqApi)
        assertEquals(AiProviderConfig.GROQ_BASE_URL, groqResolved.baseUrl)
        assertEquals("gsk_test_key_1", groqResolved.apiKey)
        assertEquals("qwen/qwen3-32b", groqResolved.selectedModel)

        // Task Mode routes strictly to hardcoded Gemini 4 Live WebSocket with dedicated Gemini key vault
        val taskResolved = AiProviderConfigStore.resolveTaskGeminiEndpoint(cfg)
        assertFalse(taskResolved.useGroqApi)
        assertEquals(AiProviderMode.GEMINI_TASK_LIVE, taskResolved.mode)
        assertEquals("gemini-4-live", taskResolved.selectedModel)
        assertEquals("AQ.test_gemini_key_1", taskResolved.apiKey)
        assertEquals(2, taskResolved.apiKeys.size)

        // Serialization round-trip preserves both vaults cleanly
        val json = AiProviderConfigStore.serializeConfig(cfg)
        val restored = AiProviderConfigStore.deserializeConfig(json)
        assertEquals("gsk_test_key_1", restored?.groqProfile?.primaryApiKey())
        assertEquals("AQ.test_gemini_key_1", restored?.geminiTaskProfile?.primaryApiKey())
        assertEquals("gemini-4-live", restored?.geminiTaskProfile?.selectedModel)

        // Silent Tool-Only Gemini 4 Live engine declares 12 task tools (no chat_reply!) + parallel skills
        val geminiTools = com.example.ai.GeminiTaskLiveWebSocketEngine.GEMINI_TASK_TOOL_NAMES
        assertEquals(12, geminiTools.size)
        assertFalse(geminiTools.contains("chat_reply"))
        assertTrue(geminiTools.contains("execute_actions"))
        assertTrue(geminiTools.contains("finish_task"))
        assertTrue(geminiTools.contains("check_installed_apps"))
        assertTrue(geminiTools.contains("inspect_screen_vision"))
        assertTrue(geminiTools.contains("web_search_live"))
        assertTrue(com.example.ai.GeminiTaskLiveWebSocketEngine.SILENT_TOOL_ONLY_HEADER.contains("ZERO SPEECH"))
    }

    @Test
    fun extractOtpCodesFromText_detectsFourToEightDigitOtps() {
        val otps1 = TapMindAccessibilityService.extractOtpCodesFromText(
            "Your verification code for login is 482910. Do not share this OTP with anyone."
        )
        assertTrue(otps1.contains("482910"))

        val otps2 = TapMindAccessibilityService.extractOtpCodesFromText(
            "5931 is your One Time Password for transaction."
        )
        assertTrue(otps2.contains("5931"))
    }

    @Test
    fun fullPageScrollAndRealAiControlIntentModels_supportScrollParamsAndControlIntents() {
        val scrollDecision = AgentActionDecision(
            thought = "Scroll down 2 slices (2560px) to reach Option 120",
            action = AgentActionType.SCROLL,
            direction = "DOWN",
            scrollSteps = 2,
            scrollPixels = 2560
        )
        assertEquals(2, scrollDecision.scrollSteps)
        assertEquals(2560, scrollDecision.scrollPixels)

        val closePlan = AgentPlanResult(
            goalSummary = "Close TapMind assistant",
            firstSingleStep = "",
            steps = emptyList(),
            initialActionHint = null,
            modelUsed = "gemini-3.7-flash",
            spokenHindiIntro = "ठीक है दोस्त, मैं बंद हो रहा हूँ।",
            agentControlIntent = com.example.ai.UserAgentControlIntent.CLOSE_AGENT
        )
        assertEquals(com.example.ai.UserAgentControlIntent.CLOSE_AGENT, closePlan.agentControlIntent)

        val adCloseTaskPlan = AgentPlanResult(
            goalSummary = "Close ad popup on screen",
            firstSingleStep = "Tap ad close button",
            steps = listOf("Tap ad close button"),
            initialActionHint = "CLICK",
            modelUsed = "gemini-3.7-flash",
            agentControlIntent = com.example.ai.UserAgentControlIntent.NONE
        )
        assertEquals(com.example.ai.UserAgentControlIntent.NONE, adCloseTaskPlan.agentControlIntent)

        val voiceEval = com.example.ai.VoiceReplyAiEvaluation(
            intent = com.example.ai.UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION,
            spokenHindiResponse = "ठीक है, एड बंद कर रहा हूँ।",
            extractedCommand = "ads band karo"
        )
        assertEquals(com.example.ai.UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION, voiceEval.intent)
        assertEquals("ads band karo", voiceEval.extractedCommand)
    }

    @Test
    fun voiceController_normalizesEnglishTechTermsIntoClearDevanagariHindi() {
        val normalized = TapMindVoiceController.normalizeToClearDevanagariSpeech(
            "दोस्त मैं Chrome open करके weather search कर रहा हूँ"
        )
        assertTrue(normalized.contains("क्रोम"))
        assertTrue(normalized.contains("ओपन"))
        assertTrue(normalized.contains("मौसम"))
        assertTrue(normalized.contains("सर्च"))
        assertFalse(normalized.contains("Chrome"))
    }

    @Test
    fun resolveExpectedPackage_extractsPackageInsideParenthesesFromInstalledSummary() {
        assertEquals(
            "com.whatsapp",
            AppLauncherHelper.resolveExpectedPackage("WhatsApp (com.whatsapp)")
        )
        assertEquals(
            "com.google.android.youtube",
            AppLauncherHelper.resolveExpectedPackage("YouTube")
        )
        assertEquals(
            "com.google.android.apps.youtube.music",
            AppLauncherHelper.resolveExpectedPackage("YouTube Music")
        )
        assertEquals(
            "com.whatsapp.w4b",
            AppLauncherHelper.resolveExpectedPackage("WhatsApp Business")
        )
        // Must NOT hijack unrelated multi-word app names to hardcoded system packages
        assertEquals(null, AppLauncherHelper.resolveExpectedPackage("Samsung Gallery"))
        assertEquals(null, AppLauncherHelper.resolveExpectedPackage("Google Settings"))

        // Strict isTargetAppAlreadyOpen checks (never falsely skip Chrome when a random WebView or partial string matches)
        assertTrue(AppLauncherHelper.isTargetAppAlreadyOpen("com.android.chrome", "Chrome"))
        assertFalse(AppLauncherHelper.isTargetAppAlreadyOpen("com.example.webviewapp", "Chrome"))
        assertFalse(AppLauncherHelper.isTargetAppAlreadyOpen("com.google.android.apps.youtube.music", "YouTube"))
    }

    @Test
    fun chainedActions_formatsMultiActionBadgeAndSupportsTeleportAndPeek() {
        val decision = AgentActionDecision(
            thought = "Open Chrome and type weather query",
            action = AgentActionType.OPEN_APP,
            appNameOrPackage = "Chrome (com.android.chrome)",
            chainedActions = listOf(
                ChainedSubAction(
                    subAgentName = "SubAgent-1 (Open Chrome)",
                    action = AgentActionType.OPEN_APP,
                    appNameOrPackage = "Chrome (com.android.chrome)"
                ),
                ChainedSubAction(
                    subAgentName = "SubAgent-2 (Type Search)",
                    action = AgentActionType.TYPE,
                    elementId = 4,
                    targetViewIdName = "url_bar",
                    targetLabel = "Search or type web address",
                    text = "Delhi weather today",
                    pressEnter = true
                )
            ),
            extractedMemoryNote = "Searched Delhi weather on Chrome"
        )
        assertTrue(decision.toActionBadge().contains("CHAIN x2"))
        assertEquals("SubAgent-2 (Type Search)", decision.chainedActions[1].subAgentName)
        assertEquals("url_bar", decision.chainedActions[1].targetViewIdName)
        assertEquals("Searched Delhi weather on Chrome", decision.extractedMemoryNote)

        val teleportDecision = AgentActionDecision(
            thought = "Teleport directly to Wifi settings activity",
            action = AgentActionType.OPEN_ACTIVITY,
            appNameOrPackage = "com.android.settings",
            activityName = "com.android.settings.Settings\$WifiSettingsActivity"
        )
        assertTrue(teleportDecision.toActionBadge().startsWith("TELEPORT"))

        val pauseDecision = AgentActionDecision(
            thought = "Pause for user to solve captcha",
            action = AgentActionType.PAUSE_FOR_USER,
            pauseReasonHindi = "दोस्त, कृपया कैप्चा पूरा करें।"
        )
        assertEquals("PAUSED BY AI ⏸️", pauseDecision.toActionBadge())
    }

    @Test
    fun agentPlanResult_supportsUpfrontInputFieldsDeepAppXRayAndSensitivePermission() {
        val plan = AgentPlanResult(
            goalSummary = "Fill form and submit",
            firstSingleStep = "Open Chrome",
            steps = listOf("Open Chrome", "Fill form", "Submit"),
            initialActionHint = "OPEN_APP:Chrome (com.android.chrome)",
            modelUsed = "gemini-3.7-flash",
            milestones = listOf("Open Chrome", "Fill form", "Submit"),
            requestDeepAppInfo = listOf("com.android.chrome"),
            requiredUserInputsUpfront = listOf(
                UpfrontInputFieldSpec(
                    key = "phone_number",
                    labelHindi = "मोबाइल नंबर यहाँ डालें",
                    placeholder = "10 अंकों का नंबर"
                )
            ),
            needsPreTaskPermission = false
        )
        assertFalse(plan.needsPreTaskPermission)
        assertEquals(1, plan.requiredUserInputsUpfront.size)
        assertEquals("phone_number", plan.requiredUserInputsUpfront.first().key)
    }

    @Test
    fun highScrollStepsAndChainedActions_supportedWithoutLowHardcodedCaps() {
        val decision = AgentActionDecision(
            thought = "Scroll 10 slices down and tap final button",
            action = AgentActionType.SCROLL,
            direction = "DOWN",
            scrollSteps = 10,
            scrollPixels = 9500,
            chainedActions = listOf(
                ChainedSubAction(
                    subAgentName = "Sub-1",
                    action = AgentActionType.SCROLL,
                    direction = "DOWN",
                    scrollSteps = 10,
                    scrollPixels = 9500
                ),
                ChainedSubAction(
                    subAgentName = "Sub-2",
                    action = AgentActionType.CLICK,
                    targetLabel = "Confirm",
                    targetViewIdName = "confirm_btn"
                )
            )
        )
        assertEquals(AgentActionType.SCROLL, decision.action)
        assertEquals(10, decision.scrollSteps)
        assertEquals(9500, decision.scrollPixels)
        assertEquals(2, decision.chainedActions.size)
        assertEquals(10, decision.chainedActions[0].scrollSteps)
        assertEquals("confirm_btn", decision.chainedActions[1].targetViewIdName)
        assertEquals("{\"ok\":true}", SuperAvonAiClient.extractJsonString("```json\n{\"ok\":true}\n```"))
    }

    @Test
    fun buildDefaultNextTaskSuggestions_alwaysGeneratesTaskRelatedSuggestionsOnPause() {
        val suggestions = SuperAvonAiClient.buildDefaultNextTaskSuggestions(
            goal = "WhatsApp me privacy settings khol kar read receipts off karo",
            currentPackage = "com.whatsapp",
            remainingMilestones = listOf(
                "Click Privacy option in Settings",
                "Toggle off Read receipts switch"
            ),
            searchKeywords = "Privacy Read receipts"
        )
        assertEquals(3, suggestions.size)
        assertTrue(suggestions.first().contains("Click Privacy option in Settings"))
        assertTrue(suggestions[1].contains("Toggle off Read receipts switch"))
    }

    @Test
    fun detectHeyMindWakeWord_matchesEnglishHindiAndExtractsInlineCommand() {
        val m1 = TapMindVoiceController.detectHeyMindWakeWord("Hey Mind")
        assertTrue(m1.detected)
        assertEquals("", m1.inlineCommand)

        val m2 = TapMindVoiceController.detectHeyMindWakeWord("Hey Mind Chrome open karo")
        assertTrue(m2.detected)
        assertEquals("Chrome open karo", m2.inlineCommand)

        val m3 = TapMindVoiceController.detectHeyMindWakeWord("हे माइंड, यूट्यूब चलाओ")
        assertTrue(m3.detected)
        assertEquals("यूट्यूब चलाओ", m3.inlineCommand)

        val m4 = TapMindVoiceController.detectHeyMindWakeWord("Hello dost aaj mausam kaisa hai")
        assertFalse(m4.detected)
    }

    @Test
    fun aiProviderConfigStore_exposesExclusiveGroqApiRootWithNoHardcodedModel() {
        assertEquals(
            listOf(AiProviderMode.GROQ_API, AiProviderMode.GEMINI_TASK_LIVE),
            AiProviderMode.entries
        )

        val groqEp = AiProviderConfigStore.resolveEndpoint(
            AiProviderConfig(
                mode = AiProviderMode.GROQ_API,
                groqProfile = com.example.ai.ProviderProfileConfig(
                    apiKeys = listOf("gsk_primary_key", "gsk_backup_key"),
                    selectedKeyIndex = 0,
                    selectedModel = "openai/gpt-oss-120b"
                )
            )
        )
        assertTrue(groqEp.useGroqApi)
        assertEquals("gsk_primary_key", groqEp.apiKey)
        assertEquals(AiProviderConfig.GROQ_BASE_URL, groqEp.baseUrl)
        assertEquals("openai/gpt-oss-120b", groqEp.selectedModel)
    }

    @Test
    fun explicitSelfCloseTapMindCommand_onlyMatchesDirectSelfCloseCommands() {
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("TapMind close karo"))
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("Hey Mind band karo"))
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("khud band ho jao"))
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("close yourself"))
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("टैपमाइंड बंद करो"))

        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("ads band karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("Hey Mind ads band karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("TapMind Chrome close karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("popup band karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("band karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("close karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("stop"))
    }

    @Test
    fun nanobrowserTurboEngine_supportsInitialActionsMultiBatchAndSmartAutoVision() {
        val sparseSnapshot = com.example.agent.ScreenUiSnapshot(
            packageName = "com.android.chrome",
            elements = emptyList(),
            isSensitiveScreen = false
        )
        assertTrue(sparseSnapshot.needsVisionScreenshot(lastStepFailed = false, identicalScreenCount = 0, stepNum = 1))

        val ownAppSnapshot = com.example.agent.ScreenUiSnapshot(
            packageName = "com.aistudio.tapmind.vqxkpm",
            elements = emptyList(),
            isSensitiveScreen = false,
            isOwnTapMindAppScreen = true
        )
        assertFalse(ownAppSnapshot.needsVisionScreenshot(lastStepFailed = true, identicalScreenCount = 2, stepNum = 4))

        val planWithInitialActions = AgentPlanResult(
            goalSummary = "Open Chrome and search weather",
            firstSingleStep = "Open Chrome",
            steps = listOf("Open Chrome", "Search weather"),
            initialActionHint = "OPEN_APP:Chrome (com.android.chrome)",
            modelUsed = "gemini-3.7-flash",
            initialActions = listOf(
                ChainedSubAction(
                    subAgentName = "Step-1 (OPEN_APP)",
                    action = AgentActionType.OPEN_APP,
                    appNameOrPackage = "Chrome (com.android.chrome)"
                ),
                ChainedSubAction(
                    subAgentName = "Step-2 (TYPE)",
                    action = AgentActionType.TYPE,
                    targetLabel = "Search or type web address",
                    text = "Delhi weather today",
                    pressEnter = true
                )
            )
        )
        assertEquals(2, planWithInitialActions.initialActions.size)
        assertEquals(AgentActionType.OPEN_APP, planWithInitialActions.initialActions[0].action)
        assertEquals(AgentActionType.TYPE, planWithInitialActions.initialActions[1].action)

        val multiActionDecision = AgentActionDecision(
            thought = "Fill email, fill password, and click Login in one turn",
            action = AgentActionType.TYPE,
            elementId = 3,
            text = "user@example.com",
            chainedActions = listOf(
                ChainedSubAction(
                    subAgentName = "Step-1 (TYPE)",
                    action = AgentActionType.TYPE,
                    elementId = 3,
                    text = "user@example.com",
                    pressEnter = false,
                    targetLabel = "Email"
                ),
                ChainedSubAction(
                    subAgentName = "Step-2 (TYPE)",
                    action = AgentActionType.TYPE,
                    elementId = 4,
                    text = "secret123",
                    pressEnter = false,
                    targetLabel = "Password"
                ),
                ChainedSubAction(
                    subAgentName = "Step-3 (CLICK)",
                    action = AgentActionType.CLICK,
                    elementId = 7,
                    targetLabel = "Login"
                )
            )
        )
        assertEquals(3, multiActionDecision.chainedActions.size)
        assertTrue(multiActionDecision.toActionBadge().contains("CHAIN x3"))
    }

    @Test
    fun groqTaskEngine_resolvesModeAndParsesToolBatches() {
        val liveEp = AiProviderConfigStore.resolveEndpoint(
            AiProviderConfig(
                mode = AiProviderMode.GROQ_API,
                groqProfile = com.example.ai.ProviderProfileConfig(
                    apiKeys = listOf("gsk_test_key"),
                    selectedModel = "meta-llama/llama-4-scout-17b-16e-instruct"
                )
            )
        )
        assertTrue(liveEp.useGroqApi)
        assertEquals("meta-llama/llama-4-scout-17b-16e-instruct", liveEp.selectedModel)

        val batchArray = kotlinx.serialization.json.JsonArray(
            listOf(
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                        "elementId" to kotlinx.serialization.json.JsonPrimitive(5),
                        "targetLabel" to kotlinx.serialization.json.JsonPrimitive("Search")
                    )
                ),
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "action" to kotlinx.serialization.json.JsonPrimitive("SCROLL"),
                        "direction" to kotlinx.serialization.json.JsonPrimitive("DOWN")
                    )
                ),
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                        "elementId" to kotlinx.serialization.json.JsonPrimitive(99)
                    )
                )
            )
        )
        val parsed = com.example.ai.LivePipeProtocol.parseLiveActionsJsonArray(batchArray)
        assertEquals(3, parsed.size)
        assertEquals(AgentActionType.CLICK, parsed[0].action)
        assertEquals(5, parsed[0].elementId)
        assertEquals(AgentActionType.SCROLL, parsed[1].action)
        assertEquals(AgentActionType.CLICK, parsed[2].action)
        assertEquals(99, parsed[2].elementId)

        val upfrontTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "request_upfront_inputs",
            args = mapOf(
                "reasonHindi" to kotlinx.serialization.json.JsonPrimitive("दोस्त, लॉगिन के लिए ईमेल चाहिए।"),
                "fields" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "key" to kotlinx.serialization.json.JsonPrimitive("email"),
                                "labelHindi" to kotlinx.serialization.json.JsonPrimitive("आपका ईमेल आईडी"),
                                "placeholder" to kotlinx.serialization.json.JsonPrimitive("name@example.com")
                            )
                        )
                    )
                )
            ),
            roundTripMs = 120L,
            stepNumber = 1,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(1, upfrontTurn.upfrontInputsRequested.size)
        assertEquals("email", upfrontTurn.upfrontInputsRequested.first().key)
        assertTrue(upfrontTurn.upfrontInputsReasonHindi.contains("ईमेल"))
    }

    @Test
    fun livePipeProtocol_compactsHistoricalScreenTextAndParsesGroqModels() {
        val parsedGroqModels = com.example.ai.TapMindDirectAiFallback.parseGroqModelsResponse(
            """{"data":[
                {"id":"whisper-large-v3-turbo","active":true},
                {"id":"llama-3.3-70b-versatile","active":true},
                {"id":"qwen/qwen3-32b","active":true},
                {"id":"disabled-model","active":false}
            ]}"""
        )
        assertTrue(parsedGroqModels.contains("llama-3.3-70b-versatile"))
        assertTrue(parsedGroqModels.contains("qwen/qwen3-32b"))
        assertFalse(parsedGroqModels.contains("whisper-large-v3-turbo"))
        assertFalse(parsedGroqModels.contains("disabled-model"))

        val compacted = com.example.ai.LivePipeProtocol.compactHistoricalScreenText(
            "STEP #3 | APP: com.android.chrome | OK: true\nRESULT: Clicked Search\nLIVE_SCREEN_UI:\n[1] Huge dump..."
        )
        assertTrue(compacted.contains("Clicked Search"))
        assertFalse(compacted.contains("Huge dump"))
    }

    @Test
    fun livePipeProtocol_parsesSmartWaitAndWatchDeepBreakdownAndFullAutonomyActions() {
        val waitTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "wait_and_watch",
            args = mapOf(
                "waitSeconds" to kotlinx.serialization.json.JsonPrimitive(120),
                "waitUntilText" to kotlinx.serialization.json.JsonPrimitive("Open,Uninstall"),
                "reasonHindi" to kotlinx.serialization.json.JsonPrimitive("दोस्त, ऐप डाउनलोड हो रहा है, मैं इंतज़ार कर रहा हूँ।"),
                "completedMilestoneIndex" to kotlinx.serialization.json.JsonPrimitive(2)
            ),
            roundTripMs = 95L,
            stepNumber = 3,
            modelTag = "gemini-3.8-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.WAIT, waitTurn.decision.action)
        assertEquals(120, waitTurn.decision.waitSeconds)
        assertEquals("Open,Uninstall", waitTurn.decision.waitUntilText)
        assertEquals(2, waitTurn.decision.completedMilestoneIndex)
        assertTrue(waitTurn.decision.toActionBadge().contains("SMART WAIT 120s"))

        val clampedWaitTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "wait_and_watch",
            args = mapOf("waitSeconds" to kotlinx.serialization.json.JsonPrimitive(9999)),
            roundTripMs = 80L,
            stepNumber = 4,
            modelTag = "groq-live",
            batchPrefix = "GroqLive"
        )
        assertEquals(9999, clampedWaitTurn.decision.waitSeconds)

        val deepTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "execute_actions",
            args = mapOf(
                "thought" to kotlinx.serialization.json.JsonPrimitive("Deep plan + long click and normalized tap"),
                "spokenHindi" to kotlinx.serialization.json.JsonPrimitive("मैं पूरा प्लान बनाकर आगे बढ़ रहा हूँ।"),
                "milestones" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonPrimitive("Open Play Store"),
                        kotlinx.serialization.json.JsonPrimitive("Search target app"),
                        kotlinx.serialization.json.JsonPrimitive("Tap Install and wait until Open appears"),
                        kotlinx.serialization.json.JsonPrimitive("Launch installed app")
                    )
                ),
                "updatedMilestones" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonPrimitive("Wait for download to reach 100%"),
                        kotlinx.serialization.json.JsonPrimitive("Tap Open button")
                    )
                ),
                "successCriteria" to kotlinx.serialization.json.JsonPrimitive("Open button visible and app launched"),
                "actions" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("LONG_CLICK"),
                                "elementId" to kotlinx.serialization.json.JsonPrimitive(12),
                                "targetLabel" to kotlinx.serialization.json.JsonPrimitive("Download link"),
                                "targetViewIdName" to kotlinx.serialization.json.JsonPrimitive("dl_link")
                            )
                        ),
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("TAP_XY"),
                                "x" to kotlinx.serialization.json.JsonPrimitive(920),
                                "y" to kotlinx.serialization.json.JsonPrimitive(110)
                            )
                        ),
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("WAIT"),
                                "waitSeconds" to kotlinx.serialization.json.JsonPrimitive(30),
                                "waitUntilText" to kotlinx.serialization.json.JsonPrimitive("Completed")
                            )
                        ),
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                                "elementId" to kotlinx.serialization.json.JsonPrimitive(99)
                            )
                        )
                    )
                )
            ),
            roundTripMs = 140L,
            stepNumber = 1,
            modelTag = "gemini-3.8-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(4, deepTurn.milestones.size)
        assertEquals(2, deepTurn.updatedMilestones?.size)
        assertEquals("Open button visible and app launched", deepTurn.successCriteria)
        // Full AI batch is preserved (including follow-up actions after WAIT) so AI is never artificially truncated!
        assertEquals(4, deepTurn.decision.chainedActions.size)
        assertEquals(AgentActionType.LONG_CLICK, deepTurn.decision.chainedActions[0].action)
        assertEquals("dl_link", deepTurn.decision.chainedActions[0].targetViewIdName)
        assertEquals(AgentActionType.TAP_XY, deepTurn.decision.chainedActions[1].action)
        assertEquals(920, deepTurn.decision.chainedActions[1].x)
        assertEquals(110, deepTurn.decision.chainedActions[1].y)
        assertEquals(AgentActionType.WAIT, deepTurn.decision.chainedActions[2].action)
        assertEquals(30, deepTurn.decision.chainedActions[2].waitSeconds)
        assertEquals("Completed", deepTurn.decision.chainedActions[2].waitUntilText)
        assertEquals(AgentActionType.CLICK, deepTurn.decision.chainedActions[3].action)
        assertEquals(99, deepTurn.decision.chainedActions[3].elementId)

        val verifiedEditTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "execute_actions",
            args = mapOf(
                "thought" to kotlinx.serialization.json.JsonPrimitive("Verify previous search and add login step"),
                "lastStepVerified" to kotlinx.serialization.json.JsonPrimitive(true),
                "verificationNote" to kotlinx.serialization.json.JsonPrimitive("Search results loaded properly; next click aligns with goal"),
                "completedMilestoneIndex" to kotlinx.serialization.json.JsonPrimitive(1),
                "addMilestones" to kotlinx.serialization.json.JsonArray(
                    listOf(kotlinx.serialization.json.JsonPrimitive("Handle unexpected promo dialog"))
                ),
                "removeMilestoneIndices" to kotlinx.serialization.json.JsonArray(
                    listOf(kotlinx.serialization.json.JsonPrimitive(3))
                ),
                "planChangeReason" to kotlinx.serialization.json.JsonPrimitive("Already signed in; promo popup appeared"),
                "actions" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                                "elementId" to kotlinx.serialization.json.JsonPrimitive(4),
                                "targetLabel" to kotlinx.serialization.json.JsonPrimitive("Close")
                            )
                        )
                    )
                )
            ),
            roundTripMs = 110L,
            stepNumber = 2,
            modelTag = "gemini-3.8-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(true, verifiedEditTurn.decision.lastStepVerified)
        assertTrue(verifiedEditTurn.decision.verificationNote.contains("Search results loaded"))
        assertEquals(listOf("Handle unexpected promo dialog"), verifiedEditTurn.addMilestones)
        assertEquals(listOf(3), verifiedEditTurn.removeMilestoneIndices)
        assertEquals("Already signed in; promo popup appeared", verifiedEditTurn.planChangeReason)

        val finishTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "finish_task",
            args = mapOf(
                "thought" to kotlinx.serialization.json.JsonPrimitive("Alarm 7:00 AM is visibly enabled"),
                "verificationEvidence" to kotlinx.serialization.json.JsonPrimitive("7:00 AM • Alarm set for 8 hours"),
                "completedGoalCheck" to kotlinx.serialization.json.JsonPrimitive("Matches requested 7 AM alarm"),
                "completedMilestoneIndex" to kotlinx.serialization.json.JsonPrimitive(2),
                "summaryHindi" to kotlinx.serialization.json.JsonPrimitive("सुबह 7 बजे का अलार्म सेट हो गया है।")
            ),
            roundTripMs = 90L,
            stepNumber = 4,
            modelTag = "gemini-3.8-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.DONE, finishTurn.decision.action)
        assertEquals("7:00 AM • Alarm set for 8 hours", finishTurn.decision.verificationEvidence)
        assertEquals("Matches requested 7 AM alarm", finishTurn.decision.verificationNote)
        assertEquals(2, finishTurn.decision.completedMilestoneIndex)
    }

    @Test
    fun directGroqProviderProfile_persistsMultiKeysFailoverOrderAndUserSelectedModel() {
        val original = AiProviderConfig(
            mode = AiProviderMode.GROQ_API,
            groqProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("gsk_primary_1", "gsk_backup_2", "gsk_backup_3"),
                selectedKeyIndex = 1,
                selectedModel = "moonshotai/kimi-k2-instruct",
                cachedFetchedModels = listOf(
                    "llama-3.3-70b-versatile",
                    "moonshotai/kimi-k2-instruct",
                    "meta-llama/llama-4-scout-17b-16e-instruct"
                )
            )
        )

        // Primary selected index comes first, followed by backup keys for automatic fallback
        assertEquals(
            listOf("gsk_backup_2", "gsk_primary_1", "gsk_backup_3"),
            original.groqProfile.orderedKeysForFailover()
        )

        // JSON round-trip preserves keys, cached models & user's chosen model (NO hardcoded lock!)
        val json = AiProviderConfigStore.serializeConfig(original)
        val restored = AiProviderConfigStore.deserializeConfig(json)!!
        assertEquals(AiProviderMode.GROQ_API, restored.mode)
        assertEquals("moonshotai/kimi-k2-instruct", restored.groqProfile.selectedModel)
        assertEquals(1, restored.groqProfile.selectedKeyIndex)
        assertEquals(3, restored.groqProfile.cachedFetchedModels.size)

        // BuildConfig demo key never leaks placeholder
        val seededDefaults = AiProviderConfigStore.createDefaultInitialConfig()
        assertFalse(seededDefaults.groqProfile.apiKeys.any { it.contains("YOUR_GROQ_API_KEY") })
        val groqBuildKey = AiProviderConfigStore.configuredBuildGroqApiKey()
        if (groqBuildKey.isNotBlank()) {
            assertTrue(seededDefaults.groqProfile.apiKeys.contains(groqBuildKey))
            assertEquals(groqBuildKey, seededDefaults.groqProfile.primaryApiKey())
        }

        // Groq REST URLs & reasoning tag stripper work cleanly
        assertEquals("https://api.groq.com/openai/v1/chat/completions", com.example.ai.TapMindDirectAiFallback.buildChatCompletionsUrl())
        assertEquals("https://api.groq.com/openai/v1/models", com.example.ai.TapMindDirectAiFallback.buildModelsUrl())
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", com.example.ai.TapMindDirectAiFallback.buildAudioTranscriptionsUrl())
        assertEquals("Final clean answer", com.example.ai.TapMindDirectAiFallback.stripReasoningThinkTags("<think>internal reasoning</think>\nFinal clean answer"))
    }

    @Test
    fun taskAgentGroqEngine_disables1FpsVideoAndDetectsVisionModels() {
        val taskEngine = com.example.ai.TaskAgentGroqEngine(
            apiKeys = listOf("gsk_test_key"),
            selectedKeyIndex = 0,
            preferredModel = "meta-llama/llama-4-scout-17b-16e-instruct"
        )
        assertFalse(taskEngine.supportsLiveVideoStream)
        assertEquals("meta-llama/llama-4-scout-17b-16e-instruct", taskEngine.connectedModel)
        assertTrue(com.example.ai.TaskAgentGroqEngine.isVisionCapableGroqModel("meta-llama/llama-4-scout-17b-16e-instruct"))
        assertTrue(com.example.ai.TaskAgentGroqEngine.isVisionCapableGroqModel("meta-llama/llama-4-maverick-17b-128e-instruct"))
        assertFalse(com.example.ai.TaskAgentGroqEngine.isVisionCapableGroqModel("llama-3.3-70b-versatile"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("ZERO-SKIP SCROLL RULE"))
    }

    @Test
    fun sequentialVerificationAndAntiFakeCompletion_guardsPreventJumpingAndFakeDone() {
        // 1. Phone commands are NEVER misclassified as pure chat-only goals
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("Chrome khol ke weather search karo"))
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("WhatsApp open karo"))
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("Settings me WiFi on karo"))
        assertTrue(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("hello dost kaise ho"))

        // 2. Sequential verification lock: must NOT jump over unverified #0 or tick unconfirmed step
        val milestones = listOf("Open Chrome", "Search Delhi weather", "Verify temperature")
        val completed = mutableSetOf<Int>()

        // Attempting to jump directly to #1 while #0 is active -> BLOCKED!
        val jumpAttempt = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = false,
            decision = AgentActionDecision(
                thought = "Jump straight to search",
                action = AgentActionType.TYPE,
                lastStepVerified = true,
                completedMilestoneIndex = 1
            )
        )
        assertTrue(jumpAttempt.wasOutOfOrderJump)
        assertTrue(jumpAttempt.blockedReason.isNotBlank())
        assertTrue(completed.isEmpty())

        // Attempting to mark #0 complete when lastStepConfirmedSuccess == false -> BLOCKED!
        val unconfirmedZero = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = false,
            decision = AgentActionDecision(
                thought = "Claiming Chrome opened without confirmation",
                action = AgentActionType.CLICK,
                lastStepVerified = true,
                completedMilestoneIndex = 0
            )
        )
        assertFalse(unconfirmedZero.wasOutOfOrderJump)
        assertTrue(unconfirmedZero.blockedReason.isNotBlank())
        assertFalse(0 in completed)

        // Marking #0 complete when AI itself says lastStepVerified == false -> BLOCKED!
        val aiRejectedZero = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = AgentActionDecision(
                thought = "Screen changed to wrong dialog",
                action = AgentActionType.BACK,
                lastStepVerified = false,
                completedMilestoneIndex = 0
            )
        )
        assertTrue(aiRejectedZero.blockedReason.isNotBlank())
        assertFalse(0 in completed)

        // Marking #0 complete ONLY when BOTH mechanical confirmation & AI verification pass -> ADVANCED to #1!
        val validZero = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = AgentActionDecision(
                thought = "Chrome opened cleanly; now type query",
                action = AgentActionType.TYPE,
                lastStepVerified = true,
                verificationNote = "Chrome URL bar visible",
                completedMilestoneIndex = 0
            )
        )
        assertEquals("", validZero.blockedReason)
        assertEquals(0, validZero.advancedMilestoneIndex)
        assertEquals(setOf(0), completed)

        // 3. Strict anti-fake-complete evidence verification
        assertFalse(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Chrome opened done successfully",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Search or type URL", "Google", "Discover")
            )
        )
        assertFalse(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Delhi weather 34°C Sunny shown",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Search or type URL", "Google", "Chrome")
            )
        )
        assertTrue(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Delhi weather 34°C Sunny visible",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Delhi weather", "34°C", "Sunny", "Humidity 42%")
            )
        )
    }

    @Test
    fun scrollLoopBreaker_detectsOscillationAndConsecutiveScrollLoops() {
        // 1-2 scrolls in a row should NOT trigger the hard block (allows normal page exploration)
        assertFalse(
            com.example.agent.TapMindAgentService.hasScrollLoopOrOscillation(
                directions = listOf("DOWN", "DOWN"),
                consecutiveCount = 2
            )
        )

        // Oscillating DOWN -> UP -> DOWN across 3 scrolls triggers hard scroll-loop breaker
        assertTrue(
            com.example.agent.TapMindAgentService.hasScrollLoopOrOscillation(
                directions = listOf("DOWN", "UP", "DOWN"),
                consecutiveCount = 3
            )
        )

        // 4+ consecutive same-direction scrolls without clicking/acting also triggers breaker
        assertTrue(
            com.example.agent.TapMindAgentService.hasScrollLoopOrOscillation(
                directions = listOf("DOWN", "DOWN", "DOWN", "DOWN"),
                consecutiveCount = 4
            )
        )

        // Single direction for 3 scrolls is allowed (long list scanning) until 4th consecutive scroll
        assertFalse(
            com.example.agent.TapMindAgentService.hasScrollLoopOrOscillation(
                directions = listOf("DOWN", "DOWN", "DOWN"),
                consecutiveCount = 3
            )
        )
    }

    @Test
    fun taskCompletionGuard_blocksQueryEchoFakeCompleteAndAlwaysAnnouncesCompletion() {
        // Merely echoing typed query text from an editable input box must be BLOCKED (zero hardcoding!)
        assertFalse(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Delhi weather",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Delhi weather", "Search"),
                editableLabels = listOf("Delhi weather"),
                alreadySearchedQuery = "Delhi weather"
            )
        )

        // Genuine non-editable result text on screen passes cleanly
        assertTrue(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "34°C Mostly Sunny Humidity 42%",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Delhi weather", "34°C", "Mostly Sunny", "Humidity 42%"),
                editableLabels = listOf("Delhi weather"),
                alreadySearchedQuery = "Delhi weather"
            )
        )

        // Guaranteed Hindi completion announcement even if raw spokenHindi is blank or omits completion words
        val emptyFallback = com.example.agent.TapMindAgentService.buildCompletionAnnouncementHindi(
            rawSpokenHindi = "",
            thought = "Done",
            activeGoal = "Open YouTube"
        )
        assertTrue(emptyFallback.contains("पूरा"))

        val partialSpoken = com.example.agent.TapMindAgentService.buildCompletionAnnouncementHindi(
            rawSpokenHindi = "मौसम 34 डिग्री है।",
            thought = "Done",
            activeGoal = "Check weather"
        )
        assertTrue(partialSpoken.contains("पूरा"))
    }

    @Test
    fun smartBandHardwareLockAndWavHeaderParser_workAccurately() {
        // When hardware lock is ON and M3 Band MAC is bound, only matching band passes
        assertTrue(
            com.example.band.TapMindBluetoothBandManager.matchesAuthorizedBand(
                deviceName = "M3",
                deviceAddress = "AA:BB:CC:11:22:33",
                authorizedName = "M3",
                authorizedAddress = "AA:BB:CC:11:22:33",
                hardwareLockEnabled = true
            )
        )
        assertFalse(
            com.example.band.TapMindBluetoothBandManager.matchesAuthorizedBand(
                deviceName = "Other Speaker",
                deviceAddress = "FF:EE:DD:99:88:77",
                authorizedName = "M3",
                authorizedAddress = "AA:BB:CC:11:22:33",
                hardwareLockEnabled = true
            )
        )

        // Valid 44-byte RIFF/WAVE header parses exact PCM sample rate, channels, bits & data length
        val wav = java.nio.ByteBuffer.allocate(60).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(52)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // Mono
            putInt(22050)
            putInt(44100)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(16)
            put(ByteArray(16))
        }.array()
        val parsed = com.example.band.TapMindBandAudioEngine.parseWavHeader(wav)
        assertEquals(22050, parsed?.sampleRate)
        assertEquals(1, parsed?.channels)
        assertEquals(16, parsed?.bitsPerSample)
        assertEquals(44, parsed?.dataOffset)
        assertEquals(16, parsed?.dataLength)
    }

    @Test
    fun normalAiUtilities_parseTimersTranslatorMemoryAndLectureNotesJson() {
        val studyTimer = com.example.band.TapMindUtilityEngine.parseTimerCommand("25 minute ka study timer lagao")
        assertEquals(25 * 60, studyTimer?.durationSeconds)
        assertEquals("Study Timer", studyTimer?.label)

        val cancelTimer = com.example.band.TapMindUtilityEngine.parseTimerCommand("timer cancel karo")
        assertTrue(cancelTimer?.isCancelRequest == true)

        assertEquals(
            com.example.agent.TranslatorDirection.HI_TO_EN,
            com.example.band.TapMindUtilityEngine.parseTranslatorToggleCommand("hindi to english translator on karo")
        )
        assertEquals(
            com.example.agent.TranslatorDirection.OFF,
            com.example.band.TapMindUtilityEngine.parseTranslatorToggleCommand("translator band karo")
        )

        val (cleanReply, extractedMem) = com.example.ai.TapMindNormalAiEngine.extractAndStripMemoryDirectives(
            "बिल्कुल राहुल, मैं याद रखूँगा कि आप NEET की तैयारी कर रहे हैं।\n[MEMORY_SAVE: Target Exam=NEET 2026]"
        )
        assertFalse(cleanReply.contains("MEMORY_SAVE"))
        assertEquals(listOf("Target Exam" to "NEET 2026"), extractedMem)

        val notes = com.example.notes.NotesPdfGenerator.parseStructuredNotesJson(
            """```json
            {"title":"Newton Laws of Motion","subject":"Physics","keyHighlights":["Inertia","F = ma"],"bulletPoints":["First law defines inertia"],"definitionsOrFormulas":["F = m * a"],"revisionQa":["Q: Unit of force? A: Newton"],"spokenSummaryHindi":"न्यूटन के नियमों के शॉर्ट नोट्स तैयार हैं।"}
            ```"""
        )
        assertEquals("Newton Laws of Motion", notes.title)
        assertEquals("Physics", notes.subject)
        assertTrue(notes.toReadableMarkdown().contains("F = m * a"))
    }

    @Test
    fun intentRouter_parsesTaskAndNormalJsonStrictlyWithoutHardcoding() {
        val taskDecision = com.example.ai.TapMindIntentRouter.parseIntentRouteJson(
            """```json
            {"route":"TASK","reason":"User wants to open WhatsApp and message Rahul"}
            ```"""
        )
        assertEquals(com.example.ai.AutoRouteTarget.TASK, taskDecision.target)
        assertTrue(taskDecision.reason.contains("WhatsApp"))

        val normalDecision = com.example.ai.TapMindIntentRouter.parseIntentRouteJson(
            """{"route":"NORMAL","reason":"General science question about black holes"}"""
        )
        assertEquals(com.example.ai.AutoRouteTarget.NORMAL, normalDecision.target)
        assertTrue(normalDecision.reason.contains("black holes"))

        val bareTokenFallback = com.example.ai.TapMindIntentRouter.parseIntentRouteJson("TASK")
        assertEquals(com.example.ai.AutoRouteTarget.TASK, bareTokenFallback.target)
    }

    @Test
    fun normalGroqEngineAndSeparatedHistories_areConfiguredProperly() {
        assertEquals("https://api.groq.com/openai/v1", com.example.ai.AiProviderConfig.GROQ_BASE_URL)
        // Zero hardcoded default model — live models are always fetched from /models
        assertEquals("", com.example.ai.AiProviderConfigStore.createDefaultInitialConfig().selectedModel)
        assertEquals("Fetch Live Model", com.example.ai.AiProviderConfig.shortModelDisplayName(""))

        // Live /models JSON parser discovers both chat and Whisper audio models dynamically
        val sampleModelsJson = """
            {"data":[
              {"id":"custom-live-chat-model","active":true},
              {"id":"whisper-live-v3","active":true},
              {"id":"inactive-model","active":false}
            ]}
        """.trimIndent()
        val allLiveIds = com.example.ai.TapMindDirectAiFallback.parseAllActiveGroqModelIds(sampleModelsJson)
        assertEquals(listOf("custom-live-chat-model", "whisper-live-v3"), allLiveIds)
        val chatOnlyIds = com.example.ai.TapMindDirectAiFallback.parseGroqModelsResponse(sampleModelsJson)
        assertEquals(listOf("custom-live-chat-model"), chatOnlyIds)

        // HTTP 404 model-not-found detection triggers automatic live-model recovery
        val err404 = com.example.ai.TapMindDirectAiFallback.GroqHttpException(
            statusCode = 404,
            rawBody = """{"error":{"message":"The model `llama-3.3-70b-versatile` does not exist or you do not have access to it.","code":"model_not_found"}}""",
            message = "HTTP 404: The model `llama-3.3-70b-versatile` does not exist or you do not have access to it."
        )
        assertTrue(com.example.ai.TapMindDirectAiFallback.isModelUnavailableError(err404))
        val err429 = com.example.ai.TapMindDirectAiFallback.GroqHttpException(
            statusCode = 429,
            rawBody = """{"error":{"message":"Rate limit reached"}}""",
            message = "HTTP 429: Rate limit reached"
        )
        assertFalse(com.example.ai.TapMindDirectAiFallback.isModelUnavailableError(err429))

        val taskSession = com.example.data.ChatSessionEntity(
            title = "Open YouTube",
            modeType = com.example.data.ChatSessionEntity.MODE_TASK
        )
        val normalSession = com.example.data.ChatSessionEntity(
            title = "Live Physics Chat",
            modeType = com.example.data.ChatSessionEntity.MODE_NORMAL
        )
        assertEquals("TASK", taskSession.modeType)
        assertEquals("NORMAL", normalSession.modeType)
        assertTrue(taskSession.modeType != normalSession.modeType)

        // Normal AI Mode unlocked by default for immediate testing while keeping phone speaker muted
        val defaultBandState = com.example.band.BluetoothBandState()
        assertFalse(defaultBandState.hardwareLockEnabled)
        assertTrue(defaultBandState.isAppUnlockedForBand)
        assertFalse(defaultBandState.isAudioOutputPermitted)
    }

    @Test
    fun taskModeGroqEngineAndLiveGoogleSearch_wiredInBothModes() {
        // 1. Live Web Search uses `web_search_live` tool name
        assertEquals("web_search_live", com.example.ai.TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
        val searchTool = com.example.ai.TapMindLiveGoogleSearchEngine.buildWebSearchToolDeclaration()
        assertTrue(searchTool.toString().isNotBlank())

        // 2. Task Mode Groq Engine registers all 13 OpenAI tools (including on-demand skills)
        val toolNames = com.example.ai.TaskAgentGroqEngine.TASK_TOOL_NAMES
        assertEquals(13, toolNames.size)
        assertTrue(toolNames.contains("execute_actions"))
        assertTrue(toolNames.contains("place_call"))
        assertTrue(toolNames.contains("send_sms_message"))
        assertTrue(toolNames.contains("device_clipboard"))
        assertTrue(toolNames.contains("web_search_live"))
        assertTrue(toolNames.contains("inspect_screen_vision"))
        assertTrue(toolNames.contains("check_installed_apps"))
        assertTrue(toolNames.contains("inspect_app"))

        // 3. Task Mode system prompt explicitly documents web_search_live and on-demand skills
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("web_search_live"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("inspect_screen_vision"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("check_installed_apps"))

        // 4. Tier-2 Direct Live Web parsers (Google News RSS & DuckDuckGo HTML) and AI Rescue JSON parser work accurately
        val rssXml = """
            <rss><channel>
              <item>
                <title>India vs Australia 2nd Test Live Score &amp; Updates</title>
                <link>https://news.google.com/articles/demo</link>
                <pubDate>Sun, 13 Dec 2026 06:00:00 GMT</pubDate>
                <source url="https://espncricinfo.com">ESPNcricinfo</source>
              </item>
            </channel></rss>
        """.trimIndent()
        val parsedRss = com.example.ai.TapMindLiveGoogleSearchEngine.parseGoogleNewsRssXml(rssXml)
        assertEquals(1, parsedRss.size)
        assertEquals("India vs Australia 2nd Test Live Score & Updates", parsedRss.first().title)
        assertEquals("ESPNcricinfo", parsedRss.first().source)

        val ddgHtml = """
            <div class="result">
              <a class="result__a" href="https://www.cricbuzz.com">Live Cricket Score - Today&#39;s Matches</a>
              <a class="result__snippet">IND vs AUS live match schedule &amp; commentary today.</a>
            </div>
        """.trimIndent()
        val parsedDdg = com.example.ai.TapMindLiveGoogleSearchEngine.parseDuckDuckGoHtml(ddgHtml)
        assertEquals(1, parsedDdg.size)
        assertTrue(parsedDdg.first().title.contains("Today's Matches"))
        assertTrue(parsedDdg.first().snippet.contains("IND vs AUS"))

        val rescue = com.example.ai.TapMindLiveGoogleSearchEngine.parseRescueEvaluationJson(
            """```json
            {"needsLiveSearch":true,"searchQuery":"today live cricket match schedule India","reason":"AI refused live match query"}
            ```"""
        )
        assertEquals(true, rescue?.needsLiveSearch)
        assertEquals("today live cricket match schedule India", rescue?.searchQuery)

        val dynamicPauseSuggestions = com.example.ai.TapMindLiveGoogleSearchEngine.parsePauseSuggestionsJson(
            """{"suggestions":["Open 2048 game first link","Search 2048 tips on Chrome","Play 2048 fullscreen"]}"""
        )
        assertEquals(3, dynamicPauseSuggestions.size)
        assertEquals("Open 2048 game first link", dynamicPauseSuggestions.first())

        // 5. Runtime state cleanly tracks persistent Task Live WS and Live Google Search independently of Normal Live WS
        val defaultState = com.example.agent.AgentLiveState()
        assertFalse(defaultState.isTaskLiveWsConnected)
        assertFalse(defaultState.isTaskLiveWsConnecting)
        assertFalse(defaultState.isTaskLiveVoiceLoopActive)
        assertEquals("", defaultState.liveGoogleSearchStatus)
    }

    @Test
    fun upfrontDocumentVaultAndAutoOtpCapture_workEndToEnd() {
        // 1. Pre-task Upfront Document & Text fields parsing
        val fieldsArray = kotlinx.serialization.json.JsonArray(
            listOf(
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "key" to kotlinx.serialization.json.JsonPrimitive("aadhaar_pdf"),
                        "labelHindi" to kotlinx.serialization.json.JsonPrimitive("आधार कार्ड PDF / फोटो"),
                        "placeholder" to kotlinx.serialization.json.JsonPrimitive("Aadhaar.pdf"),
                        "fieldType" to kotlinx.serialization.json.JsonPrimitive("DOCUMENT")
                    )
                ),
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "key" to kotlinx.serialization.json.JsonPrimitive("full_name"),
                        "labelHindi" to kotlinx.serialization.json.JsonPrimitive("आपका पूरा नाम"),
                        "fieldType" to kotlinx.serialization.json.JsonPrimitive("TEXT")
                    )
                )
            )
        )
        val parsedFields = com.example.ai.LivePipeProtocol.parseUpfrontInputsArray(fieldsArray)
        assertEquals(2, parsedFields.size)
        assertTrue(parsedFields[0].isDocument)
        assertEquals("DOCUMENT", parsedFields[0].fieldType)
        assertFalse(parsedFields[1].isDocument)
        assertEquals("TEXT", parsedFields[1].fieldType)

        // 2. Permanent Saved Document Vault JSON round-trip serialization
        val vaultSample = mapOf(
            "aadhaar_pdf" to com.example.agent.SavedDocumentRecord(
                key = "aadhaar_pdf",
                labelHindi = "Aadhaar",
                displayName = "my_aadhaar.pdf",
                mimeType = "application/pdf",
                localFilePath = "/data/user/0/tapmind/files/tapmind_doc_vault/aadhaar.pdf",
                savedAtMs = 1700000000000L
            )
        )
        val encoded = com.example.agent.AgentRuntimeState.serializeDocumentsMap(vaultSample)
        val decoded = com.example.agent.AgentRuntimeState.deserializeDocumentsMap(encoded)
        assertEquals(1, decoded.size)
        assertEquals("my_aadhaar.pdf", decoded["aadhaar_pdf"]?.displayName)
        assertEquals("application/pdf", decoded["aadhaar_pdf"]?.mimeType)

        // 3. Enhanced Auto-OTP extraction (G-prefix, hyphenated, bank SMS, year filtering)
        val googleOtp = com.example.agent.TapMindAccessibilityService.extractOtpCodesFromText(
            "G-482910 is your Google verification code."
        )
        assertTrue(googleOtp.contains("482910"))

        val hyphenOtp = com.example.agent.TapMindAccessibilityService.extractOtpCodesFromText(
            "Your login OTP code is 739-204 valid for 5 mins."
        )
        assertTrue(hyphenOtp.contains("739204"))

        val yearOnly = com.example.agent.TapMindAccessibilityService.extractOtpCodesFromText(
            "Meeting scheduled for December 2026 in Delhi."
        )
        assertTrue(yearOnly.isEmpty())

        // 4. Full Autonomy prompt enforces Auto-OTP and Pre-Task Document Vault rules
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("SAVED_DOCUMENTS_VAULT"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("AUTO-OTP"))
    }

    @Test
    fun unconstrainedNotesPdf_geminiMaleVoiceChunking_andZeroHardcodedLimits() {
        // 1. Dynamic Notes PDF supports arbitrary AI-chosen headings and unlimited points
        val dynamicJson = """
            {
              "title": "Electrostatics & Gauss Law Full Lecture Notes",
              "subject": "Physics Class 12",
              "summary": "Complete breakdown of electric flux, Gaussian surfaces, and derivations discussed in class.",
              "sections": [
                {
                  "heading": "Core Concept of Electric Flux",
                  "points": [
                    "Flux Phi = E · A = E A cos(theta) measures field lines crossing an area.",
                    "SI unit is N·m^2/C and it is a scalar quantity."
                  ]
                },
                {
                  "heading": "Gauss Law Derivation & Applications",
                  "points": [
                    "Total flux through any closed surface equals q_enclosed / epsilon_0.",
                    "For an infinite line charge, E = lambda / (2 * pi * epsilon_0 * r).",
                    "For a thin infinite sheet, E = sigma / (2 * epsilon_0), independent of distance."
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsed = com.example.notes.NotesPdfGenerator.parseStructuredNotesJson(dynamicJson)
        assertEquals("Electrostatics & Gauss Law Full Lecture Notes", parsed.title)
        assertEquals(2, parsed.resolvedSections().size)
        assertEquals("Core Concept of Electric Flux", parsed.resolvedSections()[0].heading)
        assertEquals(3, parsed.resolvedSections()[1].points.size)
        assertTrue(parsed.toReadablePreview().contains("GAUSS LAW DERIVATION & APPLICATIONS"))

        // 2. Gemini Male Voice TTS chunks long paragraphs seamlessly with zero truncation
        val longReply = buildString {
            repeat(15) { i ->
                append("यह पैराग्राफ नंबर ${i + 1} है जिसमें विस्तार से पूरी जानकारी बिना किसी कटौती के समझाई गई है। ")
            }
        }
        val chunks = com.example.ai.GeminiMaleVoiceTtsEngine.chunkTextForSeamlessSpeech(longReply)
        assertTrue(chunks.size >= 2)
        val rejoined = chunks.joinToString(" ")
        assertTrue(rejoined.contains("पैराग्राफ नंबर 1"))
        assertTrue(rejoined.contains("पैराग्राफ नंबर 15"))
        assertEquals(24_000, com.example.ai.GeminiMaleVoiceTtsEngine.parseSampleRateFromMime("audio/L16;codec=pcm;rate=24000"))

        // 3. Hardcoded max 12 words cap is removed from LivePipeProtocol
        assertFalse(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("max 12 words"))
    }

    @Test
    fun heyRemindWakeWordAndVoiceNoiseFilter_workAccurately() {
        val r1 = TapMindVoiceController.detectHeyMindWakeWord("Hey Remind")
        assertTrue(r1.detected)
        assertEquals("", r1.inlineCommand)

        val r2 = TapMindVoiceController.detectHeyMindWakeWord("Hey Remind Chrome open karo")
        assertTrue(r2.detected)
        assertEquals("Chrome open karo", r2.inlineCommand)

        val r3 = TapMindVoiceController.detectHeyMindWakeWord("हे रिमाइंड, यूट्यूब चलाओ")
        assertTrue(r3.detected)
        assertEquals("यूट्यूब चलाओ", r3.inlineCommand)

        val r4 = TapMindVoiceController.detectHeyMindWakeWord("hey rewind open settings")
        assertTrue(r4.detected)
        assertEquals("open settings", r4.inlineCommand)

        val r5 = TapMindVoiceController.detectHeyMindWakeWord("ये रिमाइंड")
        assertTrue(r5.detected)

        assertFalse(TapMindVoiceController.detectHeyMindWakeWord("Please remind me tomorrow at 8").detected)

        // Noise / filler utterances are rejected cleanly
        assertFalse(TapMindVoiceController.isValidVoiceUtterance(""))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("   "))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("hmm"))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("uh"))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("हम्म"))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("j"))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("..."))

        // Meaningful short and normal utterances are accepted cleanly
        assertTrue(TapMindVoiceController.isValidVoiceUtterance("हाँ"))
        assertTrue(TapMindVoiceController.isValidVoiceUtterance("ok"))
        assertTrue(TapMindVoiceController.isValidVoiceUtterance("Open Chrome and search weather"))
    }

    @Test
    fun alarmCommandParsing_detectsEnglishHindiAndCancelRequests() {
        val alarmEn = com.example.band.TapMindUtilityEngine.parseTimerCommand("set a 2 minute alarm")
        assertTrue(alarmEn != null)
        assertEquals(120, alarmEn!!.durationSeconds)
        assertEquals("TapMind Alarm", alarmEn.label)
        assertFalse(alarmEn.isCancelRequest)

        val alarmHi = com.example.band.TapMindUtilityEngine.parseTimerCommand("10 सेकंड का अलार्म लगाओ")
        assertTrue(alarmHi != null)
        assertEquals(10, alarmHi!!.durationSeconds)
        assertEquals("TapMind Alarm", alarmHi.label)

        val alarmStop = com.example.band.TapMindUtilityEngine.parseTimerCommand("alarm band karo")
        assertTrue(alarmStop != null)
        assertTrue(alarmStop!!.isCancelRequest)
    }

    @Test
    fun modeIsolationAndTaskModeConversationalFastPath_workWithoutAutoDetection() {
        val defaultState = com.example.agent.AgentLiveState()
        assertFalse(defaultState.isAutoIntentRoutingEnabled)

        // Longer casual questions in Task Mode take the fast conversational path cleanly
        assertTrue(
            com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal(
                "bharat ki rajdhani kya hai aur iske itihas ke bare me batao"
            )
        )
        // Actual phone tasks still run full UI automation
        assertFalse(
            com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal(
                "WhatsApp khol kar Rahul ko good morning message bhejo"
            )
        )
        assertTrue(
            com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains(
                "FREE CONVERSATION & GENERAL QUESTIONS INSIDE TASK MODE"
            )
        )
    }

    @Test
    fun unrestrictedToolsAndNoHardcodedCaps_inLivePipeProtocolAndDynamicGroqConfigIntact() {
        // Default fallback is Groq only when blank — never locks user-selected model
        assertEquals("https://api.groq.com/openai/v1", com.example.ai.AiProviderConfig.GROQ_BASE_URL)

        // Direct call tool
        val callTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "place_call",
            args = mapOf(
                "phoneNumber" to kotlinx.serialization.json.JsonPrimitive("+919876543210"),
                "spokenHindi" to kotlinx.serialization.json.JsonPrimitive("मैं डायलर खोल रहा हूँ।")
            ),
            roundTripMs = 45L,
            stepNumber = 1,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.DIAL_NUMBER, callTurn.decision.action)
        assertEquals("+919876543210", callTurn.decision.phoneNumber)

        // Direct SMS tool (multi-recipient)
        val smsTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "send_sms_message",
            args = mapOf(
                "phoneNumber" to kotlinx.serialization.json.JsonPrimitive("+919876543210;9123456789"),
                "text" to kotlinx.serialization.json.JsonPrimitive("Meeting at 5 PM"),
                "spokenHindi" to kotlinx.serialization.json.JsonPrimitive("SMS तैयार है।")
            ),
            roundTripMs = 50L,
            stepNumber = 2,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.SEND_SMS, smsTurn.decision.action)
        assertEquals("+919876543210;9123456789", smsTurn.decision.phoneNumber)
        assertEquals("Meeting at 5 PM", smsTurn.decision.text)

        // Clipboard tool
        val clipGetTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "device_clipboard",
            args = mapOf("mode" to kotlinx.serialization.json.JsonPrimitive("GET")),
            roundTripMs = 20L,
            stepNumber = 3,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.CLIPBOARD_GET, clipGetTurn.decision.action)

        val clipSetTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "device_clipboard",
            args = mapOf(
                "mode" to kotlinx.serialization.json.JsonPrimitive("SET"),
                "text" to kotlinx.serialization.json.JsonPrimitive("OTP-4421")
            ),
            roundTripMs = 20L,
            stepNumber = 4,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.CLIPBOARD_SET, clipSetTurn.decision.action)
        assertEquals("OTP-4421", clipSetTurn.decision.text)

        // Uncapped action batch (>15 actions) + new action types parsed completely
        val bigActions = kotlinx.serialization.json.JsonArray(
            (1..18).map { idx ->
                when (idx) {
                    1 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("SWIPE"),
                            "x" to kotlinx.serialization.json.JsonPrimitive(500),
                            "y" to kotlinx.serialization.json.JsonPrimitive(800),
                            "x2" to kotlinx.serialization.json.JsonPrimitive(500),
                            "y2" to kotlinx.serialization.json.JsonPrimitive(200),
                            "durationMs" to kotlinx.serialization.json.JsonPrimitive(350)
                        )
                    )
                    2 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("KEY_PRESS"),
                            "text" to kotlinx.serialization.json.JsonPrimitive("NOTIFICATIONS")
                        )
                    )
                    3 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("MEDIA_CONTROL"),
                            "text" to kotlinx.serialization.json.JsonPrimitive("NEXT")
                        )
                    )
                    4 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("SYSTEM_SETTINGS"),
                            "text" to kotlinx.serialization.json.JsonPrimitive("BLUETOOTH")
                        )
                    )
                    5 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("DEVICE_UTILITY"),
                            "text" to kotlinx.serialization.json.JsonPrimitive("TORCH_ON")
                        )
                    )
                    else -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                            "elementId" to kotlinx.serialization.json.JsonPrimitive(idx)
                        )
                    )
                }
            }
        )
        val uncappedTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "execute_actions",
            args = mapOf("actions" to bigActions),
            roundTripMs = 100L,
            stepNumber = 5,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(18, uncappedTurn.decision.chainedActions.size)
        assertEquals(AgentActionType.SWIPE, uncappedTurn.decision.chainedActions[0].action)
        assertEquals(500, uncappedTurn.decision.chainedActions[0].x2)
        assertEquals(200, uncappedTurn.decision.chainedActions[0].y2)
        assertEquals(350, uncappedTurn.decision.chainedActions[0].durationMs)
        assertEquals(AgentActionType.KEY_PRESS, uncappedTurn.decision.chainedActions[1].action)
        assertEquals(AgentActionType.MEDIA_CONTROL, uncappedTurn.decision.chainedActions[2].action)
        assertEquals(AgentActionType.SYSTEM_SETTINGS, uncappedTurn.decision.chainedActions[3].action)
        assertEquals(AgentActionType.DEVICE_UTILITY, uncappedTurn.decision.chainedActions[4].action)

        // Long 35+ word conversational query is no longer artificially capped at 30 words
        val longQuestion =
            "Please explain in simple words why the sky looks blue during daytime and turns orange red at sunset " +
                "and also tell me how Rayleigh scattering scatters shorter blue wavelengths more than red wavelengths " +
                "in our atmosphere today"
        assertTrue(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal(longQuestion))

        // Action intents trigger full agent tools
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("Rahul ko phone call lagao"))
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("clipboard copy check karo"))
    }

    @Test
    fun singleRecipientSosHelpers_sanitizeSingleNumberFormatExactLocationAndPromotePrimary() {
        assertEquals(
            com.example.band.TapMindUtilityEngine.normalizePhoneKey("+91 98765-43210"),
            com.example.band.TapMindUtilityEngine.normalizePhoneKey("9876543210")
        )
        // Strictly 1 recipient number only (strips spaces, dashes, and any accidental secondary numbers after ; or ,)
        assertEquals(
            "+919876543210",
            com.example.band.TapMindUtilityEngine.sanitizeSinglePhoneNumber("+91 98765-43210; 9123456789")
        )
        assertEquals(
            "smsto:+919876543210",
            com.example.band.TapMindUtilityEngine.buildSingleRecipientSmsUriString("+91 98765 43210")
        )
        assertEquals(
            "https://maps.google.com/?q=28.613939,77.209021",
            com.example.band.TapMindUtilityEngine.formatExactLocationMapsLink(28.6139391, 77.2090212)
        )

        val invalid = com.example.band.TapMindUtilityEngine.saveSosContactInMemory(emptyList(), "Test", "12")
        assertEquals(com.example.band.SosSaveStatus.INVALID, invalid.status)

        val firstSave = com.example.band.TapMindUtilityEngine.saveSosContactInMemory(emptyList(), "Papa", "+91 98765 43210")
        assertEquals(com.example.band.SosSaveStatus.SAVED, firstSave.status)
        assertEquals(1, firstSave.contacts.size)

        val duplicateSave = com.example.band.TapMindUtilityEngine.saveSosContactInMemory(firstSave.contacts, "Papa 2", "9876543210")
        assertEquals(com.example.band.SosSaveStatus.ALREADY_SAVED, duplicateSave.status)
        assertEquals(1, duplicateSave.contacts.size)

        val secondSave = com.example.band.TapMindUtilityEngine.saveSosContactInMemory(duplicateSave.contacts, "Mummy", "9123456789")
        assertEquals(com.example.band.SosSaveStatus.SAVED, secondSave.status)
        assertEquals(2, secondSave.contacts.size)

        val promoted = com.example.band.TapMindUtilityEngine.promotePrimarySosContactInMemory(secondSave.contacts, "9123456789")
        assertEquals("Mummy", promoted.first().name)
        assertEquals("Papa", promoted[1].name)

        val afterRemove = com.example.band.TapMindUtilityEngine.removeSosContactInMemory(promoted, "+919876543210")
        assertEquals(1, afterRemove.size)
        assertEquals("Mummy", afterRemove.first().name)

        // Crash-regression test: zero-plugin JSON serialization/deserialization must never throw SerializationException
        val serializedSos = com.example.band.TapMindUtilityEngine.serializeSosContacts(promoted)
        val deserializedSos = com.example.band.TapMindUtilityEngine.deserializeSosContacts(serializedSos)
        assertEquals(2, deserializedSos.size)
        assertEquals("Mummy", deserializedSos[0].name)
        assertEquals("9123456789", deserializedSos[0].phone)
        assertEquals("Papa", deserializedSos[1].name)
        assertEquals("+91 98765 43210", deserializedSos[1].phone)

        // Permanent document vault round-trip preserves both primary internal path and mirrored phone storage backup path
        val docRecord = com.example.agent.SavedDocumentRecord(
            key = "aadhaar",
            labelHindi = "Aadhaar",
            displayName = "aadhaar.pdf",
            mimeType = "application/pdf",
            localFilePath = "/data/user/0/app/files/tapmind_doc_vault/aadhaar_aadhaar.pdf",
            backupFilePath = "/storage/emulated/0/Android/data/app/files/Documents/TapMindVault/Documents/aadhaar_aadhaar.pdf",
            savedAtMs = 1734150000000L
        )
        val serializedDocs = com.example.agent.AgentRuntimeState.serializeDocumentsMap(mapOf("aadhaar" to docRecord))
        val deserializedDocs = com.example.agent.AgentRuntimeState.deserializeDocumentsMap(serializedDocs)
        assertEquals(1, deserializedDocs.size)
        assertEquals(docRecord.localFilePath, deserializedDocs["aadhaar"]?.localFilePath)
        assertEquals(docRecord.backupFilePath, deserializedDocs["aadhaar"]?.backupFilePath)

        // WhatsApp SOS single-recipient formatting (auto +91 for 10-digit Indian numbers, preserves explicit country codes)
        assertEquals("919876543210", com.example.band.TapMindUtilityEngine.formatWhatsAppDigits("9876543210"))
        assertEquals("919876543210", com.example.band.TapMindUtilityEngine.formatWhatsAppDigits("+91 98765-43210"))
        assertEquals("14155550199", com.example.band.TapMindUtilityEngine.formatWhatsAppDigits("+1 415-555-0199"))
        val waUrl = com.example.band.TapMindUtilityEngine.buildWhatsAppSosUrl(
            "9876543210",
            "EMERGENCY SOS https://maps.google.com/?q=28.613939,77.209021"
        )
        assertTrue(waUrl.startsWith("https://wa.me/919876543210?text="))
        assertTrue(waUrl.contains("maps.google.com"))
    }

    @Test
    fun switchToTaskModeCommand_matchesHindiHinglishEnglishAndRejectsQuestionsOrExit() {
        val positives = listOf(
            "switch to task mode",
            "Switch to TaskMode",
            "task mode on karo",
            "task mode me jao",
            "task mode mein switch karo",
            "task mode chalu karo",
            "open task mode",
            "go to task mode",
            "टास्क मोड में स्विच करो",
            "टास्क मोड चालू करो",
            "टास्क मोड",
            "task mode"
        )
        for (phrase in positives) {
            assertTrue("Expected positive match for: $phrase", com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand(phrase))
        }

        val negatives = listOf(
            "what is task mode?",
            "task mode kya hota hai",
            "explain task mode",
            "task mode off karo",
            "task mode band karo",
            "switch from task mode to normal mode",
            "hello how are you",
            "aaj ka mausam batao"
        )
        for (phrase in negatives) {
            assertFalse("Expected negative match for: $phrase", com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand(phrase))
        }
    }

    @Test
    fun notesPdfGenerator_splitsLongTranscriptAndMergesSectionsWithoutLoss() {
        val sentence = "Newton's second law states that force equals mass times acceleration in classical mechanics. "
        val longTranscript = buildString {
            repeat(300) { idx ->
                append("Topic $idx: ")
                append(sentence)
                if (idx % 20 == 19) append("\n\n")
            }
        }

        val chunks = com.example.notes.NotesPdfGenerator.splitTranscriptIntoChunks(longTranscript, maxChars = 4_000)
        assertTrue("Long multi-hour transcript must split into multiple safe chunks", chunks.size >= 6)
        assertTrue("Every chunk must stay within safe TPM budget", chunks.all { it.length <= 4_100 })
        assertTrue(chunks.first().contains("Topic 0:"))
        assertTrue(chunks.last().contains("Topic 299:"))

        val part1 = com.example.notes.StructuredLectureNotes(
            title = "Classical Mechanics Full Lecture",
            subject = "Physics",
            summary = "Part 1 covers Newton's laws of motion.",
            sections = listOf(
                com.example.notes.DynamicNoteSection("Laws of Motion", listOf("First law: inertia", "Second law: F = ma"))
            )
        )
        val part2 = com.example.notes.StructuredLectureNotes(
            title = "Smart Study Notes",
            subject = "General",
            summary = "Part 2 covers conservation of momentum and energy.",
            sections = listOf(
                com.example.notes.DynamicNoteSection("Laws of Motion", listOf("Third law: action-reaction")),
                com.example.notes.DynamicNoteSection("Conservation Laws", listOf("Momentum is conserved in isolated systems"))
            )
        )

        val merged = com.example.notes.NotesPdfGenerator.mergeChunkedStructuredNotes(listOf(part1, part2))
        assertEquals("Classical Mechanics Full Lecture", merged.title)
        assertEquals("Physics", merged.subject)
        assertTrue(merged.summary.contains("Newton's laws"))
        assertTrue(merged.summary.contains("conservation of momentum"))
        assertEquals(2, merged.sections.size)
        assertEquals(3, merged.sections[0].points.size)
        assertEquals(1, merged.sections[1].points.size)

        // Multi-hour duration formatting
        assertEquals("05:12", com.example.notes.NotesPdfGenerator.formatDurationLabel(312))
        assertEquals("02:15:09", com.example.notes.NotesPdfGenerator.formatDurationLabel(2 * 3600 + 15 * 60 + 9))
    }

    @Test
    fun liveGoogleSearchEngine_parsesBingBackupAndCapsToolPayloadSize() {
        val sampleBingXml = """
            <rss><channel>
              <item>
                <title><![CDATA[India wins thriller match today]]></title>
                <description><![CDATA[India chased 280 in the final over with 3 wickets remaining.]]></description>
                <News:Source>Sports Desk</News:Source>
                <pubDate>Tue, 15 Dec 2026 10:00:00 GMT</pubDate>
                <link>https://example.com/cricket</link>
              </item>
            </channel></rss>
        """.trimIndent()
        val parsed = com.example.ai.TapMindLiveGoogleSearchEngine.parseBingNewsRssXml(sampleBingXml)
        assertEquals(1, parsed.size)
        assertEquals("India wins thriller match today", parsed[0].title)
        assertEquals("Sports Desk", parsed[0].source)
        assertTrue(parsed[0].snippet.contains("chased 280"))

        val hugeResult = com.example.ai.LiveGoogleSearchResult(
            query = "live cricket score",
            summaryText = "X".repeat(8000),
            sources = listOf("Source A", "Source B"),
            succeeded = true,
            groundedViaWeb = true
        )
        val payload = hugeResult.toToolPayloadText(maxChars = 2400)
        assertTrue("Tool payload must remain compact for fast Groq synthesis", payload.length < 2700)
        assertTrue(payload.contains("VERIFIED LIVE SOURCES:"))
    }

    @Test
    fun bandButtonRouter_tones_andDynamicVoiceUpdates_workAccurately() {
        // 1. Tap Router: 1-tap, 2-tap, 3-tap (immediate flush on 3rd tap), and hardware bounce debounce (<65ms)
        var single = 0
        var dbl = 0
        var triple = 0
        var scheduled: (() -> Unit)? = null
        val router = com.example.band.BandButtonTapRouter(
            tapWindowMs = 480L,
            bounceDebounceMs = 65L,
            scheduleFlush = { _, action -> scheduled = action },
            cancelPendingFlush = { scheduled = null },
            onSingleTap = { single++ },
            onDoubleTap = { dbl++ },
            onTripleTap = { triple++ }
        )

        // Hardware bounce ignored
        router.registerTap(nowMs = 1000L)
        router.registerTap(nowMs = 1020L)
        scheduled?.invoke()
        assertEquals(1, single)
        assertEquals(0, dbl)
        assertEquals(0, triple)

        // Double tap -> Emergency SOS
        router.reset()
        router.registerTap(nowMs = 2000L)
        router.registerTap(nowMs = 2180L)
        scheduled?.invoke()
        assertEquals(1, single)
        assertEquals(1, dbl)
        assertEquals(0, triple)

        // Triple tap -> Offline battery/time status (fires immediately on 3rd tap)
        router.reset()
        router.registerTap(nowMs = 3000L)
        router.registerTap(nowMs = 3160L)
        router.registerTap(nowMs = 3320L)
        assertEquals(1, triple)
        assertEquals(null, scheduled)

        // 2. Synthesized Bluetooth cue tones produce valid non-empty even-byte 16-bit PCM
        for (tone in com.example.band.BandCueTone.values()) {
            val pcm = com.example.band.TapMindBandAudioEngine.generateTonePcm16(tone, sampleRate = 24000)
            assertTrue("Tone $tone must be non-empty", pcm.size > 1000)
            assertEquals("Tone $tone must be 16-bit aligned", 0, pcm.size % 2)
        }

        // 3. Dynamic zero-hardcode Task Step Voice Builder works for ANY app label & avoids duplicate spam
        val startLine = com.example.band.DynamicTaskStepVoiceBuilder.buildStartAnnouncement("मौसम चेक करो")
        assertTrue(startLine.contains("काम शुरू"))
        assertTrue(startLine.contains("मौसम चेक करो"))

        val openAnyApp = com.example.band.DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
            action = com.example.ai.AgentActionType.OPEN_APP,
            afterAppDisplayLabel = "MyCustomPlayer",
            beforePackage = "com.example",
            afterPackage = "com.custom.player",
            targetElementLabel = null,
            typedText = null,
            isSearchSubmit = false
        )
        assertEquals("MyCustomPlayer खुल चुका है।", openAnyApp)

        val duplicateSuppressed = com.example.band.DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
            action = com.example.ai.AgentActionType.OPEN_APP,
            afterAppDisplayLabel = "MyCustomPlayer",
            beforePackage = "com.example",
            afterPackage = "com.custom.player",
            targetElementLabel = null,
            typedText = null,
            isSearchSubmit = false,
            lastSpokenStepLine = openAnyApp
        )
        assertEquals(null, duplicateSuppressed)

        val searchLine = com.example.band.DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
            action = com.example.ai.AgentActionType.TYPE,
            afterAppDisplayLabel = "Browser",
            beforePackage = "com.browser",
            afterPackage = "com.browser",
            targetElementLabel = "Search box",
            typedText = "Delhi weather",
            isSearchSubmit = true
        )
        assertEquals("Delhi weather सर्च हो रहा है।", searchLine)

        val clickLine = com.example.band.DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
            action = com.example.ai.AgentActionType.CLICK,
            afterAppDisplayLabel = "Browser",
            beforePackage = "com.browser",
            afterPackage = "com.browser",
            targetElementLabel = "Play",
            typedText = null,
            isSearchSubmit = false
        )
        assertEquals("Play पर क्लिक किया।", clickLine)

        val doneLine = com.example.band.DynamicTaskStepVoiceBuilder.buildFinalDoneAnnouncement(
            rawGoal = "गाना चलाओ",
            verificationEvidence = "Song playing",
            fallbackHindi = ""
        )
        assertTrue(doneLine.contains("गाना चलाओ"))
        assertTrue(doneLine.contains("आप देख सकते हैं"))
    }
}
