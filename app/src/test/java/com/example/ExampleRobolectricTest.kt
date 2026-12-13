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
}
