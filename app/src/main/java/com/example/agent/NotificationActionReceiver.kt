package com.example.agent

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            TapMindAgentService.ACTION_HARD_KILL,
            TapMindAgentService.ACTION_STOP -> {
                // Immediately latch & dismiss HUD + OS notification synchronously so NOTHING can resurrect them!
                runCatching {
                    TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
                }
                runCatching {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.cancel(TapMindAgentService.NOTIFICATION_ID)
                    nm?.cancelAll()
                }
                TapMindAgentService.markHardKilledByUser(context)
                AgentRuntimeState.resetToIdle("Closed from Notification — ready whenever you need.")
                TapMindAgentService.triggerHudActionImmediate(context, action)
            }
            TapMindAgentService.ACTION_PAUSE,
            TapMindAgentService.ACTION_RESUME,
            TapMindAgentService.ACTION_VOICE_LISTEN,
            TapMindAgentService.ACTION_TOGGLE_MUTE,
            TapMindAgentService.ACTION_TOGGLE_WAKE_WORD -> {
                if (action == TapMindAgentService.ACTION_RESUME || action == TapMindAgentService.ACTION_VOICE_LISTEN) {
                    runCatching { TapMindAccessibilityService.instance.value?.allowHudAfterUserClose() }
                }
                TapMindAgentService.triggerHudActionImmediate(context, action)
            }
            TapMindAgentService.ACTION_RUN_SUGGESTION -> {
                val suggestedCommand = intent.getStringExtra(TapMindAgentService.EXTRA_COMMAND)
                    ?.trim()
                if (!suggestedCommand.isNullOrBlank()) {
                    runCatching { TapMindAccessibilityService.instance.value?.allowHudAfterUserClose() }
                    TapMindAgentService.startTask(
                        context = context,
                        userCommand = suggestedCommand,
                        fromNotification = true
                    )
                }
            }
            TapMindAgentService.ACTION_REPLY -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val replyText = results?.getCharSequence(TapMindAgentService.KEY_NOTIFICATION_REPLY)
                    ?.toString()
                    ?.trim()
                if (!replyText.isNullOrBlank()) {
                    runCatching { TapMindAccessibilityService.instance.value?.allowHudAfterUserClose() }
                    TapMindAgentService.startTask(
                        context = context,
                        userCommand = replyText,
                        fromNotification = true
                    )
                }
            }
        }
    }
}
