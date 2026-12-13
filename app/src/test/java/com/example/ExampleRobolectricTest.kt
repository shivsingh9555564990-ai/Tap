package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.agent.PermissionUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    }
}
