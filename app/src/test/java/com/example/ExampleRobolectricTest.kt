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
}
