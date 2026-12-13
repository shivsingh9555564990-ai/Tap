package com.example.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Restores background "Hey Remind" / "Hey Mind" wake-word listening after device boot,
 * app update, or task removal so saying "Hey Remind" pops up the Top HUD Bar + Mic
 * even when the app is completely closed and not in recents.
 */
class TapMindBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == ACTION_RESTART_WAKE_SERVICE
        ) {
            AgentRuntimeState.ensureVaultLoaded(context.applicationContext)
            val state = AgentRuntimeState.state.value
            val shouldRunWake = (state.isHeyMindWakeWordEnabled ||
                state.activationMode == BandActivationMode.WAKE_WORD) &&
                PermissionUtils.isMicrophonePermissionGranted(context.applicationContext)
            if (shouldRunWake) {
                Log.i(TAG, "Restoring TapMind background Hey Remind service on $action")
                val svcIntent = Intent(context.applicationContext, TapMindAgentService::class.java).apply {
                    this.action = TapMindAgentService.ACTION_SYNC_WAKE_WORD
                }
                runCatching {
                    ContextCompat.startForegroundService(context.applicationContext, svcIntent)
                }.onFailure { err ->
                    Log.w(TAG, "Wake service restart skipped ($action): ${err.message}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "TapMindBootReceiver"
        const val ACTION_RESTART_WAKE_SERVICE = "com.example.tapmind.ACTION_RESTART_WAKE_SERVICE"
    }
}
