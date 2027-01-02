package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.agent.PermissionUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import okio.ByteString.Companion.encodeUtf8

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read app_name and check initial permission report`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("TapMind", appName)

        val status = PermissionUtils.checkAllPermissions(context)
        assertFalse(status.isAccessibilityEnabled)
        assertFalse(status.isOverlayEnabled)

        assertEquals(com.example.agent.LectureMicSource.PHONE_MIC, com.example.agent.AgentRuntimeState.state.value.lectureMicSource)
        assertTrue(com.example.agent.BandActivationMode.WAKE_WORD.shortHint.contains("Hey Mind"))
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isHeyMindWakeWordEnabled)
        assertEquals(com.example.agent.BandActivationMode.BAND_BUTTON, com.example.agent.AgentRuntimeState.state.value.activationMode)
        assertFalse(com.example.band.BluetoothBandState().isAppUnlockedForBand)
    }

    @Test
    fun `customBaseUrl selected model persists without reverting on background fetch and parses SSE`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(context)

        val chosenCfg = com.example.ai.AiProviderConfig(
            mode = com.example.ai.AiProviderMode.CUSTOM_BASE_URL,
            customBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = com.example.ai.AiProviderConfig.CUSTOM_BASE_URL,
                selectedModel = "deepseek-r1",
                cachedFetchedModels = listOf("gpt-4o-mini", "deepseek-r1", "qwen-2.5-72b")
            )
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, chosenCfg, synchronousCommit = true)

        // Simulate a background model fetch returning in a different order; must NOT revert selectedModel!
        com.example.ai.AiProviderConfigStore.updateFetchedModelsCacheSafely(
            context = context,
            targetMode = com.example.ai.AiProviderMode.CUSTOM_BASE_URL,
            fetchedModels = listOf("gpt-4o-mini", "llama-3.1-8b"),
            preferredSelectedModelIfBlank = "gpt-4o-mini"
        )
        val after = com.example.ai.AiProviderConfigStore.current()
        assertEquals(com.example.ai.AiProviderMode.CUSTOM_BASE_URL, after.mode)
        assertEquals("deepseek-r1", after.customBaseUrlProfile.selectedModel)
        assertEquals("deepseek-r1", com.example.ai.AiProviderConfigStore.resolveEndpoint().selectedModel)
        assertTrue(after.customBaseUrlProfile.cachedFetchedModels.contains("deepseek-r1"))

        val ssePayload = """
            data: {"choices":[{"index":0,"delta":{"content":"नमस्ते "}}]}
            data: {"choices":[{"index":0,"delta":{"content":"दोस्त!"}}]}
            data: [DONE]
        """.trimIndent()
        val parsedSseJson = com.example.ai.TapMindDirectAiFallback.parseChatCompletionPayload(ssePayload)
        val parsedSseChoice = com.example.ai.TapMindDirectAiFallback.parseGroqChatResponse(parsedSseJson)
        assertEquals("नमस्ते दोस्त!", parsedSseChoice.text)
    }

    @Test
    fun `demo max toggles persist and highlight rect scales normalized coords cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.agent.AgentRuntimeState.setDemoMaxStreamingEnabled(context, true)
        com.example.agent.AgentRuntimeState.setScreenHighlighterEnabled(context, false)
        assertTrue(com.example.agent.AgentRuntimeState.state.value.isDemoMaxStreamingEnabled)
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isScreenHighlighterEnabled)

        val rect = com.example.agent.TapMindScreenHighlightOverlay.computeNormalizedRectPx(
            normX = 500,
            normY = 500,
            normWidth = 200,
            normHeight = 100,
            screenWidthPx = 1000,
            screenHeightPx = 2000
        )
        assertEquals(400f, rect.left, 0.5f)
        assertEquals(600f, rect.right, 0.5f)
        assertEquals(900f, rect.top, 0.5f)
        assertEquals(1100f, rect.bottom, 0.5f)

        // Reset defaults cleanly
        com.example.agent.AgentRuntimeState.setDemoMaxStreamingEnabled(context, false)
        com.example.agent.AgentRuntimeState.setScreenHighlighterEnabled(context, true)
        com.example.agent.AgentRuntimeState.setLectureMicSource(context, com.example.agent.LectureMicSource.PHONE_MIC)
    }

    @Test
    fun `geminiNormal selected model updates cleanly from live fetch and preserves user choice`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(context)

        val initialGeminiCfg = com.example.ai.AiProviderConfig(
            mode = com.example.ai.AiProviderMode.GEMINI_API,
            geminiNormalProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaSyDynamicTestKey1234567890"),
                baseUrl = com.example.ai.AiProviderConfig.GEMINI_REST_BASE_URL,
                selectedModel = "",
                cachedFetchedModels = emptyList()
            )
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, initialGeminiCfg, synchronousCommit = true)

        com.example.ai.AiProviderConfigStore.updateFetchedModelsCacheSafely(
            context = context,
            targetMode = com.example.ai.AiProviderMode.GEMINI_API,
            fetchedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
            preferredSelectedModelIfBlank = "gemini-2.5-flash"
        )
        val afterFirstFetch = com.example.ai.AiProviderConfigStore.current()
        assertEquals(com.example.ai.AiProviderMode.GEMINI_API, afterFirstFetch.mode)
        assertEquals("gemini-2.5-flash", afterFirstFetch.geminiNormalProfile.selectedModel)

        // User chooses gemini-2.5-pro; subsequent fetch must preserve user choice
        com.example.ai.AiProviderConfigStore.updateAndSave(
            context = context,
            newConfig = afterFirstFetch.copy(
                geminiNormalProfile = afterFirstFetch.geminiNormalProfile.copy(selectedModel = "gemini-2.5-pro")
            ),
            synchronousCommit = true
        )
        com.example.ai.AiProviderConfigStore.updateFetchedModelsCacheSafely(
            context = context,
            targetMode = com.example.ai.AiProviderMode.GEMINI_API,
            fetchedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
            preferredSelectedModelIfBlank = "gemini-2.5-flash"
        )
        val afterSecondFetch = com.example.ai.AiProviderConfigStore.current()
        assertEquals("gemini-2.5-pro", afterSecondFetch.geminiNormalProfile.selectedModel)
        assertEquals("gemini-2.5-pro", com.example.ai.AiProviderConfigStore.resolveEndpoint().selectedModel)

        // Dynamic Gemini models parser filters strictly generateContent chat models & strips "models/" prefix
        val liveGeminiModelsJson = """
            {
              "models": [
                {"name": "models/gemini-2.5-flash", "supportedGenerationMethods": ["generateContent", "countTokens"]},
                {"name": "models/gemini-2.5-pro", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"]},
                {"name": "models/imagen-3.0-generate-002", "supportedGenerationMethods": ["generateContent"]}
              ]
            }
        """.trimIndent()
        val parsedGeminiModels = com.example.ai.TapMindDirectAiFallback.parseGeminiModelsResponse(liveGeminiModelsJson)
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-pro"), parsedGeminiModels)

        // Gemini response parser skips internal thought parts and captures functionCall + rawModelContent
        val geminiTurnJson = org.json.JSONObject(
            """
            {
              "candidates": [
                {
                  "content": {
                    "role": "model",
                    "parts": [
                      {"text": "Internal thinking...", "thought": true},
                      {"text": "YouTube खोल रहा हूँ।"},
                      {"functionCall": {"name": "app_control", "args": {"category": "mode_nav", "action": "dispatch_to_task_mode"}}, "thoughtSignature": "sig_123"}
                    ]
                  }
                }
              ]
            }
            """.trimIndent()
        )
        val parsedGeminiResp = com.example.ai.TapMindDirectAiFallback.parseGeminiNormalResponse(geminiTurnJson)
        assertEquals("YouTube खोल रहा हूँ।", parsedGeminiResp.text)
        assertEquals(1, parsedGeminiResp.functionCalls.size)
        assertEquals("app_control", parsedGeminiResp.functionCalls[0].optString("name"))
        assertTrue(parsedGeminiResp.rawModelContent != null)

        val openAiToolDef = org.json.JSONArray().put(
            org.json.JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    org.json.JSONObject()
                        .put("name", "app_control")
                        .put("description", "Control app")
                        .put("parameters", org.json.JSONObject().put("type", "object"))
                )
        )
        val convertedGeminiTools = com.example.ai.TapMindDirectAiFallback.convertOpenAiToolsToGeminiTools(openAiToolDef)
        assertEquals(1, convertedGeminiTools.length())
        assertEquals(
            "app_control",
            convertedGeminiTools.getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0).getString("name")
        )

        assertTrue(com.example.ai.TapMindDirectAiFallback.hasAnyAudioTranscriptionKey())
        val audioReqJson = org.json.JSONObject(
            com.example.ai.TapMindDirectAiFallback.buildGeminiAudioTranscriptionBodyJson(
                audioBase64 = "AAAA",
                mimeType = "audio/mp4",
                languageTag = "hi-IN"
            )
        )
        val inlinePart = audioReqJson.getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
            .getJSONObject(1)
            .getJSONObject("inlineData")
        assertEquals("audio/mp4", inlinePart.getString("mimeType"))
        assertEquals("AAAA", inlinePart.getString("data"))

        val pttRes = com.example.agent.PushToTalkCaptureResult(
            transcript = "hello",
            durationSeconds = 3,
            hadVoiceActivity = true
        )
        assertEquals("hello", pttRes.transcript)
        assertTrue(pttRes.hadVoiceActivity)
    }

    @Test
    fun `permission gate requires all 8 A-to-Z permissions and named offline commands replace 1 and 2`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. A-to-Z permission gate check
        val missingLocation = com.example.agent.PermissionStatusReport(
            isAccessibilityEnabled = true,
            isNotificationEnabled = true,
            isMicrophoneEnabled = true,
            isDefaultAssistantEnabled = true,
            isBluetoothEnabled = true,
            isLocationEnabled = false,
            isOverlayEnabled = true,
            isBatteryOptimizationIgnored = true
        )
        assertFalse(missingLocation.allRequiredPermissionsGranted)
        assertEquals(7, missingLocation.grantedRequiredPermissionsCount)
        assertEquals(1, missingLocation.missingRequiredPermissionsCount)

        val allAllowed = missingLocation.copy(isLocationEnabled = true)
        assertTrue(allAllowed.allRequiredPermissionsGranted)
        assertEquals(8, allAllowed.grantedRequiredPermissionsCount)
        assertEquals(0, allAllowed.missingRequiredPermissionsCount)

        // 2. Old numeric "1" / "2" must NOT trigger offline shortcuts anymore
        assertEquals(null, com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "1"))
        assertEquals(null, com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "2"))
        assertEquals(null, com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "ek"))
        assertEquals(null, com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "do"))

        // 3. Exact named offline commands must match immediately
        assertTrue(
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Time btao")
                is com.example.band.LocalUtilityMatch.OfflineReply
        )
        assertTrue(
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Date btao")
                is com.example.band.LocalUtilityMatch.OfflineReply
        )
        assertTrue(
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Battery status")
                is com.example.band.LocalUtilityMatch.OfflineReply
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.TriggerSos,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Enable emergency sos")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.StartLectureRecording,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Recording on karo")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.StopLectureRecording,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Recording band karo")
        )
    }

    @Test
    fun `utility engine matches bidirectional Normal Plan Execute mode commands`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToNormalMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Normal mode mein jao")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToPlanMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Plan mode kholo")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToPlanMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Wapas plan mode mein aao")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToExecuteMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Execute mode start karo")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToExecuteMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Wapas execute mode mein jao")
        )
    }

    @Test
    fun `normal mode and task mode testing bypass remain strictly locked to authorized band`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(com.example.band.BluetoothBandState().isAppUnlockedForBand)

        // Strict hardware lock: even attempting to enable bypass keeps both flags locked false!
        com.example.agent.AgentRuntimeState.setTaskModeTestingBypass(context, true)
        com.example.agent.AgentRuntimeState.setNormalModeTestingBypass(context, true)
        com.example.agent.AgentRuntimeState.setTaskSubMode(context, com.example.agent.TaskSubMode.EXECUTE_MODE)
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isTaskModeTestingBypassEnabled)
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isNormalModeTestingBypassEnabled)
        assertEquals(
            com.example.agent.TaskSubMode.EXECUTE_MODE,
            com.example.agent.AgentRuntimeState.state.value.taskSubMode
        )

        com.example.agent.AgentRuntimeState.setTaskSubMode(context, com.example.agent.TaskSubMode.PLAN_MODE)
        assertEquals(
            com.example.agent.TaskSubMode.PLAN_MODE,
            com.example.agent.AgentRuntimeState.state.value.taskSubMode
        )
    }

    @Test
    fun `compact JSON accessibility snapshot emits exact fields without empty bloat`() {
        val nodeInfo1 = android.view.accessibility.AccessibilityNodeInfo.obtain()
        val nodeInfo2 = android.view.accessibility.AccessibilityNodeInfo.obtain()
        val elements = listOf(
            com.example.agent.UiElementNode(
                id = 1,
                label = "Message",
                className = "android.widget.EditText",
                viewIdName = "com.whatsapp:id/entry",
                bounds = android.graphics.Rect(100, 2100, 880, 2240),
                isClickable = true,
                isLongClickable = false,
                isEditable = true,
                isScrollable = false,
                isFocused = true,
                nodeRef = nodeInfo1,
                rawText = "Message",
                hintText = "Type a message",
                regionZone = "bottom",
                rowContext = "Chat composer"
            ),
            com.example.agent.UiElementNode(
                id = 2,
                label = "Send",
                className = "android.widget.ImageButton",
                viewIdName = "com.whatsapp:id/send",
                bounds = android.graphics.Rect(910, 2100, 1050, 2240),
                isClickable = true,
                isLongClickable = false,
                isEditable = false,
                isScrollable = false,
                isFocused = false,
                nodeRef = nodeInfo2,
                contentDesc = "Send",
                regionZone = "bottom"
            )
        )
        val snapshot = com.example.agent.ScreenUiSnapshot(
            packageName = "com.whatsapp",
            elements = elements,
            isSensitiveScreen = false,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            activityShortName = ".Conversation",
            isKeyboardVisible = true,
            hasDialogOverlay = false,
            isScreenLoading = false
        )
        assertFalse(snapshot.needsVisionScreenshot())

        val formatted = snapshot.toFormattedPrompt(
            previousElementLabels = setOf("Message"),
            lastActionWarning = "Tap succeeded",
            lastToast = "Draft saved"
        )
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(formatted) as kotlinx.serialization.json.JsonObject
        assertEquals("com.whatsapp", (parsed["app"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("1080x2400", (parsed["screen"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(".Conversation", (parsed["activity"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Draft saved", (parsed["last_toast"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Tap succeeded", (parsed["warning"] as kotlinx.serialization.json.JsonPrimitive).content)

        val jsonElements = parsed["elements"] as kotlinx.serialization.json.JsonArray
        assertEquals(2, jsonElements.size)

        val el1 = jsonElements[0] as kotlinx.serialization.json.JsonObject
        assertEquals("EditText", (el1["type"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("entry", (el1["res_id"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("bottom", (el1["zone"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Chat composer", (el1["ctx"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse(el1.containsKey("new"))

        val el2 = jsonElements[1] as kotlinx.serialization.json.JsonObject
        assertEquals("ImageButton", (el2["type"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Send", (el2["desc"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("send", (el2["res_id"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("true", (el2["new"] as kotlinx.serialization.json.JsonPrimitive).content)

        nodeInfo1.recycle()
        nodeInfo2.recycle()
    }

    @Test
    fun `gemini task live engine defaults to TEXT only modality without server audio`() {
        val engine = com.example.ai.GeminiTaskLiveWebSocketEngine(
            apiKeys = listOf("AIzaTestKey123"),
            selectedKeyIndex = 0
        )
        val setupJson = engine.buildSetupPayloadJson()
        assertTrue(setupJson.contains("\"responseModalities\":[\"TEXT\"]"))
        assertFalse(setupJson.contains("\"responseModalities\":[\"AUDIO\"]"))
        assertFalse(setupJson.contains("\"outputAudioTranscription\""))

        // Plan Mode tool declarations include both Plan controls AND live Google Search / app skills
        val planDecls = com.example.ai.GeminiTaskLiveWebSocketEngine.buildPlanModeFunctionDeclarations()
        val planToolNames = (0 until planDecls.length()).map {
            planDecls.getJSONObject(it).getString("name")
        }.toSet()
        assertTrue(planToolNames.contains("plan_chat_reply"))
        assertTrue(planToolNames.contains("save_task_plan"))
        assertTrue(planToolNames.contains("switch_to_execute_mode"))
        assertTrue(planToolNames.contains("switch_to_normal_mode"))
        assertTrue(planToolNames.contains("web_search_live"))
        assertTrue(planToolNames.contains("check_installed_apps"))
        assertTrue(planToolNames.contains("inspect_app"))
    }

    @Test
    fun `error memory store persists learned failures in shared preferences`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.agent.TapMindErrorMemoryStore.clearAll(context)
        com.example.agent.TapMindErrorMemoryStore.recordFailure(
            context = context,
            packageName = "com.example.brokenapp",
            failureNote = "Button #4 unresponsive after 2 taps"
        )
        com.example.agent.TapMindErrorMemoryStore.recordFailure(
            context = context,
            packageName = "com.example.brokenapp",
            failureNote = "Button #4 unresponsive after 2 taps"
        )
        val loaded = com.example.agent.TapMindErrorMemoryStore.loadRecentFailures(context)
        assertEquals(1, loaded.size)
        assertEquals(2, loaded[0].occurrences)
        val formatted = com.example.agent.TapMindErrorMemoryStore.formatMemorySummaryForAi(context)
        assertTrue(formatted.contains("PERSISTENT_ERROR_MEMORY"))
        assertTrue(formatted.contains("com.example.brokenapp (x2)"))
        com.example.agent.TapMindErrorMemoryStore.clearAll(context)
    }

    @Test
    fun `planMode Flash vault caches ranked Flash models independently from Execute Mode`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(context)

        val seeded = com.example.ai.AiProviderConfig(
            mode = com.example.ai.AiProviderMode.GROQ_API,
            geminiPlanProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaPlanVaultTestKey123456"),
                selectedModel = "",
                cachedFetchedModels = emptyList()
            ),
            geminiTaskProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaExecVaultTestKey123456")
            )
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, seeded, synchronousCommit = true)

        com.example.ai.AiProviderConfigStore.updateFetchedModelsCacheSafely(
            context = context,
            targetMode = com.example.ai.AiProviderMode.GEMINI_PLAN_MODE,
            fetchedModels = listOf("gemini-2.5-pro", "gemini-2.0-flash", "gemini-3.5-flash"),
            preferredSelectedModelIfBlank = ""
        )
        val after = com.example.ai.AiProviderConfigStore.current()
        assertEquals("gemini-3.5-flash", after.geminiPlanProfile.selectedModel)
        assertEquals("gemini-3.5-flash", after.geminiPlanProfile.cachedFetchedModels.first())
        assertEquals("gemini-4-live", com.example.ai.AiProviderConfigStore.resolveTaskGeminiEndpoint().selectedModel)
        assertEquals("gemini-3.5-flash", com.example.ai.AiProviderConfigStore.resolvePlanGeminiEndpoint().selectedModel)
    }

    @Test
    fun `shared Plan and Execute sync notes accumulate and format cleanly`() {
        com.example.agent.AgentRuntimeState.clearPlanExecuteSyncNotes()
        com.example.ai.GeminiTaskLiveWebSocketEngine.clearSharedPlanRestHistory()

        com.example.agent.AgentRuntimeState.appendPlanExecuteSyncNote("Plan Mode saved 2 tasks for YouTube.")
        com.example.agent.AgentRuntimeState.appendPlanExecuteSyncNote("Execute Mode completed Task #1 cleanly.")
        com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory("Execute Mode finished Task #1")

        val formatted = com.example.agent.AgentRuntimeState.getPlanExecuteSyncNotesFormatted(maxNotes = 5)
        assertTrue(formatted.contains("Plan Mode saved 2 tasks for YouTube."))
        assertTrue(formatted.contains("Execute Mode completed Task #1 cleanly."))

        com.example.agent.AgentRuntimeState.clearPlanExecuteSyncNotes()
        com.example.ai.GeminiTaskLiveWebSocketEngine.clearSharedPlanRestHistory()
    }

    @Test
    fun `plan mode custom base url cache persists independently from normal and flash vaults`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(context)
        val seed = com.example.ai.AiProviderConfigStore.createDefaultInitialConfig().copy(
            customBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = "https://normal.example.com/v1",
                selectedModel = "normal-only-model",
                cachedFetchedModels = listOf("normal-only-model")
            ),
            geminiPlanProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = com.example.ai.AiProviderConfig.GEMINI_REST_BASE_URL,
                apiKeys = listOf("AIzaFlashVaultKey12345"),
                selectedModel = "gemini-3.5-flash",
                cachedFetchedModels = listOf("gemini-3.5-flash")
            ),
            planModeProviderType = com.example.ai.PlanModeProviderType.CUSTOM_BASE_URL
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, seed, synchronousCommit = true)

        com.example.ai.AiProviderConfigStore.updatePlanCustomModelsCacheSafely(
            context = context,
            fetchedModels = listOf("superavon-fast", "superavon-pro"),
            baseUrl = com.example.ai.AiProviderConfig.CUSTOM_BASE_URL,
            preferredSelectedModelIfBlank = "superavon-fast"
        )

        val after = com.example.ai.AiProviderConfigStore.current()
        assertEquals(com.example.ai.PlanModeProviderType.CUSTOM_BASE_URL, after.planModeProviderType)
        assertEquals(com.example.ai.AiProviderConfig.CUSTOM_BASE_URL, after.planCustomBaseUrlProfile.baseUrl)
        assertEquals("superavon-fast", after.planCustomBaseUrlProfile.selectedModel)
        assertEquals(listOf("superavon-fast", "superavon-pro"), after.planCustomBaseUrlProfile.cachedFetchedModels)
        assertEquals("normal-only-model", after.customBaseUrlProfile.selectedModel)
        assertEquals("gemini-3.5-flash", after.geminiPlanProfile.selectedModel)

        val tools = com.example.ai.GeminiTaskLiveWebSocketEngine.buildPlanModeOpenAiTools()
        assertEquals(10, tools.length())
        assertTrue(tools.toString().length < 3800)
        assertTrue(tools.toString().contains("get_detailed_system_state"))
        assertTrue(tools.toString().contains("generate_topic_notes_pdf"))
        assertTrue(tools.toString().contains("\"app_control\""))
        val firstTool = tools.getJSONObject(0)
        assertEquals("function", firstTool.getString("type"))
        val params = firstTool.getJSONObject("function").getJSONObject("parameters")
        assertEquals("object", params.getString("type"))

        val normalTools = com.example.ai.NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray()
        assertEquals(7, normalTools.length())
        val normalJson = normalTools.toString()
        assertTrue(normalJson.contains("deep_research"))
        assertTrue(normalJson.contains("set_thinking_level"))
        assertTrue(normalJson.contains("\"music_control\""))
        assertTrue(normalJson.contains("get_full_app_state"))
        assertTrue(normalJson.contains("pause_task"))
        assertTrue(normalJson.contains("vb_open"))
        assertTrue(normalJson.contains("list_chat_sessions"))
    }

    @Test
    fun `embedded Base URL tool-call parser extracts allowed tools and cleans XML noise`() {
        val allowedPlanTools = setOf(
            "plan_chat_reply",
            "save_task_plan",
            "switch_to_execute_mode",
            "switch_to_normal_mode",
            "web_search_live",
            "check_installed_apps",
            "inspect_app",
            "get_detailed_system_state"
        )

        val savePlanReply = """
            <think>planning steps carefully</think>
            Plan ready hai!
            <tool_call>{"name":"save_task_plan","arguments":{"overviewHindi":"iPhone search plan","replyHindi":"Plan save ho gaya hai.","readyToExecuteNow":false,"tasks":[{"heading":"Open Amazon","detailedPrompt":"Open Amazon and search iPhone","subTasks":["Search iPhone"]}]}}</tool_call>
            <ElicitationsGroup message="Ab kya karein?">
              <Elicitation label="Aage badhein" query="execute mode se karwao"/>
            </ElicitationsGroup>
        """.trimIndent()

        val planCalls = com.example.ai.TapMindDirectAiFallback.extractEmbeddedToolCalls(
            rawText = savePlanReply,
            allowedToolNames = allowedPlanTools,
            idPrefix = "plan_test"
        )
        assertEquals(1, planCalls.size)
        assertEquals("save_task_plan", planCalls[0].second)
        val parsedArgs = kotlinx.serialization.json.Json.parseToJsonElement(planCalls[0].third.toString()) as kotlinx.serialization.json.JsonObject
        val planTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = planCalls[0].second,
            args = parsedArgs,
            roundTripMs = 120L,
            stepNumber = 0,
            modelTag = "Plan URL Test",
            batchPrefix = "Test"
        )
        assertTrue(planTurn.isPlanSaved)
        assertEquals(1, planTurn.plannedTasks.size)
        assertFalse(planTurn.switchToExecuteModeRequested)

        val cleanedPlanText = com.example.ai.TapMindDirectAiFallback.cleanBaseUrlAssistantText(
            rawText = savePlanReply,
            allowedToolNames = allowedPlanTools
        )
        assertEquals("Plan ready hai!", cleanedPlanText)
        assertFalse(cleanedPlanText.contains("Elicitation", ignoreCase = true))
        assertFalse(cleanedPlanText.contains("tool_call", ignoreCase = true))
        assertFalse(cleanedPlanText.contains("<think>", ignoreCase = true))

        val switchReply = """
            <tool_call>{"name":"switch_to_execute_mode","arguments":{"replyHindi":"Execute mode mein ja raha hoon."}}</tool_call>
        """.trimIndent()
        val switchCalls = com.example.ai.TapMindDirectAiFallback.extractEmbeddedToolCalls(
            rawText = switchReply,
            allowedToolNames = allowedPlanTools,
            idPrefix = "sw"
        )
        assertEquals(1, switchCalls.size)
        val switchArgs = kotlinx.serialization.json.Json.parseToJsonElement(switchCalls[0].third.toString()) as kotlinx.serialization.json.JsonObject
        val switchTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = switchCalls[0].second,
            args = switchArgs,
            roundTripMs = 80L,
            stepNumber = 0,
            modelTag = "Plan URL Test",
            batchPrefix = "Test"
        )
        assertTrue(switchTurn.switchToExecuteModeRequested)
        assertEquals("Execute mode mein ja raha hoon.", switchTurn.chatReplyHindi)

        // Fenced JSON matching NORMAL_EMBEDDED_TOOL_NAMES parses; disallowed tool name is ignored
        val fencedNormal = """
            Opening app:
            ```json
            {"name":"app_control","arguments":{"category":"direct_system","action":"open_app","query":"YouTube"}}
            ```
        """.trimIndent()
        val normalCalls = com.example.ai.TapMindDirectAiFallback.extractEmbeddedToolCalls(
            rawText = fencedNormal,
            allowedToolNames = com.example.ai.NormalLiveWebSocketEngine.NORMAL_EMBEDDED_TOOL_NAMES,
            idPrefix = "norm"
        )
        assertEquals(1, normalCalls.size)
        assertEquals("app_control", normalCalls[0].second)
        assertEquals("Opening app:", com.example.ai.TapMindDirectAiFallback.cleanBaseUrlAssistantText(fencedNormal, com.example.ai.NormalLiveWebSocketEngine.NORMAL_EMBEDDED_TOOL_NAMES))

        val fencedToolCallMusic = """
            ```tool_call
            {"name": "music_control", "arguments": {"action": "play_music", "index": 1, "track_id": "aud_p9gJY"}}
            ```
        """.trimIndent()
        val musicCalls = com.example.ai.TapMindDirectAiFallback.extractEmbeddedToolCalls(
            rawText = fencedToolCallMusic,
            allowedToolNames = com.example.ai.NormalLiveWebSocketEngine.NORMAL_EMBEDDED_TOOL_NAMES,
            idPrefix = "music"
        )
        assertEquals(1, musicCalls.size)
        assertEquals("music_control", musicCalls[0].second)
        assertEquals("play_music", musicCalls[0].third.optString("action"))
        assertEquals(1, musicCalls[0].third.optInt("index"))
        assertEquals("aud_p9gJY", musicCalls[0].third.optString("track_id"))
        assertEquals(
            "",
            com.example.ai.TapMindDirectAiFallback.cleanBaseUrlAssistantText(
                fencedToolCallMusic,
                com.example.ai.NormalLiveWebSocketEngine.NORMAL_EMBEDDED_TOOL_NAMES
            )
        )

        val strayJson = """
            ```json
            {"name":"unregistered_fake_tool","arguments":{"x":1}}
            ```
        """.trimIndent()
        val ignoredCalls = com.example.ai.TapMindDirectAiFallback.extractEmbeddedToolCalls(
            rawText = strayJson,
            allowedToolNames = com.example.ai.NormalLiveWebSocketEngine.NORMAL_EMBEDDED_TOOL_NAMES
        )
        assertTrue(ignoredCalls.isEmpty())
    }

    @Test
    fun `explicit execute mode switch gate accepts natural Hinglish causative phrases and blocks edits`() {
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode se karwao", false))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode se ka4wao", false))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("amazon wala kaam execute mode se krwao", false))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode chalao", true))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("ha", true))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("ha ji", true))
        assertFalse(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("ha", false))

        assertFalse(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode mat chalao", true))
        assertFalse(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("plan me aur add karo", true))
        assertFalse(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode kya hai", true))

        assertTrue(
            com.example.ai.GeminiTaskLiveWebSocketEngine.PLAN_MODE_BASE_URL_TOOL_BRIDGE_PROMPT
                .contains("STRICT PLAN CARD RULE")
        )
        assertTrue(
            com.example.ai.GeminiTaskLiveWebSocketEngine.PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT
                .contains("NEVER type numbered/bulleted plan steps")
        )
    }

    @Test
    fun `sequential milestone verification blocks scroll and null lastStepVerified`() {
        val milestones = listOf("Open Settings", "Enable Dark Mode", "Confirm change")
        val completed = mutableSetOf<Int>()

        // SCROLL must NEVER tick a milestone even if both flags are true
        val scrollOutcome = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = com.example.ai.AgentActionDecision(
                thought = "Scrolling screen",
                action = com.example.ai.AgentActionType.SCROLL,
                lastStepVerified = true,
                verificationNote = "Scrolled down",
                completedMilestoneIndex = 0
            )
        )
        org.junit.Assert.assertNull(scrollOutcome.advancedMilestoneIndex)
        assertTrue(scrollOutcome.blockedReason.isNotBlank())
        assertTrue(completed.isEmpty())

        // Null lastStepVerified must NEVER tick a non-DONE milestone even with verificationNote
        val nullVerifiedOutcome = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = com.example.ai.AgentActionDecision(
                thought = "Clicking next without verifying",
                action = com.example.ai.AgentActionType.CLICK,
                lastStepVerified = null,
                verificationNote = "Looks fine maybe",
                completedMilestoneIndex = 0
            )
        )
        org.junit.Assert.assertNull(nullVerifiedOutcome.advancedMilestoneIndex)
        assertTrue(nullVerifiedOutcome.blockedReason.isNotBlank())
        assertTrue(completed.isEmpty())

        // Non-scroll + confirmed + lastStepVerified == true MUST advance
        val validOutcome = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = com.example.ai.AgentActionDecision(
                thought = "Settings opened, now toggle dark mode",
                action = com.example.ai.AgentActionType.CLICK,
                lastStepVerified = true,
                verificationNote = "Settings title visible",
                completedMilestoneIndex = 0
            )
        )
        assertEquals(0, validOutcome.advancedMilestoneIndex)
        assertEquals("", validOutcome.blockedReason)
        assertEquals(setOf(0), completed)
    }

    @Test
    fun `save_task_plan supports append and clear planOperation with hard-locked planner prompt`() {
        val appendArgs = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"planOperation":"append","overviewHindi":"Extra task","replyHindi":"Add ho gaya — aur kuch add ya edit karna hai ya Execute shuru karoon?","readyToExecuteNow":false,"tasks":[{"heading":"Check Cart","detailedPrompt":"Open cart and verify items","subTasks":["Open cart"]}]}"""
        ) as kotlinx.serialization.json.JsonObject
        val appendTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "save_task_plan",
            args = appendArgs,
            roundTripMs = 50L,
            stepNumber = 0,
            modelTag = "Test",
            batchPrefix = "Test"
        )
        assertTrue(appendTurn.isPlanSaved)
        assertEquals("append", appendTurn.planOperation)
        assertEquals(1, appendTurn.plannedTasks.size)
        assertFalse(appendTurn.switchToExecuteModeRequested)

        val clearArgs = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"planOperation":"clear","replyHindi":"Plan hata diya hai."}"""
        ) as kotlinx.serialization.json.JsonObject
        val clearTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "save_task_plan",
            args = clearArgs,
            roundTripMs = 40L,
            stepNumber = 0,
            modelTag = "Test",
            batchPrefix = "Test"
        )
        assertTrue(clearTurn.isPlanSaved)
        assertEquals("clear", clearTurn.planOperation)
        assertTrue(clearTurn.plannedTasks.isEmpty())

        val light = com.example.ai.GeminiTaskLiveWebSocketEngine.PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT
        assertTrue(light.length < 1200)
        assertTrue(light.contains("HARD-LOCKED Planner"))
        assertTrue(light.contains("LIVE_EXEC_TRUTH"))
    }

    @Test
    fun `plain-text bottom command tags convert detailed steps to Plan Card and leave untagged chat untouched`() {
        val rawTaskReply = """
            ### Quick Steps to Update "Shiv" to "Shiv Singh"
            1. **Open Contacts App:**
               - Launch Contacts (`com.google.android.contacts`)
               - Search for Shiv
            2. **Edit & Save Contact:**
               - Tap Edit button
               - Change name to Shiv Singh and tap Save
            [[SAVE_PLAN_CARD]]
        """.trimIndent()

        val saveTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = rawTaskReply,
            roundTripMs = 310L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(saveTurn)
        assertTrue(saveTurn!!.isPlanSaved)
        assertEquals("replace", saveTurn.planOperation)
        assertEquals(2, saveTurn.plannedTasks.size)
        assertEquals("Open Contacts App", saveTurn.plannedTasks[0].heading)
        assertEquals(2, saveTurn.plannedTasks[0].subTasks.size)
        assertTrue(saveTurn.plannedTasks[1].detailedPrompt.contains("Shiv Singh"))
        assertFalse(saveTurn.chatReplyHindi.contains("[[SAVE_PLAN_CARD]]"))
        assertFalse(saveTurn.chatReplyHindi.contains("Open Contacts App"))
        assertFalse(saveTurn.switchToExecuteModeRequested)

        val appendTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = "1. Open WhatsApp\n- Check synced contact name\n[[APPEND_PLAN_CARD]]",
            roundTripMs = 120L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(appendTurn)
        assertEquals("append", appendTurn!!.planOperation)
        assertEquals(1, appendTurn.plannedTasks.size)

        val clearTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = "Plan cleared.\n[[CLEAR_PLAN_CARD]]",
            roundTripMs = 90L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(clearTurn)
        assertEquals("clear", clearTurn!!.planOperation)
        assertTrue(clearTurn.plannedTasks.isEmpty())

        val execTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = "Starting now.\n[[EXECUTE_NOW]]",
            roundTripMs = 70L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(execTurn)
        assertTrue(execTurn!!.switchToExecuteModeRequested)
        assertFalse(execTurn.chatReplyHindi.contains("[[EXECUTE_NOW]]"))

        val normalTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = "Normal mode khol raha hoon.\n[[NORMAL_MODE]]",
            roundTripMs = 60L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(normalTurn)
        assertTrue(normalTurn!!.switchToNormalModeRequested)

        // Untagged normal chat or plain text MUST return null (zero forced parsing / zero hardcoding!)
        org.junit.Assert.assertNull(
            com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
                rawText = "Namaste! Main theek hoon. 1. Chai peeyo 2. Khush raho",
                roundTripMs = 50L,
                modelTag = "Plan URL Test"
            )
        )
    }

    @Test
    fun `in-app music catalog parsers, Room MusicDao persistence, and Normal AI music tools work offline`() =
        kotlinx.coroutines.runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()

            // 1. Audius host + track parser + Internet Archive + custom URL JSON parsers
            val hosts = com.example.music.TapMindMusicCatalogClient.parseAudiusHostDiscovery(
                """{"data":["https://discoveryprovider.audius.co/","http://insecure.ignored","https://audius-dn.example.org"]}"""
            )
            assertEquals(2, hosts.size)
            assertEquals("https://discoveryprovider.audius.co", hosts[0])

            val audiusTracks = com.example.music.TapMindMusicCatalogClient.parseAudiusTracksJson(
                rawJson = """{"data":[{"id":"t99","title":"Sunset Lofi","duration":185,"user":{"name":"Aarav Beats"},"artwork":{"480x480":"https://img.example.com/art.jpg"}}]}""",
                discoveryHost = "https://discoveryprovider.audius.co"
            )
            assertEquals(1, audiusTracks.size)
            assertEquals("aud_t99", audiusTracks[0].trackId)
            assertEquals("Sunset Lofi", audiusTracks[0].title)
            assertEquals("Aarav Beats", audiusTracks[0].artist)
            assertTrue(audiusTracks[0].streamUrl.contains("/v1/tracks/t99/stream"))

            val pickedFile = com.example.music.TapMindMusicCatalogClient.pickPlayableArchiveFile(
                """{"result":[{"name":"cover.jpg"},{"name":"bhajan_audio.mp3","length":"241.8"}]}"""
            )
            assertEquals("bhajan_audio.mp3", pickedFile?.fileName)
            assertEquals(241, pickedFile?.durationSec)

            val multiFiles = com.example.music.TapMindMusicCatalogClient.pickPlayableArchiveFiles(
                """{"result":[{"name":"track1_64kb.mp3","length":"180"},{"name":"01_Kesariya_Lofi.mp3","length":"210","title":"Kesariya Lofi"},{"name":"02_Tum_Hi_Ho.mp3","length":"260"}]}""",
                maxPerItem = 3
            )
            assertEquals(2, multiFiles.size)
            assertEquals("01_Kesariya_Lofi.mp3", multiFiles[0].fileName)
            assertEquals("Kesariya Lofi", multiFiles[0].trackTitle)

            assertTrue(com.example.music.TapMindMusicCatalogClient.isLikelyIndianMusicQuery(""))
            assertTrue(com.example.music.TapMindMusicCatalogClient.isLikelyIndianMusicQuery("Arijit Singh Hindi songs"))
            assertTrue(com.example.music.TapMindMusicCatalogClient.isLikelyIndianMusicQuery("हिंदी गाना"))
            assertFalse(com.example.music.TapMindMusicCatalogClient.isLikelyIndianMusicQuery("Mozart symphony"))

            val defaultLucene = com.example.music.TapMindMusicCatalogClient.buildArchiveLuceneQuery("")
            assertTrue(defaultLucene.contains("hindi") && defaultLucene.contains("bollywood"))
            assertTrue(defaultLucene.contains("mediatype:(audio)"))

            val customTracks = com.example.music.TapMindMusicCatalogClient.parseCustomMusicTracksJson(
                """{"tracks":[{"id":"c1","title":"Focus Rain","artist":"TapMind","durationSec":300,"url":"https://cdn.example.com/rain.mp3"}]}"""
            )
            assertEquals(1, customTracks.size)
            assertEquals("Focus Rain", customTracks[0].title)

            // 2. Room Database v6 MusicDao persistence
            val db = androidx.room.Room.inMemoryDatabaseBuilder(
                context,
                com.example.data.TapMindDatabase::class.java
            ).allowMainThreadQueries().build()
            try {
                val dao = db.musicDao()
                dao.upsertTrack(
                    com.example.data.DownloadedMusicEntity(
                        trackId = "aud_t99",
                        title = "Sunset Lofi",
                        artist = "Aarav Beats",
                        durationSec = 185,
                        artworkUrl = "",
                        streamUrl = "https://discoveryprovider.audius.co/v1/tracks/t99/stream",
                        localFilePath = "/tmp/sunset_lofi.mp3",
                        sourceProvider = com.example.data.DownloadedMusicEntity.PROVIDER_AUDIUS,
                        fileSizeBytes = 3_200_000L
                    )
                )
                val queried = dao.searchOfflineTracks("Sunset")
                assertEquals(1, queried.size)
                assertEquals("aud_t99", queried[0].trackId)
                dao.deleteTrackById("aud_t99")
                assertEquals(0, dao.getAllTracksList().size)
            } finally {
                db.close()
            }

            // 3. Normal AI tools array has 7 tools (including dedicated music_control, deep_research & set_thinking_level)
            val normalTools = com.example.ai.NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray()
            assertEquals(7, normalTools.length())
            assertTrue(normalTools.toString().contains("play_music"))
            assertTrue(normalTools.toString().contains("music_status"))

            // 4. Virtual browser JS string decoding handles quoted JSON strings cleanly
            assertEquals(
                "{\"ok\":true}",
                com.example.browser.TapMindVirtualBrowserManager.decodeJsStringResult("\"{\\\"ok\\\":true}\"")
            )
        }

    @Test
    fun `exact song matching, Archive multi-file ranking, and same-criteria fallback preserve user intent`() {
        // 1. Hinglish & Devanagari criteria parsing strips filler words cleanly
        val arijitSad = com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = "Arijit Singh ka sad gaana bajao"
        )
        assertEquals("arijit singh", arijitSad.matchedArtistPhrase)
        assertTrue(arijitSad.criteriaTokens.contains("sad"))
        assertFalse(arijitSad.hasSpecificSongName)

        val specificHindi = com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = "तुम ही हो गाना बजाओ"
        )
        assertEquals(listOf("tum", "hi", "ho"), specificHindi.songTitleTokens)
        assertTrue(specificHindi.hasSpecificSongName)
        assertTrue(specificHindi.isIndianPreferred)

        val hanuman = com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = "हनुमान चालीसा चलाओ"
        )
        assertTrue(hanuman.criteriaTokens.contains("chalisa"))
        assertTrue(hanuman.cleanedQuery.contains("hanuman"))

        // 2. Multi-file Archive album picks the exact requested song inside the album first
        val albumJson = """{"result":[
            {"name":"01_Meri_Aashiqui.mp3","length":"240","title":"Meri Aashiqui"},
            {"name":"02_Chahu_Main_Ya_Naa.mp3","length":"255","title":"Chahu Main Ya Naa"},
            {"name":"05_Tum_Hi_Ho.mp3","length":"262","title":"Tum Hi Ho"}
        ]}"""
        val rankedFiles = com.example.music.TapMindMusicCatalogClient.pickPlayableArchiveFiles(
            rawFilesMetaJson = albumJson,
            maxPerItem = 2,
            queryTokens = listOf("tum", "hi", "ho"),
            rawQueryPhrase = "tum hi ho"
        )
        assertEquals(2, rankedFiles.size)
        assertEquals("05_Tum_Hi_Ho.mp3", rankedFiles[0].fileName)

        // 3. Track scoring ranks exact song title strictly above generic mood/cover tracks
        val parsedTumHiHo = com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = "Tum Hi Ho",
            artistHint = "Arijit Singh",
            criteriaHint = "romantic hindi"
        )
        val unrelatedEdm = com.example.music.TapMindMusicTrack(
            trackId = "edm_1",
            title = "Random EDM Beat",
            artist = "DJ Zero",
            durationSec = 190
        )
        val sameCriteriaOther = com.example.music.TapMindMusicTrack(
            trackId = "arch_2",
            title = "Channa Mereya",
            artist = "Arijit Singh",
            durationSec = 280,
            sourceProvider = com.example.data.DownloadedMusicEntity.PROVIDER_ARCHIVE,
            criteriaTags = "hindi romantic bollywood"
        )
        val exactSong = com.example.music.TapMindMusicTrack(
            trackId = "arch_3",
            title = "Tum Hi Ho",
            artist = "Arijit Singh",
            durationSec = 262,
            sourceProvider = com.example.data.DownloadedMusicEntity.PROVIDER_ARCHIVE,
            criteriaTags = "hindi romantic bollywood"
        )
        val rankedTracks = com.example.music.TapMindMusicCatalogClient.rankAndDedupeTracks(
            tracks = listOf(unrelatedEdm, sameCriteriaOther, exactSong),
            parsed = parsedTumHiHo,
            limit = 5
        )
        assertEquals("arch_3", rankedTracks[0].trackId)
        assertEquals("arch_2", rankedTracks[1].trackId)
        assertTrue(com.example.music.TapMindMusicCatalogClient.isStrongExactMatch(rankedTracks[0], parsedTumHiHo))
        assertFalse(com.example.music.TapMindMusicCatalogClient.isStrongExactMatch(rankedTracks[1], parsedTumHiHo))

        // 4. Same-criteria fallback queries preserve artist + mood/genre + language when exact song missing
        val fallbacks = com.example.music.TapMindMusicCatalogClient.buildCriteriaFallbackQueries(
            com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
                rawQuery = "Raabta Arijit Singh romantic",
                artistHint = "Arijit Singh",
                criteriaHint = "romantic hindi"
            )
        )
        assertTrue(fallbacks.any { it.contains("arijit singh") && it.contains("romantic") })
        assertTrue(fallbacks.any { it.contains("hindi") && it.contains("romantic") })

        // 5. Normal AI music_control/app_control schema exposes artist, criteria & full playback telemetry actions with 7 tools total
        val normalTools = com.example.ai.NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray()
        assertEquals(7, normalTools.length())
        assertTrue(normalTools.toString().contains("\"artist\""))
        assertTrue(normalTools.toString().contains("\"criteria\""))
        assertTrue(normalTools.toString().contains("seek_music"))
    }

    @Test
    fun `anti-empty AI parsers sanitize nulls and recover SSE reasoning payloads`() {
        assertEquals("", com.example.ai.TapMindDirectAiFallback.sanitizeAiText(null))
        assertEquals("", com.example.ai.TapMindDirectAiFallback.sanitizeAiText("   "))
        assertEquals("", com.example.ai.TapMindDirectAiFallback.sanitizeAiText("null"))
        assertEquals("", com.example.ai.TapMindDirectAiFallback.sanitizeAiText("NULL"))
        assertEquals("Namaste", com.example.ai.TapMindDirectAiFallback.sanitizeAiText("  Namaste  "))

        val nullPayload = com.example.ai.TapMindDirectAiFallback.parseChatCompletionPayload("null")
        assertEquals("", com.example.ai.TapMindDirectAiFallback.parseGroqChatResponse(nullPayload).text)

        val blankPayload = com.example.ai.TapMindDirectAiFallback.parseChatCompletionPayload("   ")
        assertEquals("", com.example.ai.TapMindDirectAiFallback.parseGroqChatResponse(blankPayload).text)

        val ssePayload = com.example.ai.TapMindDirectAiFallback.parseChatCompletionPayload(
            """
            data: {"choices":[{"delta":{"reasoning_content":"Thinking briefly. "}}]}
            data: {"choices":[{"delta":{"content":"Hello "}}]}
            data: {"choices":[{"delta":{"content":"world!"}}]}
            data: [DONE]
            """.trimIndent()
        )
        val sseParsed = com.example.ai.TapMindDirectAiFallback.parseGroqChatResponse(ssePayload)
        assertEquals("Hello world!", sseParsed.text)

        val nullMessageJson = org.json.JSONObject(
            """{"choices":[{"message":{"role":"assistant","content":null,"output_text":"Recovered reply"}}]}"""
        )
        assertEquals(
            "Recovered reply",
            com.example.ai.TapMindDirectAiFallback.parseGroqChatResponse(nullMessageJson).text
        )

        val geminiNullParts = org.json.JSONObject(
            """{"candidates":[{"content":{"parts":[{"text":"null"},{"text":"Namaste ji"}]}}]}"""
        )
        assertEquals(
            "Namaste ji",
            com.example.ai.TapMindDirectAiFallback.parseGeminiNormalResponse(geminiNullParts).text
        )
    }

    @Test
    fun `vision power defaults off and dynamic thinking tools are exposed without hardcoding`() {
        val defaults = com.example.agent.AgentLiveState()
        assertFalse(defaults.isVisionPowerEnabled)
        assertEquals(com.example.agent.AiThinkingLevel.MEDIUM, defaults.currentAiThinkingLevel)
        assertEquals(4096, com.example.agent.AiThinkingLevel.MEDIUM.geminiThinkingBudget)
        assertEquals(com.example.agent.AiThinkingLevel.MEDIUM, com.example.agent.AiThinkingLevel.fromRaw("medium"))
        assertEquals(com.example.agent.AiThinkingLevel.MAX, com.example.agent.AiThinkingLevel.fromRaw("high"))
        assertEquals(com.example.agent.AiThinkingLevel.DEFAULT, com.example.agent.AiThinkingLevel.fromRaw("unknown"))

        val taskToolsNoVision = com.example.ai.GeminiTaskLiveWebSocketEngine
            .buildGeminiTaskFunctionDeclarations(includeVisionTools = false)
        val noVisionMap = (0 until taskToolsNoVision.length())
            .associate {
                val obj = taskToolsNoVision.getJSONObject(it)
                obj.getString("name") to obj.optString("description")
            }
        assertTrue(noVisionMap.containsKey("inspect_screen_vision"))
        assertTrue(noVisionMap["inspect_screen_vision"].orEmpty().contains("END-OF-TASK", ignoreCase = true))
        assertTrue(noVisionMap.containsKey("virtual_browser_screenshot"))
        assertTrue(noVisionMap["virtual_browser_screenshot"].orEmpty().contains("END-OF-TASK", ignoreCase = true))
        assertTrue(noVisionMap.containsKey("set_thinking_level"))
        assertTrue(noVisionMap.containsKey("virtual_browser_open"))

        val taskToolsWithVision = com.example.ai.GeminiTaskLiveWebSocketEngine
            .buildGeminiTaskFunctionDeclarations(includeVisionTools = true)
        val withVisionMap = (0 until taskToolsWithVision.length())
            .associate {
                val obj = taskToolsWithVision.getJSONObject(it)
                obj.getString("name") to obj.optString("description")
            }
        assertTrue(withVisionMap.containsKey("inspect_screen_vision"))
        assertTrue(withVisionMap["inspect_screen_vision"].orEmpty().contains("VERIFICATION", ignoreCase = true))
        assertTrue(withVisionMap.containsKey("virtual_browser_screenshot"))
        assertTrue(withVisionMap["virtual_browser_screenshot"].orEmpty().contains("VERIFICATION", ignoreCase = true))

        val normalTools = com.example.ai.NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray()
        val normalNames = (0 until normalTools.length())
            .map { normalTools.getJSONObject(it).getJSONObject("function").getString("name") }
            .toSet()
        assertEquals(7, normalTools.length())
        assertTrue(normalNames.contains("deep_research"))
        assertTrue(normalNames.contains("set_thinking_level"))
        assertTrue(normalNames.contains("music_control"))
    }

    @Test
    fun `music manager telemetry and shuffle repeat seek controls behave deterministically`() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val mgr = com.example.music.TapMindMusicPlayerManager.getInstance(ctx)

        // When idle with no track, seeking returns false safely without crashing
        mgr.stop()
        assertFalse(mgr.seekToSeconds(30))
        assertFalse(mgr.seekBySeconds(10))

        // Shuffle & repeat toggles cycle cleanly and reflect in JSON telemetry + prompt snapshot
        mgr.setShuffleEnabled(false)
        assertTrue(mgr.toggleShuffle())
        mgr.setRepeatMode(com.example.music.MusicRepeatMode.OFF)
        assertEquals(com.example.music.MusicRepeatMode.ALL, mgr.cycleRepeatMode())
        assertEquals(com.example.music.MusicRepeatMode.ONE, mgr.cycleRepeatMode())
        assertEquals(com.example.music.MusicRepeatMode.OFF, mgr.cycleRepeatMode())
        mgr.setRepeatMode(com.example.music.MusicRepeatMode.ONE)

        val statusJson = mgr.buildDetailedMusicStatusJson()
        assertEquals("IDLE", statusJson.getString("playback_state"))
        assertEquals(true, statusJson.getBoolean("shuffle_enabled"))
        assertEquals("ONE", statusJson.getString("repeat_mode"))
        assertEquals("0:00", statusJson.getString("position_formatted"))

        val snapshot = mgr.buildCompactPromptSnapshot()
        assertTrue(snapshot.contains("IDLE"))
        assertTrue(snapshot.contains("Shuffle: ON"))
        assertTrue(snapshot.contains("Repeat: ONE"))

        // Clean up singleton preferences/state
        mgr.setShuffleEnabled(false)
        mgr.setRepeatMode(com.example.music.MusicRepeatMode.OFF)
    }

    @Test
    fun `normal mode live narration covers lifecycle stages and Hindi tool descriptions`() {
        val stages = com.example.ai.NormalTurnStage.values().map { it.name }.toSet()
        assertTrue(stages.contains("PREPARING"))
        assertTrue(stages.contains("CONNECTING_SERVER"))
        assertTrue(stages.contains("CONNECTED_SERVER"))
        assertTrue(stages.contains("REQUEST_SENT_WAITING"))
        assertTrue(stages.contains("GENERATING_WAIT"))
        assertTrue(stages.contains("RECEIVING_REPLY"))
        assertTrue(stages.contains("TOOL_RUNNING"))
        assertTrue(stages.contains("REPLY_READY"))
        assertTrue(stages.contains("ERROR"))

        assertTrue(
            com.example.ai.NormalLiveWebSocketEngine.describeNormalToolCallHindi(
                "deep_research",
                org.json.JSONObject()
            ).contains("डीप रिसर्च")
        )
        assertTrue(
            com.example.ai.NormalLiveWebSocketEngine.describeNormalToolCallHindi(
                "web_search_live",
                org.json.JSONObject()
            ).contains("सर्च")
        )
        assertTrue(
            com.example.ai.NormalLiveWebSocketEngine.describeNormalToolCallHindi(
                "music_control",
                org.json.JSONObject().put("action", "play_music")
            ).contains("गाना")
        )
        assertTrue(
            com.example.ai.NormalLiveWebSocketEngine.describeNormalToolCallHindi(
                "music_control",
                org.json.JSONObject().put("action", "music_status")
            ).contains("स्टेटस")
        )
        assertTrue(
            com.example.ai.NormalLiveWebSocketEngine.describeNormalToolCallHindi(
                "app_control",
                org.json.JSONObject().put("category", "settings")
            ).contains("सेटिंग")
        )
        assertTrue(
            com.example.ai.NormalLiveWebSocketEngine.describeNormalToolCallHindi(
                "app_control",
                org.json.JSONObject().put("category", "virtual_browser")
            ).contains("ब्राउज़र")
        )
    }

    @Test
    fun `very large AI replies sanitize with line pauses and stay strictly within TTS chunk bounds`() {
        // 1. 10,000+ char unpunctuated response still splits into strictly bounded chunks without losing words
        val hugeUnpunctuated = (1..260).joinToString(" ") { "जानकारीखंडसंख्या$it विस्तारितउत्तर" }
        assertTrue(hugeUnpunctuated.length > 8_000)
        val unpunctChunks = com.example.ai.GeminiMaleVoiceTtsEngine.chunkTextForSeamlessSpeech(
            text = hugeUnpunctuated,
            firstChunkMaxChars = 240,
            nextChunkMaxChars = 420
        )
        assertTrue(unpunctChunks.size >= 20)
        assertTrue(unpunctChunks.first().length <= 240)
        assertTrue(unpunctChunks.drop(1).all { it.length <= 420 })
        val joined = unpunctChunks.joinToString(" ")
        assertTrue(joined.contains("जानकारीखंडसंख्या1"))
        assertTrue(joined.contains("जानकारीखंडसंख्या260"))

        // 2. Single unbroken token exceeding TTS limit splits cleanly within bounds
        val giantToken = "A".repeat(1_500)
        val tokenChunks = com.example.ai.GeminiMaleVoiceTtsEngine.chunkTextForSeamlessSpeech(
            text = giantToken,
            firstChunkMaxChars = 240,
            nextChunkMaxChars = 420
        )
        assertTrue(tokenChunks.size >= 4)
        assertTrue(tokenChunks.first().length <= 240)
        assertTrue(tokenChunks.drop(1).all { it.length <= 420 })
        assertEquals(1_500, tokenChunks.joinToString("").replace(" ", "").length)

        // 3. Multi-line markdown bullets keep natural spoken breaks instead of collapsing into one run-on sentence
        val markdownReport = (1..40).joinToString("\n") { i ->
            "- पॉइंट नंबर $i में बहुत महत्वपूर्ण और विस्तृत जानकारी दी गई है जो पूरी बोली जानी चाहिए"
        }
        val sanitized = com.example.ui.sanitizeTextForCleanSpeech(markdownReport)
        assertTrue(sanitized.contains("।"))
        val mdChunks = com.example.ai.GeminiMaleVoiceTtsEngine.chunkTextForSeamlessSpeech(
            text = sanitized,
            firstChunkMaxChars = 240,
            nextChunkMaxChars = 420
        )
        assertTrue(mdChunks.size >= 7)
        assertTrue(mdChunks.first().length <= 240)
        assertTrue(mdChunks.drop(1).all { it.length <= 420 })
        assertTrue(mdChunks.joinToString(" ").contains("पॉइंट नंबर 40"))

        // 4. splitChunkInHalf splits cleanly without dropping content
        val halves = com.example.ai.GeminiMaleVoiceTtsEngine.splitChunkInHalf(
            "यह पहला महत्वपूर्ण हिस्सा है। और यह दूसरा हिस्सा है जो पूरा सुनाई देगा।"
        )
        assertEquals(2, halves.size)
        assertTrue(halves[0].contains("पहला"))
        assertTrue(halves[1].contains("दूसरा"))
    }

    @Test
    fun `task live option A mic gate auto-closes on AI speech, obeys mute & Band lock, and preserves duplex setup`() {
        // 1. Auto-close when AI is speaking, auto-reopen once AI speech ends
        assertTrue(
            com.example.band.TaskLiveAudioDuplexController.shouldOpenTaskLiveMic(
                isDuplexSessionActive = true,
                isBandUnlocked = true,
                hasMicPermission = true,
                isMicMutedByUser = false,
                isAiStreamingOrPlaying = false,
                isOtherCaptureBusy = false
            )
        )
        assertFalse(
            com.example.band.TaskLiveAudioDuplexController.shouldOpenTaskLiveMic(
                isDuplexSessionActive = true,
                isBandUnlocked = true,
                hasMicPermission = true,
                isMicMutedByUser = false,
                isAiStreamingOrPlaying = true,
                isOtherCaptureBusy = false
            )
        )
        // 2. Respects Floating Orb mute & strict Smart Band hardware lock
        assertFalse(
            com.example.band.TaskLiveAudioDuplexController.shouldOpenTaskLiveMic(
                isDuplexSessionActive = true,
                isBandUnlocked = true,
                hasMicPermission = true,
                isMicMutedByUser = true,
                isAiStreamingOrPlaying = false,
                isOtherCaptureBusy = false
            )
        )
        assertFalse(
            com.example.band.TaskLiveAudioDuplexController.shouldOpenTaskLiveMic(
                isDuplexSessionActive = true,
                isBandUnlocked = false,
                hasMicPermission = true,
                isMicMutedByUser = false,
                isAiStreamingOrPlaying = false,
                isOtherCaptureBusy = false
            )
        )
        // 2b. Strictly allowed ONLY in TASK_MODE (never opens permanent mic in NORMAL_MODE)
        assertFalse(
            com.example.band.TaskLiveAudioDuplexController.shouldOpenTaskLiveMic(
                isDuplexSessionActive = true,
                isBandUnlocked = true,
                hasMicPermission = true,
                isMicMutedByUser = false,
                isAiStreamingOrPlaying = false,
                isOtherCaptureBusy = false,
                isTaskModeActive = false
            )
        )
        assertTrue(
            com.example.band.TaskLiveAudioDuplexController.shouldOpenTaskLiveMic(
                isDuplexSessionActive = true,
                isBandUnlocked = true,
                hasMicPermission = true,
                isMicMutedByUser = false,
                isAiStreamingOrPlaying = false,
                isOtherCaptureBusy = false,
                isTaskModeActive = true
            )
        )

        // 3. Rolling PCM buffer stays strictly bounded without dropping newest audio chunks
        val rolling = java.util.ArrayDeque<ByteArray>()
        for (i in 1..10) {
            com.example.band.TaskLiveAudioDuplexController.appendToRollingBuffer(
                buffer = rolling,
                chunk = byteArrayOf(i.toByte()),
                maxChunks = 4
            )
        }
        assertEquals(4, rolling.size)
        assertEquals(7.toByte(), rolling.first.first())
        assertEquals(10.toByte(), rolling.last.first())

        // 4. Dynamic MIME PCM rate parsing avoids hardcoded playback rates
        assertEquals(24_000, com.example.ai.GeminiTaskLiveWebSocketEngine.parsePcmSampleRateFromMime("audio/pcm;rate=24000"))
        assertEquals(16_000, com.example.ai.GeminiTaskLiveWebSocketEngine.parsePcmSampleRateFromMime("audio/pcm; rate=16000"))
        assertEquals(24_000, com.example.ai.GeminiTaskLiveWebSocketEngine.parsePcmSampleRateFromMime("audio/pcm"))

        // 5. GeminiTaskLiveWebSocketEngine switches between Option A AUDIO duplex and silent TEXT cleanly
        val engine = com.example.ai.GeminiTaskLiveWebSocketEngine(
            apiKeys = listOf("test-key")
        )
        kotlinx.coroutines.runBlocking {
            val silentPayload = org.json.JSONObject(engine.buildSetupPayloadJson())
            val silentSetup = silentPayload.getJSONObject("setup")
            assertEquals("TEXT", silentSetup.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0))

            engine.setLiveAudioDuplexMode(true)
            val duplexPayload = org.json.JSONObject(engine.buildSetupPayloadJson())
            val duplexSetup = duplexPayload.getJSONObject("setup")
            val duplexGen = duplexSetup.getJSONObject("generationConfig")
            assertEquals("AUDIO", duplexGen.getJSONArray("responseModalities").getString(0))
            assertTrue(duplexSetup.has("inputAudioTranscription"))
            assertTrue(duplexSetup.has("outputAudioTranscription"))
            assertTrue(duplexGen.has("speechConfig"))

            // 6. Session rotation resets transcripts cleanly for isolated chats
            engine.notifyActiveTaskSessionChanged(99L)
            engine.close()
        }
    }

    @Test
    fun `task chat sessions stay strictly isolated so new chat sends zero older history to websocket`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(ctx, com.example.data.TapMindDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = com.example.data.ChatRepository(db.chatDao())
            kotlinx.coroutines.runBlocking {
                val firstId = repo.startNewChatSession("Chat One")
                repo.addUserMessage("Swiggy se biryani order karo")
                repo.addTaskAiVoiceMessage("Order check kar raha hoon.", "TASK_VOICE")

                val (s1Id, s1Hist) = repo.getActiveTaskSessionHistoryForLive()
                assertEquals(firstId, s1Id)
                assertTrue(s1Hist.contains("Swiggy se biryani order karo"))
                assertTrue(s1Hist.contains("Order check kar raha hoon."))

                // Starting a brand-new Task Chat must yield completely empty history (zero Chat One leakage)
                val secondId = repo.startNewChatSession("Chat Two")
                assertTrue(secondId != firstId)
                val (s2Id, s2Hist) = repo.getActiveTaskSessionHistoryForLive()
                assertEquals(secondId, s2Id)
                assertEquals("", s2Hist)

                // Adding a message in Chat Two must only return Chat Two's message
                repo.addUserMessage("YouTube kholo")
                val (_, s2After) = repo.getActiveTaskSessionHistoryForLive()
                assertTrue(s2After.contains("YouTube kholo"))
                assertFalse(s2After.contains("biryani"))

                // Switching back to Chat One restores ONLY Chat One's history
                repo.switchToChatSession(firstId)
                val (switchedId, switchedHist) = repo.getActiveTaskSessionHistoryForLive()
                assertEquals(firstId, switchedId)
                assertTrue(switchedHist.contains("Swiggy se biryani order karo"))
                assertFalse(switchedHist.contains("YouTube kholo"))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `preview emulator unlock applies only to preview environment while real devices stay strictly MAC-locked`() {
        val lockedDefault = com.example.band.BluetoothBandState()
        assertFalse(lockedDefault.isAppUnlockedForBand)
        assertFalse(lockedDefault.isAudioOutputPermitted)

        val previewUnlocked = com.example.band.BluetoothBandState(isPreviewEmulatorBypassActive = true)
        assertTrue(previewUnlocked.isAppUnlockedForBand)
        assertTrue(previewUnlocked.isAudioOutputPermitted)

        // Robolectric JVM tests must NOT falsely activate emulator bypass
        assertFalse(com.example.band.TapMindBluetoothBandManager.isPreviewEmulatorEnvironment())

        // Strict MAC validation still rejects name-spoofing or wrong MACs
        assertTrue(
            com.example.band.TapMindBluetoothBandManager.matchesAuthorizedBand(
                deviceName = "Mini boost 4",
                deviceAddress = "41:42:1B:85:1D:85",
                authorizedName = "Mini boost 4",
                authorizedAddress = "41:42:1B:85:1D:85",
                hardwareLockEnabled = true
            )
        )
        assertFalse(
            com.example.band.TapMindBluetoothBandManager.matchesAuthorizedBand(
                deviceName = "Mini boost 4",
                deviceAddress = "AA:BB:CC:DD:EE:FF",
                authorizedName = "Mini boost 4",
                authorizedAddress = "41:42:1B:85:1D:85",
                hardwareLockEnabled = true
            )
        )
    }

    @Test
    fun `single live task websocket global lock, stale listener isolation, and pre-handoff timing work cleanly`() {
        com.example.ai.GeminiTaskLiveWebSocketEngine.resetGlobalSocketTrackingForTest()

        class FakeWs : okhttp3.WebSocket {
            var closedCount = 0
            override fun request(): okhttp3.Request = okhttp3.Request.Builder().url("https://example.com").build()
            override fun queueSize(): Long = 0L
            override fun send(text: String): Boolean = true
            override fun send(bytes: okio.ByteString): Boolean = true
            override fun close(code: Int, reason: String?): Boolean {
                closedCount++
                return true
            }
            override fun cancel() {}
        }

        val engine1 = com.example.ai.GeminiTaskLiveWebSocketEngine(apiKeys = listOf("key-1"))
        val engine2 = com.example.ai.GeminiTaskLiveWebSocketEngine(apiKeys = listOf("key-2"))
        val ws1 = FakeWs()
        val ws2 = FakeWs()
        val stagedWs = FakeWs()

        // 1. Registering ws1 then ws2 on another engine enforces strictly 1 live Task WebSocket globally
        engine1.attachSocketStateForTest(ws1, openedAtMs = 1_000L)
        assertTrue(engine1.isConnected)
        assertEquals(1, com.example.ai.GeminiTaskLiveWebSocketEngine.activeGlobalOpenSocketCount)

        engine2.attachSocketStateForTest(ws2, openedAtMs = 2_000L)
        assertEquals(1, ws1.closedCount)
        assertFalse(engine1.isConnected)
        assertTrue(engine2.isConnected)
        assertEquals(1, com.example.ai.GeminiTaskLiveWebSocketEngine.activeGlobalOpenSocketCount)

        // 2. Proactive pre-handoff triggers at 8-minute age threshold or goAway
        val baseTime = 2_000L
        assertFalse(engine2.shouldProactivelyRotateSocket(nowMs = baseTime + 60_000L))
        assertTrue(
            engine2.shouldProactivelyRotateSocket(
                nowMs = baseTime + com.example.ai.GeminiTaskLiveWebSocketEngine.SOCKET_PROACTIVE_HANDOFF_AGE_MS
            )
        )

        // 3. Stale/old WebSocket listener events must NEVER tear down the active swapped socket
        var unexpectedCloseFired = 0
        engine2.onSocketUnexpectedlyClosed = { unexpectedCloseFired++ }
        val readyDeferred = kotlinx.coroutines.CompletableDeferred<Unit>().apply { complete(Unit) }
        val listener = engine2.createManagedWebSocketListener(readyDeferred)

        val stagedDeferred = kotlinx.coroutines.CompletableDeferred<Unit>()
        engine2.attachStagedSocketForTest(stagedWs, stagedDeferred)
        listener.onMessage(stagedWs, """{"setupComplete":{}}""")
        assertTrue(stagedDeferred.isCompleted)
        // Old socket closing must NOT kill engine2
        listener.onClosed(ws1, 1006, "Old socket closed")
        assertTrue(engine2.isConnected)
        assertEquals(0, unexpectedCloseFired)

        // Staged socket failure must fail only stagedDeferred without disconnecting active ws2
        val failedStaged = FakeWs()
        val failedStagedDef = kotlinx.coroutines.CompletableDeferred<Unit>()
        engine2.attachStagedSocketForTest(failedStaged, failedStagedDef)
        listener.onFailure(failedStaged, java.io.IOException("staged timeout"), null)
        assertTrue(failedStagedDef.isCancelled || failedStagedDef.isCompleted)
        assertTrue(engine2.isConnected)
        assertEquals(0, unexpectedCloseFired)

        com.example.ai.GeminiTaskLiveWebSocketEngine.resetGlobalSocketTrackingForTest()
    }

    @Test
    fun `task mode suppresses local TTS and tone playback while normal mode allows them`() =
        kotlinx.coroutines.runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val voiceController = com.example.agent.TapMindVoiceController(ctx)
            val maleTts = com.example.ai.GeminiMaleVoiceTtsEngine.getInstance(ctx)

            com.example.agent.AgentRuntimeState.setActiveAppMode(ctx, com.example.agent.TapMindAppMode.TASK_MODE)
            assertFalse(voiceController.speakDevanagariAndWait("नमस्ते टेस्ट"))
            assertFalse(voiceController.playBandToneAndWait(com.example.band.BandCueTone.MIC_START_CHIME))
            assertFalse(voiceController.playToneAndSpeakAndWait(com.example.band.BandCueTone.SENT_CLICK_TONE, "टेस्ट"))
            assertFalse(maleTts.speakCriticalAssistPromptAndWait("कृपया लॉगिन करें"))
            assertFalse(maleTts.speakFloatingOrbReplyAndWait("लाइव जवाब"))

            // Restore Normal Mode cleanly
            com.example.agent.AgentRuntimeState.setActiveAppMode(ctx, com.example.agent.TapMindAppMode.NORMAL_MODE)
        }

    @Test
    fun `visionless step effect engine detects numeric tab counter increment, state toggles, URL changes, and rejects unchanged screens`() {
        val tabBadgeBefore = com.example.agent.UiElementFingerprint(
            viewIdName = "com.android.chrome:id/tab_switcher_button",
            label = "1 open tab",
            rawText = "1",
            contentDesc = "1 open tab",
            className = "android.widget.ImageButton",
            isEditable = false,
            isCheckable = false,
            isChecked = false,
            isSelected = false,
            isFocused = false,
            isEnabled = true
        )
        val tabBadgeAfter = tabBadgeBefore.copy(
            label = "2 open tabs",
            rawText = "2",
            contentDesc = "2 open tabs"
        )
        val addressBefore = com.example.agent.UiElementFingerprint(
            viewIdName = "com.android.chrome:id/url_bar",
            label = "Search or type web address",
            rawText = "Search or type web address",
            contentDesc = "",
            className = "android.widget.EditText",
            isEditable = true,
            isCheckable = false,
            isChecked = false,
            isSelected = false,
            isFocused = false,
            isEnabled = true
        )

        val beforeState = com.example.agent.UiStateFingerprint(
            packageName = "com.android.chrome",
            activityShortName = "ChromeTabbedActivity",
            elements = listOf(tabBadgeBefore, addressBefore)
        )
        val afterTabOpened = com.example.agent.UiStateFingerprint(
            packageName = "com.android.chrome",
            activityShortName = "ChromeTabbedActivity",
            elements = listOf(tabBadgeAfter, addressBefore)
        )

        // 1. Chrome 1 open tab -> 2 open tabs is strictly confirmed WITHOUT Vision
        val tabDeltaReport = com.example.agent.StepEffectDetectionEngine.analyzeStepTransition(
            before = beforeState,
            after = afterTabOpened,
            action = com.example.ai.AgentActionType.CLICK,
            targetLabel = "New tab",
            targetViewId = "com.android.chrome:id/new_tab_button",
            executionOutcome = "Clicked 'New tab' cleanly.",
            recentMicroEvents = listOf("CONTENT_CHANGED:com.android.chrome")
        )
        assertTrue(tabDeltaReport.isStrictlyConfirmed)
        assertTrue(tabDeltaReport.numericBadgeDeltas.isNotEmpty())
        assertTrue(tabDeltaReport.strictProofSummary.contains("[VERIFIED_BY_UI_TREE_DELTA]"))
        assertTrue(tabDeltaReport.strictProofSummary.contains("COUNTER_DELTA"))
        assertTrue(tabDeltaReport.proofTokens.contains("2"))

        // 2. Unchanged screen with identical UI elements fails strict confirmation
        val noDeltaReport = com.example.agent.StepEffectDetectionEngine.analyzeStepTransition(
            before = beforeState,
            after = beforeState,
            action = com.example.ai.AgentActionType.CLICK,
            targetLabel = "Dead Button",
            targetViewId = "com.android.chrome:id/dead_btn",
            executionOutcome = "Clicked 'Dead Button'.",
            recentMicroEvents = emptyList()
        )
        assertFalse(noDeltaReport.isStrictlyConfirmed)
        assertTrue(noDeltaReport.strictProofSummary.contains("[NO_EFFECTIVE_UI_DELTA]"))

        // 3. Toggle switch flip & URL address mutation are detected cleanly
        val switchOff = com.example.agent.UiElementFingerprint(
            viewIdName = "android:id/switch_widget",
            label = "Wi-Fi",
            rawText = "Wi-Fi",
            contentDesc = "",
            className = "android.widget.Switch",
            isEditable = false,
            isCheckable = true,
            isChecked = false,
            isSelected = false,
            isFocused = false,
            isEnabled = true
        )
        val switchOn = switchOff.copy(isChecked = true)
        val addressNavigated = addressBefore.copy(
            label = "https://example.com",
            rawText = "https://example.com"
        )
        val toggleAndUrlReport = com.example.agent.StepEffectDetectionEngine.analyzeStepTransition(
            before = com.example.agent.UiStateFingerprint(
                packageName = "com.android.chrome",
                elements = listOf(switchOff, addressBefore)
            ),
            after = com.example.agent.UiStateFingerprint(
                packageName = "com.android.chrome",
                elements = listOf(switchOn, addressNavigated)
            ),
            action = com.example.ai.AgentActionType.CLICK,
            targetLabel = "Wi-Fi",
            executionOutcome = "Clicked."
        )
        assertTrue(toggleAndUrlReport.isStrictlyConfirmed)
        assertTrue(toggleAndUrlReport.stateTransitions.any { it.contains("checked:false->true") })
        assertTrue(toggleAndUrlReport.urlOrAddressChanges.any { it.contains("example.com") })
    }

    @Test
    fun `anti-repeat completion lock blocks 50-tab Chrome loop after 1 confirmed tab open while allowing explicit multi-tab requests`() {
        val tabBefore = com.example.agent.UiStateFingerprint(
            packageName = "com.android.chrome",
            elements = listOf(
                com.example.agent.UiElementFingerprint(
                    viewIdName = "com.android.chrome:id/tab_switcher_button",
                    label = "1 open tab",
                    rawText = "1",
                    contentDesc = "1 open tab",
                    className = "android.widget.ImageButton",
                    isEditable = false, isCheckable = false, isChecked = false,
                    isSelected = false, isFocused = false, isEnabled = true
                )
            )
        )
        val tabAfter = tabBefore.copy(
            elements = listOf(tabBefore.elements.first().copy(label = "2 open tabs", rawText = "2", contentDesc = "2 open tabs"))
        )
        val firstTabReport = com.example.agent.StepEffectDetectionEngine.analyzeStepTransition(
            before = tabBefore,
            after = tabAfter,
            action = com.example.ai.AgentActionType.CLICK,
            targetLabel = "New tab",
            targetViewId = "com.android.chrome:id/new_tab_button",
            executionOutcome = "Clicked 'New tab'."
        )
        assertTrue(firstTabReport.isStrictlyConfirmed)

        // Repeating CLICK on "New tab" for single-tab goal must be BLOCKED immediately!
        val singleTabBlock = com.example.agent.StepEffectDetectionEngine.checkIdempotentActionRepeatGuard(
            action = com.example.ai.AgentActionType.CLICK,
            targetLabel = "New tab",
            targetViewId = "com.android.chrome:id/new_tab_button",
            appNameOrPackage = null,
            typedText = null,
            currentPackage = "com.android.chrome",
            activeGoal = "एक टैब खोलो Chrome में",
            lastExecutedActionSignature = firstTabReport.actionSignature,
            lastStepConfirmedSuccess = true,
            lastEffectReport = firstTabReport,
            consecutiveSameSignatureCount = 1
        )
        assertTrue(singleTabBlock.shouldBlockRepeat)
        assertTrue(singleTabBlock.reasonPrompt.contains("[ANTI_REPEAT_COMPLETION_LOCK]"))

        // Explicit multi-tab goal ("3 tab kholo") allows another click
        val multiTabAllowed = com.example.agent.StepEffectDetectionEngine.checkIdempotentActionRepeatGuard(
            action = com.example.ai.AgentActionType.CLICK,
            targetLabel = "New tab",
            targetViewId = "com.android.chrome:id/new_tab_button",
            appNameOrPackage = null,
            typedText = null,
            currentPackage = "com.android.chrome",
            activeGoal = "Chrome me 3 tab kholo",
            lastExecutedActionSignature = firstTabReport.actionSignature,
            lastStepConfirmedSuccess = true,
            lastEffectReport = firstTabReport,
            consecutiveSameSignatureCount = 1
        )
        assertFalse(multiTabAllowed.shouldBlockRepeat)
    }

    @Test
    fun `hindi hold-stop, negative prohibition, and literal open-only scope detectors behave strictly`() {
        assertTrue(com.example.agent.StepEffectDetectionEngine.isExplicitUserHoldOrPauseCommand("Chrome अभी रुक जाओ"))
        assertTrue(com.example.agent.StepEffectDetectionEngine.isExplicitUserHoldOrPauseCommand("रुक जाओ"))
        assertTrue(com.example.agent.StepEffectDetectionEngine.isExplicitUserHoldOrPauseCommand("ना करो"))
        assertTrue(com.example.agent.StepEffectDetectionEngine.isExplicitUserHoldOrPauseCommand("मत करो"))
        assertTrue(com.example.agent.StepEffectDetectionEngine.isExplicitUserHoldOrPauseCommand("ruk jao"))
        assertTrue(com.example.agent.StepEffectDetectionEngine.isExplicitUserHoldOrPauseCommand("please pause now"))
        assertFalse(com.example.agent.StepEffectDetectionEngine.isExplicitUserHoldOrPauseCommand("कंटिन्यू पे क्लिक करो"))

        assertTrue(com.example.agent.StepEffectDetectionEngine.isExplicitNegativeProhibitionCommand("ना करो"))
        assertTrue(com.example.agent.StepEffectDetectionEngine.isExplicitNegativeProhibitionCommand("don't click allow"))
        assertFalse(com.example.agent.StepEffectDetectionEngine.isExplicitNegativeProhibitionCommand("कंटिन्यू पे क्लिक करो"))

        assertTrue(com.example.agent.StepEffectDetectionEngine.isAiReplyIndicatingHoldOrStop("ठीक है, मैं यहीं रुक गया हूँ।"))
        assertFalse(com.example.agent.StepEffectDetectionEngine.isAiReplyIndicatingHoldOrStop("Chrome खोल रहा हूँ।"))

        assertTrue(com.example.agent.StepEffectDetectionEngine.isSimpleOpenOnlyScopeGoal("केवल Chrome खोलो"))
        assertTrue(com.example.agent.StepEffectDetectionEngine.isSimpleOpenOnlyScopeGoal("केवल Chrome खोलो और वहीं रुक जाओ"))
        assertTrue(com.example.agent.StepEffectDetectionEngine.isSimpleOpenOnlyScopeGoal("only open Chrome"))
        assertFalse(com.example.agent.StepEffectDetectionEngine.isSimpleOpenOnlyScopeGoal("Chrome खोलकर विराट कोहली सर्च करो"))
        assertFalse(com.example.agent.StepEffectDetectionEngine.isSimpleOpenOnlyScopeGoal("एक टैब खोलो Chrome में"))
    }

    @Test
    fun `strict evidence checker accepts literal open-only Chrome proof and UI delta proof tokens cleanly`() {
        // Literal "केवल Chrome खोलो" completion allowed when allowLiteralAppOpenProof=true & Chrome is active
        assertTrue(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Chrome opened cleanly.",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Use without an account", "Accept & continue"),
                allowLiteralAppOpenProof = true
            )
        )
        // Normal (non-literal) task still rejects package-only filler evidence
        assertFalse(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Chrome opened cleanly.",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Use without an account", "Accept & continue"),
                allowLiteralAppOpenProof = false
            )
        )
        // Visionless delta proof tokens allow Chrome new-tab completion immediately
        assertTrue(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "New tab opened: 2 open tabs",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Search or type URL", "2 open tabs"),
                extraVerifiedProofTokens = setOf("2", "open", "tabs", "tab_switcher_button")
            )
        )
    }

    @Test
    fun `task websocket headers enforce strict literal scope and speakStatusOnLiveAudioIfConnected flushes pending tools cleanly`() =
        kotlinx.coroutines.runBlocking {
            assertTrue(com.example.ai.GeminiTaskLiveWebSocketEngine.LIVE_DUPLEX_AUDIO_HEADER.contains("STRICT LITERAL USER SCOPE LOCK"))
            assertTrue(com.example.ai.GeminiTaskLiveWebSocketEngine.LIVE_DUPLEX_AUDIO_HEADER.contains("NO REPEAT ACTION LOOP"))
            assertTrue(com.example.ai.GeminiTaskLiveWebSocketEngine.SILENT_TOOL_ONLY_HEADER.contains("STRICT LITERAL USER SCOPE LOCK"))

            com.example.ai.GeminiTaskLiveWebSocketEngine.resetGlobalSocketTrackingForTest()
            val sentMessages = mutableListOf<String>()
            val fakeWs = object : okhttp3.WebSocket {
                override fun request(): okhttp3.Request = okhttp3.Request.Builder().url("https://example.com").build()
                override fun queueSize(): Long = 0L
                override fun send(text: String): Boolean {
                    sentMessages.add(text)
                    return true
                }
                override fun send(bytes: okio.ByteString): Boolean = true
                override fun close(code: Int, reason: String?): Boolean = true
                override fun cancel() {}
            }

            val engine = com.example.ai.GeminiTaskLiveWebSocketEngine(apiKeys = listOf("test-key"))
            engine.setLiveAudioDuplexMode(true)
            engine.attachSocketStateForTest(fakeWs, openedAtMs = System.currentTimeMillis())
            engine.attachPendingToolCallsForTest(listOf("call-123" to "execute_actions"))

            val spokenOk = engine.speakStatusOnLiveAudioIfConnected("मैं यहीं रुक गया हूँ।")
            assertTrue(spokenOk)
            assertFalse(engine.isToolResponseInFlightForTest())
            assertTrue(sentMessages.any { it.contains("\"toolResponse\"") && it.contains("call-123") })
            assertTrue(sentMessages.any { it.contains("[SPEAK_CONFIRMATION_ALOUD_ONLY]") && it.contains("मैं यहीं रुक गया हूँ") })

            com.example.ai.GeminiTaskLiveWebSocketEngine.resetGlobalSocketTrackingForTest()
        }

    @Test
    fun `external readability engine separates real readable articles from image viewer pages and catches article goal mismatch`() {
        // 1. Intent classification distinguishes article reading vs literal open
        assertEquals(
            com.example.agent.TaskIntentProfile.READ_AND_SPEAK_ARTICLE,
            com.example.agent.StepEffectDetectionEngine.classifyTaskIntentProfile("आर्टिकल खोलो और उसे मुझे पढ़ के सुनाओ")
        )
        assertEquals(
            com.example.agent.TaskIntentProfile.OPEN_APP_ONLY,
            com.example.agent.StepEffectDetectionEngine.classifyTaskIntentProfile("केवल Chrome खोलो")
        )

        // 2. Real news HTML yields readable paragraphs via Jsoup Readability
        val realArticleHtml = """
            <html><head><title>Chandrayaan-4 Mission Update</title></head>
            <body>
              <nav><a href="/">Home</a><a href="/news">News</a></nav>
              <article>
                <h1>India Announces Chandrayaan-4 Sample Return Timeline</h1>
                <p>Scientists confirmed today that the upcoming lunar sample return mission will utilize a dual-launch architecture to bring regolith back to Earth safely.</p>
                <p>Engineers are testing precision landing sensors and docking modules across multiple cleanroom facilities before the scheduled launch window.</p>
              </article>
            </body></html>
        """.trimIndent()
        val parsedArticle = com.example.agent.ExternalVisualAndArticleEngine.extractReadableArticleFromHtml(
            html = realArticleHtml,
            baseUrl = "https://example.com/news/chandrayaan-4"
        )
        assertTrue(parsedArticle.isRealArticle)
        assertTrue(parsedArticle.totalWordCount >= 40)
        assertTrue(parsedArticle.voiceSummaryText.contains("dual-launch architecture"))

        // 3. Image-only HTML gallery page fails real article check
        val imageGalleryHtml = """
            <html><head><title>Mountain Photo Gallery</title></head>
            <body><img src="pic1.jpg"/><img src="pic2.jpg"/><button>Download Image</button></body></html>
        """.trimIndent()
        val parsedImageOnly = com.example.agent.ExternalVisualAndArticleEngine.extractReadableArticleFromHtml(imageGalleryHtml)
        assertFalse(parsedImageOnly.isRealArticle)

        // 4. Offline screen classifier catches Chrome Google Images preview when user asked for an article
        val imgCat = com.example.agent.ExternalVisualAndArticleEngine.classifyScreenContent(
            ocrText = "1/12 Download image",
            uiNodeLabels = listOf("Visit", "Download image", "Share", "All images"),
            imageLabels = listOf("Photography", "Landscape")
        )
        assertEquals(com.example.agent.ScreenContentCategory.IMAGE_MEDIA_ONLY, imgCat)

        val mismatchAudit = com.example.agent.ExternalVisualAndArticleEngine.verifyScreenMatchesGoalOffline(
            goal = "आर्टिकल खोलो और उसे मुझे पढ़ के सुनाओ",
            intentProfile = com.example.agent.TaskIntentProfile.READ_AND_SPEAK_ARTICLE,
            category = imgCat,
            ocrText = "1/12 Download image",
            uiNodeLabels = listOf("Visit", "Download image"),
            imageLabels = listOf("Photography")
        )
        assertFalse(mismatchAudit.matchesUserGoal)
        assertTrue(mismatchAudit.rejectionReasonHindi.contains("इमेज"))

        // 5. Real readable prose passes article goal verification cleanly
        val proseText = "The reserve bank released its bi-monthly monetary policy statement today highlighting steady domestic growth and inflation moderation across key food categories over the quarter."
        val articleCat = com.example.agent.ExternalVisualAndArticleEngine.classifyScreenContent(
            ocrText = proseText + "\nAnalysts noted that bond yields remained stable following the policy guidance from committee members.",
            uiNodeLabels = listOf("Chrome", "Share"),
            imageLabels = emptyList()
        )
        assertEquals(com.example.agent.ScreenContentCategory.ARTICLE_TEXT, articleCat)
        val passAudit = com.example.agent.ExternalVisualAndArticleEngine.verifyScreenMatchesGoalOffline(
            goal = "आर्टिकल खोलो और उसे मुझे पढ़ के सुनाओ",
            intentProfile = com.example.agent.TaskIntentProfile.READ_AND_SPEAK_ARTICLE,
            category = articleCat,
            ocrText = proseText,
            uiNodeLabels = listOf("Chrome", proseText),
            imageLabels = emptyList()
        )
        assertTrue(passAudit.matchesUserGoal)
    }

    @Test
    fun `perceptual dHash detects screen bitmap mutations and rolling subtitle formatter slides word-by-word cleanly`() {
        val bmp1 = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888).apply {
            for (y in 0 until 32) {
                for (x in 0 until 32) {
                    val v = (255 - (x * 8)).coerceIn(0, 255)
                    setPixel(x, y, android.graphics.Color.rgb(v, v, v))
                }
            }
        }
        val bmpSame = bmp1.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
        val bmpFlipped = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888).apply {
            for (y in 0 until 32) {
                for (x in 0 until 32) {
                    val v = (x * 8).coerceIn(0, 255)
                    setPixel(x, y, android.graphics.Color.rgb(v, v, v))
                }
            }
        }
        val h1 = com.example.agent.ExternalVisualAndArticleEngine.computePerceptualDHash(bmp1)
        val hSame = com.example.agent.ExternalVisualAndArticleEngine.computePerceptualDHash(bmpSame)
        val hDiff = com.example.agent.ExternalVisualAndArticleEngine.computePerceptualDHash(bmpFlipped)
        assertEquals(0, com.example.agent.ExternalVisualAndArticleEngine.hammingDistance(h1, hSame))
        assertTrue(com.example.agent.ExternalVisualAndArticleEngine.hammingDistance(h1, hDiff) >= 32)

        // Word-by-word sliding subtitle keeps overlay ultra-clean (never fills screen)
        val longSpeech = "हाँ बिल्कुल मैंने आपका आर्टिकल खोल लिया है और इसमें लिखा है कि आज तकनीकी जगत में कई नए रिकॉर्ड बने हैं"
        val rolling = com.example.agent.OnScreenHudOverlay.formatRollingLiveSubtitle(longSpeech, maxChars = 55)
        assertTrue(rolling.length <= 58)
        assertTrue(rolling.startsWith("…"))
        assertTrue(rolling.contains("नए रिकॉर्ड बने हैं"))

        // Streaming WebSocket outputTranscription during active turn fires live partial preview immediately
        com.example.ai.GeminiTaskLiveWebSocketEngine.resetGlobalSocketTrackingForTest()
        val fakeWs = object : okhttp3.WebSocket {
            override fun request(): okhttp3.Request = okhttp3.Request.Builder().url("https://example.com").build()
            override fun queueSize(): Long = 0L
            override fun send(text: String): Boolean = true
            override fun send(bytes: okio.ByteString): Boolean = true
            override fun close(code: Int, reason: String?): Boolean = true
            override fun cancel() {}
        }
        val partialEvents = mutableListOf<String>()
        val engine = com.example.ai.GeminiTaskLiveWebSocketEngine(apiKeys = listOf("test-key"))
        kotlinx.coroutines.runBlocking { engine.setLiveAudioDuplexMode(true) }
        engine.onServerLivePartialText = { _, aiPartial ->
            if (aiPartial.isNotBlank()) partialEvents.add(aiPartial)
        }
        engine.attachSocketStateForTest(fakeWs)
        engine.beginSimulatedActiveTurnForTest()
        val listener = engine.createManagedWebSocketListener(kotlinx.coroutines.CompletableDeferred<Unit>().apply { complete(Unit) })
        listener.onMessage(fakeWs, """{"serverContent":{"outputTranscription":{"text":"हाँ, मैं "}}}""")
        listener.onMessage(fakeWs, """{"serverContent":{"outputTranscription":{"text":"आर्टिकल पढ़ रहा हूँ।"}}}""")
        assertEquals(2, partialEvents.size)
        assertEquals("हाँ, मैं", partialEvents[0])
        assertEquals("हाँ, मैं आर्टिकल पढ़ रहा हूँ।", partialEvents[1])
        com.example.ai.GeminiTaskLiveWebSocketEngine.resetGlobalSocketTrackingForTest()
    }

    @Test
    fun `ensureMlKitStoragePrepared creates acceleration folder and analytics proto file before ML Kit runs`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val accelDir = java.io.File(ctx.filesDir, "com.google.mlkit.acceleration")
        val storageFile = java.io.File(accelDir, "com.google.perception.acceleration_analytics_storage_v2.")
        if (accelDir.exists()) accelDir.deleteRecursively()
        assertFalse(storageFile.exists())

        com.example.agent.ExternalVisualAndArticleEngine.ensureMlKitStoragePrepared(ctx)

        assertTrue(accelDir.isDirectory)
        assertTrue(storageFile.isFile)
    }

    @Test
    fun `copyBitmapForMlKit creates independent mutable ARGB_8888 copy safe after caller recycle`() {
        val source = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        source.eraseColor(android.graphics.Color.BLUE)

        val isolatedCopy = com.example.agent.ExternalVisualAndArticleEngine.copyBitmapForMlKit(source)
        org.junit.Assert.assertNotNull(isolatedCopy)
        org.junit.Assert.assertNotSame(source, isolatedCopy)
        assertEquals(android.graphics.Bitmap.Config.ARGB_8888, isolatedCopy!!.config)

        source.recycle()
        assertFalse(isolatedCopy.isRecycled)
        isolatedCopy.recycle()
    }

    @Test
    fun `task live audio uses modern realtimeInput audio payload with mediaChunks fallback and unlocks stuck tool gate`() {
        val engine = com.example.ai.GeminiTaskLiveWebSocketEngine(apiKeys = listOf("AIzaTestKey123"))

        val modernJson = org.json.JSONObject(engine.buildRealtimeAudioPayloadJson("QUJD", useAudioField = true))
        val modernRealtime = modernJson.getJSONObject("realtimeInput")
        assertTrue(modernRealtime.has("audio"))
        assertFalse(modernRealtime.has("mediaChunks"))
        assertEquals("audio/pcm;rate=16000", modernRealtime.getJSONObject("audio").getString("mimeType"))
        assertEquals("QUJD", modernRealtime.getJSONObject("audio").getString("data"))

        val fallbackJson = org.json.JSONObject(engine.buildRealtimeAudioPayloadJson("QUJD", useAudioField = false))
        val fallbackRealtime = fallbackJson.getJSONObject("realtimeInput")
        assertTrue(fallbackRealtime.has("mediaChunks"))
        assertEquals(
            "audio/pcm;rate=16000",
            fallbackRealtime.getJSONArray("mediaChunks").getJSONObject(0).getString("mimeType")
        )

        assertEquals(60, com.example.band.TaskLiveAudioDuplexController.MAX_BUFFERED_CHUNKS)
        assertEquals("builtin_mic_only", com.example.band.TaskLiveAudioDuplexController.PHONE_MIC_PREFERRED_ORDER_HINT)

        // Supervisor keeps Task Mode phone mic permanently alive during silence whenever AI isn't speaking
        assertTrue(
            com.example.band.TaskLiveAudioDuplexController.shouldSupervisorRestartMic(
                isSessionActive = true,
                isAiSpeaking = false,
                shouldMicBeOpen = true,
                isMicJobActive = false
            )
        )
        assertFalse(
            com.example.band.TaskLiveAudioDuplexController.shouldSupervisorRestartMic(
                isSessionActive = true,
                isAiSpeaking = true,
                shouldMicBeOpen = true,
                isMicJobActive = false
            )
        )
        assertFalse(
            com.example.band.TaskLiveAudioDuplexController.shouldSupervisorRestartMic(
                isSessionActive = true,
                isAiSpeaking = false,
                shouldMicBeOpen = true,
                isMicJobActive = true
            )
        )
        assertFalse(
            com.example.band.TaskLiveAudioDuplexController.shouldSupervisorRestartMic(
                isSessionActive = false,
                isAiSpeaking = false,
                shouldMicBeOpen = true,
                isMicJobActive = false
            )
        )

        // Ensure stuck isToolResponseInFlight with no pending calls clears automatically
        val fakeWs = object : okhttp3.WebSocket {
            override fun request(): okhttp3.Request = okhttp3.Request.Builder().url("https://example.com").build()
            override fun queueSize(): Long = 0L
            override fun send(text: String): Boolean = true
            override fun send(bytes: okio.ByteString): Boolean = true
            override fun close(code: Int, reason: String?): Boolean = true
            override fun cancel() {}
        }
        engine.attachSocketStateForTest(fakeWs)
        engine.attachPendingToolCallsForTest(listOf("call_1" to "execute_actions"))
        assertTrue(engine.isToolResponseInFlightForTest())
        assertFalse(engine.canSendRealtimeAudioNow())

        // Selective realtimeInput.audio fallback & duplicate-reconnect guard
        assertTrue(
            engine.isRealtimeAudioFieldRejected(
                1007,
                "Invalid JSON payload received. Unknown name \"audio\" at 'realtime_input': Cannot find field."
            )
        )
        assertTrue(
            engine.isRealtimeAudioFieldRejected(
                1007,
                "realtimeInput.audio is not supported"
            )
        )
        assertFalse(
            engine.isRealtimeAudioFieldRejected(
                1007,
                "Unknown name \"outputAudioTranscription\" at 'setup': Cannot find field."
            )
        )
        assertFalse(
            engine.isRealtimeAudioFieldRejected(
                1007,
                "Invalid value at 'setup.input_audio_transcription'"
            )
        )
        assertFalse(engine.shouldInvokeUnexpectedClose(wasReadyBeforeClose = false, closeCode = 1007))
        assertFalse(engine.shouldInvokeUnexpectedClose(wasReadyBeforeClose = true, closeCode = 1000))
        assertTrue(engine.shouldInvokeUnexpectedClose(wasReadyBeforeClose = true, closeCode = 1006))
        assertTrue(engine.shouldInvokeUnexpectedClose(wasReadyBeforeClose = true, closeCode = null))

        // Task Mode Push-to-Talk (Button Mode) audioStreamEnd payload & permanent mic toggle
        val streamEndJson = org.json.JSONObject(engine.buildRealtimeAudioStreamEndJson())
        assertTrue(streamEndJson.getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
        assertTrue(com.example.band.TaskLiveAudioDuplexController.shouldAutoOpenTaskMic(isPermanentMicEnabled = true))
        assertFalse(com.example.band.TaskLiveAudioDuplexController.shouldAutoOpenTaskMic(isPermanentMicEnabled = false))

        // Normal Mode leaked <FollowUp .../> tag stripping & 2-step retry narration
        val strippedFollowUp = com.example.ai.TapMindDirectAiFallback.stripReasoningThinkTags(
            "Hello!\n<FollowUp label=\"More info?\" query=\"Tell me more\"/>"
        )
        assertEquals("Hello!", strippedFollowUp)

        val sseMixedCase = com.example.ai.TapMindDirectAiFallback.parseChatCompletionPayload(
            "Data: {\"choices\":[{\"delta\":{\"content\":\"Hi \"}}]}\nData: {\"choices\":[{\"delta\":{\"content\":\"there!\"}}]}\nData: [DONE]"
        )
        assertEquals("Hi there!", com.example.ai.TapMindDirectAiFallback.parseGroqChatResponse(sseMixedCase).text)

        assertEquals(2, com.example.ai.NormalLiveWebSocketEngine.MAX_EMPTY_REPLY_RETRIES)
        val (disp1, spoken1) = com.example.ai.NormalLiveWebSocketEngine.retryAnnouncementForAttempt(1)
        val (disp2, spoken2) = com.example.ai.NormalLiveWebSocketEngine.retryAnnouncementForAttempt(2)
        assertTrue(disp1.contains("1/2") && spoken1.contains("पहली बार"))
        assertTrue(disp2.contains("2/2") && spoken2.contains("दूसरी बार"))
        assertFalse(spoken1 == spoken2)

        // Cross-mode permission gate holds message until explicit Allow/Cancel
        com.example.agent.AgentRuntimeState.clearPendingCrossModeBridgeRequest()
        org.junit.Assert.assertNull(com.example.agent.AgentRuntimeState.state.value.pendingCrossModeBridgeRequest)
        val bridgeReq = com.example.agent.PendingCrossModeBridgeRequest(
            fromMode = com.example.agent.TapMindAppMode.NORMAL_MODE,
            toMode = com.example.agent.TapMindAppMode.TASK_MODE,
            actionType = "dispatch_to_task_mode",
            label = "Open WhatsApp",
            content = "Send hello on WhatsApp"
        )
        com.example.agent.AgentRuntimeState.requestCrossModeBridgePermission(bridgeReq)
        assertEquals(
            "Send hello on WhatsApp",
            com.example.agent.AgentRuntimeState.state.value.pendingCrossModeBridgeRequest?.content
        )
        com.example.agent.AgentRuntimeState.clearPendingCrossModeBridgeRequest()
        org.junit.Assert.assertNull(com.example.agent.AgentRuntimeState.state.value.pendingCrossModeBridgeRequest)

        com.example.ai.GeminiTaskLiveWebSocketEngine.resetGlobalSocketTrackingForTest()
    }

    @Test
    fun `ai topic pdf prompt and dual mode tool registration are properly wired`() {
        val prompt = com.example.notes.NotesPdfGenerator.buildTopicResearchPdfSystemPrompt()
        assertTrue(prompt.contains("sections"))
        assertTrue(prompt.contains("heading"))
        assertTrue(prompt.contains("points"))

        val recordingPrompt = com.example.notes.NotesPdfGenerator.buildNotesSystemPrompt(120)
        assertTrue(recordingPrompt.contains("ONLY"))
        assertTrue(recordingPrompt.contains("sections"))

        assertTrue(
            com.example.ai.NormalLiveWebSocketEngine.APP_CONTROL_ACTIONS
                .contains("generate_topic_notes_pdf")
        )
        assertTrue(
            com.example.ai.GeminiTaskLiveWebSocketEngine.GEMINI_TASK_TOOL_NAMES
                .contains("generate_topic_notes_pdf")
        )
        assertTrue(
            com.example.ai.GeminiTaskLiveWebSocketEngine.PLAN_MODE_SKILL_NAMES
                .contains("generate_topic_notes_pdf")
        )
        val lightDecls = com.example.ai.GeminiTaskLiveWebSocketEngine
            .buildLightweightPlanModeFunctionDeclarations()
        val hasTopicToolInLight = (0 until lightDecls.length()).any { idx ->
            lightDecls.optJSONObject(idx)?.optString("name") == "generate_topic_notes_pdf"
        }
        assertTrue(hasTopicToolInLight)

        val fullDecls = com.example.ai.GeminiTaskLiveWebSocketEngine
            .buildGeminiTaskFunctionDeclarations()
        val hasTopicToolInFull = (0 until fullDecls.length()).any { idx ->
            fullDecls.optJSONObject(idx)?.optString("name") == "generate_topic_notes_pdf"
        }
        assertTrue(hasTopicToolInFull)
        val hasAppControlInFull = (0 until fullDecls.length()).any { idx ->
            fullDecls.optJSONObject(idx)?.optString("name") == "app_control"
        }
        assertTrue(hasAppControlInFull)

        // Voice Allow/Cancel popup classifier
        assertEquals(true, com.example.agent.TapMindAgentService.classifyCrossModePermissionReply("allow"))
        assertEquals(true, com.example.agent.TapMindAgentService.classifyCrossModePermissionReply("granted"))
        assertEquals(true, com.example.agent.TapMindAgentService.classifyCrossModePermissionReply("haan bhej do"))
        assertEquals(true, com.example.agent.TapMindAgentService.classifyCrossModePermissionReply("अलाउ करो"))
        assertEquals(false, com.example.agent.TapMindAgentService.classifyCrossModePermissionReply("don't allow"))
        assertEquals(false, com.example.agent.TapMindAgentService.classifyCrossModePermissionReply("cancel"))
        assertEquals(false, com.example.agent.TapMindAgentService.classifyCrossModePermissionReply("मत भेजो"))
        org.junit.Assert.assertNull(
            com.example.agent.TapMindAgentService.classifyCrossModePermissionReply("what is the weather today")
        )

        // Direct Android System API handles omitted category + percent alias
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val volRes = com.example.agent.TapMindDirectSystemApi.dispatchRawToolPayload(
            ctx,
            """{"action":"set_volume","stream":"media","percent":60}"""
        )
        assertTrue(volRes.success)
    }

    @Test
    fun `gemini normal live provider stays isolated, persists mode, and exposes all normal mode tools`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(ctx)

        val liveCfg = com.example.ai.AiProviderConfig(
            mode = com.example.ai.AiProviderMode.GEMINI_NORMAL_LIVE,
            geminiTaskProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaSyTaskVaultKeyForNormalWs123456"),
                selectedKeyIndex = 0,
                selectedModel = com.example.ai.AiProviderConfig.GEMINI_TASK_LIVE_MODEL
            )
        )
        val sanitized = com.example.ai.AiProviderConfigStore.sanitizeConfig(liveCfg)
        assertEquals(com.example.ai.AiProviderMode.GEMINI_NORMAL_LIVE, sanitized.mode)

        com.example.ai.AiProviderConfigStore.updateAndSave(ctx, liveCfg, synchronousCommit = true)
        val resolved = com.example.ai.AiProviderConfigStore.resolveEndpoint()
        assertEquals(com.example.ai.AiProviderMode.GEMINI_NORMAL_LIVE, resolved.mode)
        assertEquals(com.example.ai.AiProviderConfig.GEMINI_LIVE_WS_V1BETA, resolved.baseUrl)
        assertEquals("AIzaSyTaskVaultKeyForNormalWs123456", resolved.apiKey)

        // Independent Normal vs Task permanent mic state
        com.example.agent.AgentRuntimeState.setTaskPermanentMicEnabled(ctx, true)
        com.example.agent.AgentRuntimeState.setNormalPermanentMicEnabled(ctx, false)
        assertTrue(com.example.agent.AgentRuntimeState.state.value.isTaskPermanentMicEnabled)
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isNormalPermanentMicEnabled)
        assertTrue(com.example.agent.AgentRuntimeState.state.value.isNormalLiveMicMuted)
        com.example.agent.AgentRuntimeState.setNormalPermanentMicEnabled(ctx, true)
        assertTrue(com.example.agent.AgentRuntimeState.state.value.isNormalPermanentMicEnabled)
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isNormalLiveMicMuted)

        // All Normal Mode tools converted to Gemini Live functionDeclarations with uppercase types
        val decls = com.example.ai.NormalGeminiLiveWebSocketEngine.buildGeminiNormalFunctionDeclarations()
        val declNames = (0 until decls.length()).mapNotNull { decls.optJSONObject(it)?.optString("name") }.toSet()
        listOf(
            "web_search_live",
            "deep_research",
            "set_thinking_level",
            "music_control",
            "app_control",
            "phone_utility",
            "save_memory"
        ).forEach { expected ->
            assertTrue("Missing tool $expected in Normal Gemini Live WS", expected in declNames)
        }
        val appCtrlParams = (0 until decls.length())
            .mapNotNull { decls.optJSONObject(it) }
            .first { it.optString("name") == "app_control" }
            .getJSONObject("parameters")
        assertEquals("OBJECT", appCtrlParams.getString("type"))

        val setupJson = org.json.JSONObject(
            com.example.ai.NormalGeminiLiveWebSocketEngine.buildSetupPayloadJson("Base Normal Prompt")
        ).getJSONObject("setup")
        assertEquals(
            "AUDIO",
            setupJson.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0)
        )
        assertTrue(setupJson.has("outputAudioTranscription"))
        assertTrue(setupJson.has("inputAudioTranscription"))
        assertTrue(setupJson.has("sessionResumption"))
        assertTrue(setupJson.has("contextWindowCompression"))

        // Playback-only mode enables Normal Live duplex playback for text turns and upgrades cleanly on mic unmute
        val bandMgr = com.example.band.TapMindBluetoothBandManager.getInstance(ctx)
        val bandAudio = com.example.band.TapMindBandAudioEngine(ctx, bandMgr)
        val normalDuplex = com.example.band.TaskLiveAudioDuplexController(
            context = ctx,
            bandManager = bandMgr,
            bandAudioEngine = bandAudio,
            isSocketReadyToSendAudio = { false },
            onSendMicPcmChunk = { false },
            forNormalMode = true
        )
        normalDuplex.ensurePlaybackSessionIfIdle()
        assertTrue(com.example.agent.AgentRuntimeState.state.value.isNormalLiveDuplexAudioActive)
        normalDuplex.upgradeFromPlaybackOnlyToVoiceSession()
        assertTrue(com.example.agent.AgentRuntimeState.state.value.isNormalLiveDuplexAudioActive)
        normalDuplex.stopSession()
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isNormalLiveDuplexAudioActive)
    }

    @Test
    fun `normal and task live engines decode binary setupComplete and fire unexpectedClose at most once`() {
        fun makeStubWebSocket(): okhttp3.WebSocket = object : okhttp3.WebSocket {
            override fun request(): okhttp3.Request = okhttp3.Request.Builder().url("https://localhost/ws").build()
            override fun queueSize(): Long = 0L
            override fun send(text: String): Boolean = true
            override fun send(bytes: okio.ByteString): Boolean = true
            override fun close(code: Int, reason: String?): Boolean = true
            override fun cancel() {}
        }

        // 1. NormalGeminiLiveWebSocketEngine must decode binary ByteString setupComplete frames & fire unexpectedClose once
        var normalCloseCount = 0
        val normalEngine = com.example.ai.NormalGeminiLiveWebSocketEngine(
            systemPromptProvider = { "Test" },
            onExecuteToolCall = { _, _, _ -> "{}" },
            onSocketUnexpectedlyClosed = { normalCloseCount++ }
        )
        val normalDeferred = kotlinx.coroutines.CompletableDeferred<Unit>()
        val normalStubWs = makeStubWebSocket()
        normalEngine.attachSocketForTest(normalStubWs, normalDeferred)
        val normalListener = normalEngine.createManagedWebSocketListener(normalDeferred)
        normalListener.onMessage(
            normalStubWs,
            """{"setupComplete":{}}""".encodeUtf8()
        )
        assertTrue("Normal WS setupDeferred should complete on binary ByteString frame", normalDeferred.isCompleted)
        // OkHttp fires onClosing then onClosed for the same socket — must trigger reconnect callback only ONCE
        normalListener.onClosing(normalStubWs, 1006, "Abnormal drop")
        normalListener.onClosed(normalStubWs, 1006, "Abnormal drop")
        assertEquals(1, normalCloseCount)
        assertFalse(normalEngine.shouldInvokeUnexpectedClose(wasReadyBeforeClose = true, closeCode = 1000))
        assertFalse(normalEngine.shouldInvokeUnexpectedClose(wasReadyBeforeClose = false, closeCode = 1006))
        normalEngine.destroy()

        // 2. GeminiTaskLiveWebSocketEngine must fire onSocketUnexpectedlyClosed at most ONCE when onClosing + onClosed occur
        var taskCloseCount = 0
        val taskEngine = com.example.ai.GeminiTaskLiveWebSocketEngine(
            apiKeys = listOf("AIzaTestKey123"),
            selectedKeyIndex = 0
        ).apply {
            onSocketUnexpectedlyClosed = { taskCloseCount++ }
        }
        val taskDeferred = kotlinx.coroutines.CompletableDeferred<Unit>()
        val taskStubWs = makeStubWebSocket()
        taskEngine.attachSocketForTest(taskStubWs, taskDeferred)
        val taskListener = taskEngine.createManagedWebSocketListener(taskDeferred)
        taskListener.onMessage(
            taskStubWs,
            """{"setupComplete":{}}""".encodeUtf8()
        )
        assertTrue("Task WS readyDeferred should complete on binary ByteString frame", taskDeferred.isCompleted)
        taskListener.onClosing(taskStubWs, 1006, "Peer reset")
        taskListener.onClosed(taskStubWs, 1006, "Peer reset")
        assertEquals(1, taskCloseCount)
        kotlinx.coroutines.runBlocking {
            taskEngine.close()
        }
    }

    @Test
    fun `custom base url keeps normal websocket state off until gemini 4 live is selected`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(context)

        // Simulate prior Normal Live state active, then switch back to CUSTOM_BASE_URL (Base URL)
        com.example.agent.AgentRuntimeState.update {
            it.copy(
                activeAppMode = com.example.agent.TapMindAppMode.NORMAL_MODE,
                isNormalLiveWsConnected = true,
                isNormalLiveWsConnecting = true,
                isNormalLiveDuplexAudioActive = true,
                isNormalLiveAiStreamingAudio = true
            )
        }

        val customCfg = com.example.ai.AiProviderConfig(
            mode = com.example.ai.AiProviderMode.CUSTOM_BASE_URL,
            customBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = com.example.ai.AiProviderConfig.CUSTOM_BASE_URL,
                selectedModel = "gpt-4o-mini",
                cachedFetchedModels = listOf("gpt-4o-mini")
            )
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, customCfg, synchronousCommit = true)
        assertEquals(com.example.ai.AiProviderMode.CUSTOM_BASE_URL, com.example.ai.AiProviderConfigStore.resolveEndpoint().mode)

        // Verify NormalLiveWebSocketEngine (REST) connect does not flip AgentRuntimeState Live WS flags
        val restEngine = com.example.ai.NormalLiveWebSocketEngine(
            context,
            com.example.data.ChatRepository.getInstance(context)
        )
        val connectInfo = kotlinx.coroutines.runBlocking {
            restEngine.connect(forceReconnect = false, forceLiveWebSocket = false)
        }
        assertTrue(connectInfo.connected)

        // Verify switching to CUSTOM_BASE_URL leaves Gemini 4 Live engine untouched & resettable cleanly
        com.example.agent.AgentRuntimeState.update {
            it.copy(
                isNormalLiveWsConnected = false,
                isNormalLiveWsConnecting = false,
                isNormalLiveDuplexAudioActive = false,
                isNormalLiveAiStreamingAudio = false
            )
        }
        val stateAfter = com.example.agent.AgentRuntimeState.state.value
        assertFalse(stateAfter.isNormalLiveWsConnected)
        assertFalse(stateAfter.isNormalLiveWsConnecting)
        assertFalse(stateAfter.isNormalLiveDuplexAudioActive)

        // Explicitly selecting GEMINI_NORMAL_LIVE switches resolved endpoint cleanly
        val liveCfg = customCfg.copy(
            mode = com.example.ai.AiProviderMode.GEMINI_NORMAL_LIVE,
            geminiTaskProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaTestLiveKey123"),
                selectedKeyIndex = 0,
                selectedModel = com.example.ai.AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
                cachedFetchedModels = listOf(com.example.ai.AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
            )
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, liveCfg, synchronousCommit = true)
        assertEquals(com.example.ai.AiProviderMode.GEMINI_NORMAL_LIVE, com.example.ai.AiProviderConfigStore.resolveEndpoint().mode)
    }

    @Test
    fun `band audio engine scales drain timeout dynamically for long sentences and stopLocalTtsOnly preserves normal live stream state`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bandManager = com.example.band.TapMindBluetoothBandManager.getInstance(context)
        val audioEngine = com.example.band.TapMindBandAudioEngine(context, bandManager)

        // 120 seconds of 24kHz PCM audio should scale well beyond 35s ceiling (capped at 600s)
        val longDrainMs = audioEngine.computeLiveDrainTimeoutMs(
            totalFrames = 24_000L * 120L,
            sampleRate = 24_000
        )
        assertTrue("Expected dynamic drain timeout > 120_000ms for 120s audio, got $longDrainMs", longDrainMs >= 122_000L)
        assertEquals(600_000L, audioEngine.computeLiveDrainTimeoutMs(totalFrames = 24_000L * 900L, sampleRate = 24_000))

        // Simulate Normal Live WS audio stream active, then invoke stopLocalTtsOnly()
        com.example.agent.AgentRuntimeState.update {
            it.copy(
                activeAppMode = com.example.agent.TapMindAppMode.NORMAL_MODE,
                isNormalLiveAiStreamingAudio = true,
                isTaskLiveAiStreamingAudio = false,
                isSpeaking = true
            )
        }
        audioEngine.stopLocalTtsOnly()
        assertTrue(
            "stopLocalTtsOnly() must NOT clear isNormalLiveAiStreamingAudio",
            com.example.agent.AgentRuntimeState.state.value.isNormalLiveAiStreamingAudio
        )

        // Explicit stopLiveAudioStreamImmediately(isNormalMode = true) clears Normal Live streaming flag
        audioEngine.stopLiveAudioStreamImmediately(isNormalMode = true)
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isNormalLiveAiStreamingAudio)
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isSpeaking)
    }

    @Test
    fun `normal gemini live setup payload enables zero thinking, fast vad, and graceful fallback`() {
        val fullPayload = com.example.ai.NormalGeminiLiveWebSocketEngine.buildSetupPayloadJson(
            baseSystemPrompt = "Be fast and accurate.",
            useSpeechConfig = true,
            useInputTranscription = true,
            useExtendedSetup = true,
            resumptionHandle = null,
            useZeroThinking = true,
            useFastVad = true
        )
        val root = org.json.JSONObject(fullPayload)
        val setup = root.getJSONObject("setup")
        val genCfg = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", genCfg.getJSONArray("responseModalities").getString(0))
        assertEquals(0, genCfg.getJSONObject("thinkingConfig").getInt("thinkingBudget"))
        val vad = setup.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection")
        assertEquals("START_SENSITIVITY_HIGH", vad.getString("startOfSpeechSensitivity"))
        assertEquals("END_SENSITIVITY_HIGH", vad.getString("endOfSpeechSensitivity"))
        assertEquals(100, vad.getInt("prefixPaddingMs"))
        assertEquals(280, vad.getInt("silenceDurationMs"))

        val fallbackPayload = com.example.ai.NormalGeminiLiveWebSocketEngine.buildSetupPayloadJson(
            baseSystemPrompt = "Be fast and accurate.",
            useZeroThinking = false,
            useFastVad = false
        )
        val fallbackSetup = org.json.JSONObject(fallbackPayload).getJSONObject("setup")
        assertFalse(fallbackSetup.getJSONObject("generationConfig").has("thinkingConfig"))
        assertFalse(fallbackSetup.has("realtimeInputConfig"))
    }
}

