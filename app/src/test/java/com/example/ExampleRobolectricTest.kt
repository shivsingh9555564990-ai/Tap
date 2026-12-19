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
        assertTrue(com.example.agent.BandActivationMode.WAKE_WORD.shortHint.contains("Hey Remind"))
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
}
