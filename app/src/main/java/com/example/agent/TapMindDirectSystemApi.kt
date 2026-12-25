package com.example.agent

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.example.R
import com.example.band.TapMindBluetoothBandManager
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Generic, non-hardcoded Android System API executor invoked directly by AI via structured parameters.
 *
 * Strictly executes background native Android APIs without EVER opening `com.android.settings`
 * (keeping Accessibility active and avoiding visible UI interruptions).
 */
object TapMindDirectSystemApi {

    private const val ALERT_CHANNEL_ID = "tapmind_direct_api_alerts"

    @Volatile
    private var lastTorchEnabled: Boolean = false

    fun executeJson(
        context: Context,
        params: JSONObject,
        accessibilityService: TapMindAccessibilityService? = TapMindAccessibilityService.instance.value,
        onTimerAction: ((operation: String, seconds: Int, label: String) -> String)? = null
    ): String {
        val domain = params.optString("domain").trim().lowercase(Locale.ROOT)
        val operation = params.optString("operation").trim().lowercase(Locale.ROOT)
        val stream = params.optString("stream").trim().lowercase(Locale.ROOT)
        val label = params.optString("label").trim()
        val text = params.optString("text").trim()
        val value = if (params.has("value") && !params.isNull("value")) {
            params.optDouble("value", Double.NaN).takeIf { !it.isNaN() }
        } else {
            null
        }
        val durationMs = if (params.has("duration_ms") && !params.isNull("duration_ms")) {
            params.optLong("duration_ms", 0L).coerceAtLeast(0L)
        } else {
            0L
        }
        val showUi = params.optBoolean("show_ui", false)

        return execute(
            context = context,
            domain = domain,
            operation = operation,
            value = value,
            stream = stream,
            label = label,
            text = text,
            durationMs = durationMs,
            showUi = showUi,
            accessibilityService = accessibilityService,
            onTimerAction = onTimerAction
        )
    }

    fun execute(
        context: Context,
        domain: String,
        operation: String,
        value: Double? = null,
        stream: String = "",
        label: String = "",
        text: String = "",
        durationMs: Long = 0L,
        showUi: Boolean = false,
        accessibilityService: TapMindAccessibilityService? = TapMindAccessibilityService.instance.value,
        onTimerAction: ((operation: String, seconds: Int, label: String) -> String)? = null
    ): String {
        val appCtx = context.applicationContext
        val d = domain.trim().lowercase(Locale.ROOT)
        val op = operation.trim().lowercase(Locale.ROOT)
        return runCatching {
            when (d) {
                "audio", "volume" -> handleAudioDomain(appCtx, op, stream, value, showUi)
                "torch", "flashlight" -> handleTorchDomain(appCtx, op)
                "brightness", "display" -> handleBrightnessDomain(appCtx, op, value)
                "dnd", "ringer" -> handleDndDomain(appCtx, op, value, text)
                "vibrate", "haptic" -> handleVibrateDomain(appCtx, op, durationMs, value)
                "media" -> handleMediaDomain(appCtx, op)
                "system_info", "telemetry", "status" -> handleSystemInfoDomain(appCtx, op)
                "clipboard" -> handleClipboardDomain(appCtx, op, text.ifBlank { label })
                "notification", "reminder" -> handleNotificationDomain(appCtx, op, label, text)
                "global_action", "device" -> handleGlobalActionDomain(accessibilityService, op)
                "timer_alarm", "timer", "alarm" -> handleTimerAlarmDomain(op, value, durationMs, label, onTimerAction)
                else -> jsonError(d, op, "Unsupported domain '$domain'. Allowed: audio, torch, brightness, dnd, vibrate, media, system_info, clipboard, notification, global_action, timer_alarm.")
            }
        }.getOrElse { err ->
            jsonError(d, op, err.message ?: err.javaClass.simpleName)
        }
    }

    internal fun percentToLevel(percent: Double, maxLevel: Int): Int {
        if (maxLevel <= 0) return 0
        val clamped = percent.coerceIn(0.0, 100.0)
        return ((clamped / 100.0) * maxLevel).roundToInt().coerceIn(0, maxLevel)
    }

    internal fun levelToPercent(level: Int, maxLevel: Int): Int {
        if (maxLevel <= 0) return 0
        return ((level.toDouble() / maxLevel.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
    }

    internal fun percentToBrightnessByte(percent: Double): Int {
        val clamped = percent.coerceIn(1.0, 100.0)
        return ((clamped / 100.0) * 255.0).roundToInt().coerceIn(1, 255)
    }

    internal fun resolveAudioStream(streamName: String): Int {
        return when (streamName.trim().lowercase(Locale.ROOT)) {
            "ring", "ringer" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
            "call", "voice", "voice_call" -> AudioManager.STREAM_VOICE_CALL
            "system" -> AudioManager.STREAM_SYSTEM
            else -> AudioManager.STREAM_MUSIC
        }
    }

    internal fun audioStreamLabel(streamType: Int): String {
        return when (streamType) {
            AudioManager.STREAM_RING -> "ring"
            AudioManager.STREAM_ALARM -> "alarm"
            AudioManager.STREAM_NOTIFICATION -> "notification"
            AudioManager.STREAM_VOICE_CALL -> "call"
            AudioManager.STREAM_SYSTEM -> "system"
            else -> "music"
        }
    }

    private fun handleAudioDomain(
        context: Context,
        op: String,
        streamName: String,
        value: Double?,
        showUi: Boolean
    ): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return jsonError("audio", op, "AudioManager unavailable")
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val streamType = resolveAudioStream(streamName)
        val streamLabel = audioStreamLabel(streamType)
        val flags = if (showUi) AudioManager.FLAG_SHOW_UI else 0
        val maxVol = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
        val curVol = am.getStreamVolume(streamType)
        val requiresDndPolicy = (streamType == AudioManager.STREAM_RING || streamType == AudioManager.STREAM_NOTIFICATION)

        if (op == "get" || op == "status") {
            val data = JSONObject()
                .put("stream", streamLabel)
                .put("volume_percent", levelToPercent(curVol, maxVol))
                .put("volume_index", curVol)
                .put("volume_max", maxVol)
                .put("music_percent", levelToPercent(am.getStreamVolume(AudioManager.STREAM_MUSIC), am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)))
                .put("ring_percent", levelToPercent(am.getStreamVolume(AudioManager.STREAM_RING), am.getStreamMaxVolume(AudioManager.STREAM_RING).coerceAtLeast(1)))
                .put("alarm_percent", levelToPercent(am.getStreamVolume(AudioManager.STREAM_ALARM), am.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)))
                .put("notification_percent", levelToPercent(am.getStreamVolume(AudioManager.STREAM_NOTIFICATION), am.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION).coerceAtLeast(1)))
                .put("call_percent", levelToPercent(am.getStreamVolume(AudioManager.STREAM_VOICE_CALL), am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL).coerceAtLeast(1)))
                .put("ringer_mode", ringerModeLabel(am.ringerMode))
            return jsonOk("audio", op, data, "Audio levels read silently.")
        }

        if (op == "set_ringer_mode") {
            val targetMode = when (value?.toInt()) {
                0 -> AudioManager.RINGER_MODE_SILENT
                1 -> AudioManager.RINGER_MODE_VIBRATE
                2 -> AudioManager.RINGER_MODE_NORMAL
                else -> return jsonError("audio", op, "Pass value: 0 (silent), 1 (vibrate), or 2 (normal).")
            }
            if (targetMode == AudioManager.RINGER_MODE_SILENT &&
                nm != null && !nm.isNotificationPolicyAccessGranted
            ) {
                return jsonPermissionNeeded("audio", op, "ACCESS_NOTIFICATION_POLICY", "Notification Policy access required to switch to Silent mode without opening Settings.")
            }
            am.ringerMode = targetMode
            val data = JSONObject().put("ringer_mode", ringerModeLabel(am.ringerMode))
            return jsonOk("audio", op, data, "Ringer mode set to ${ringerModeLabel(am.ringerMode)}.")
        }

        if (requiresDndPolicy && nm != null && !nm.isNotificationPolicyAccessGranted &&
            am.ringerMode != AudioManager.RINGER_MODE_NORMAL
        ) {
            return jsonPermissionNeeded("audio", op, "ACCESS_NOTIFICATION_POLICY", "Notification Policy access required to change '$streamLabel' while phone is in Silent/DND.")
        }

        val targetIndex = when (op) {
            "set", "set_volume" -> {
                val pct = value ?: return jsonError("audio", op, "Missing numeric 'value' (0..100 percent).")
                percentToLevel(pct, maxVol)
            }
            "adjust", "adjust_percent" -> {
                val deltaPct = value ?: return jsonError("audio", op, "Missing numeric 'value' delta percent (e.g. -20 or +15).")
                val curPct = levelToPercent(curVol, maxVol)
                percentToLevel(curPct + deltaPct, maxVol)
            }
            "up", "raise", "increase" -> {
                val stepPct = value ?: 10.0
                val curPct = levelToPercent(curVol, maxVol)
                percentToLevel(curPct + stepPct, maxVol)
            }
            "down", "lower", "decrease" -> {
                val stepPct = value ?: 10.0
                val curPct = levelToPercent(curVol, maxVol)
                percentToLevel(curPct - stepPct, maxVol)
            }
            "mute" -> {
                am.adjustStreamVolume(streamType, AudioManager.ADJUST_MUTE, flags)
                val afterVol = am.getStreamVolume(streamType)
                return jsonOk("audio", op, JSONObject().put("stream", streamLabel).put("volume_percent", levelToPercent(afterVol, maxVol)), "Muted '$streamLabel' silently.")
            }
            "unmute" -> {
                am.adjustStreamVolume(streamType, AudioManager.ADJUST_UNMUTE, flags)
                val afterVol = am.getStreamVolume(streamType)
                return jsonOk("audio", op, JSONObject().put("stream", streamLabel).put("volume_percent", levelToPercent(afterVol, maxVol)), "Unmuted '$streamLabel' silently.")
            }
            "toggle_mute" -> {
                am.adjustStreamVolume(streamType, AudioManager.ADJUST_TOGGLE_MUTE, flags)
                val afterVol = am.getStreamVolume(streamType)
                return jsonOk("audio", op, JSONObject().put("stream", streamLabel).put("volume_percent", levelToPercent(afterVol, maxVol)), "Toggled mute on '$streamLabel' silently.")
            }
            else -> return jsonError("audio", op, "Unsupported audio operation '$op'. Use: get, set, adjust, up, down, mute, unmute, toggle_mute, set_ringer_mode.")
        }

        am.setStreamVolume(streamType, targetIndex, flags)
        val finalVol = am.getStreamVolume(streamType)
        val finalPct = levelToPercent(finalVol, maxVol)
        val data = JSONObject()
            .put("stream", streamLabel)
            .put("volume_percent", finalPct)
            .put("volume_index", finalVol)
            .put("volume_max", maxVol)
            .put("silent_no_ui", !showUi)
        return jsonOk("audio", op, data, "Set '$streamLabel' volume directly to $finalPct% silently.")
    }

    private fun handleTorchDomain(context: Context, op: String): String {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return jsonError("torch", op, "CameraManager unavailable")
        val cameraId = cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return jsonError("torch", op, "No flashlight hardware found")

        val target = when (op) {
            "on", "enable" -> true
            "off", "disable" -> false
            "toggle", "" -> !lastTorchEnabled
            "get", "status" -> return jsonOk("torch", op, JSONObject().put("enabled", lastTorchEnabled), "Torch status read.")
            else -> !lastTorchEnabled
        }
        cm.setTorchMode(cameraId, target)
        lastTorchEnabled = target
        return jsonOk("torch", op, JSONObject().put("enabled", target), if (target) "Flashlight turned ON directly." else "Flashlight turned OFF directly.")
    }

    private fun handleBrightnessDomain(context: Context, op: String, value: Double?): String {
        val cr = context.contentResolver
        val curRaw = runCatching { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) }.getOrDefault(128)
        val curMode = runCatching { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE) }
            .getOrDefault(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        val curPct = levelToPercent(curRaw, 255)

        if (op == "get" || op == "status") {
            return jsonOk(
                "brightness", op,
                JSONObject()
                    .put("brightness_percent", curPct)
                    .put("auto_mode", curMode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC),
                "Brightness read silently."
            )
        }

        if (!Settings.System.canWrite(context)) {
            return jsonPermissionNeeded(
                "brightness", op,
                "WRITE_SETTINGS",
                "Modify system settings permission is needed to change brightness directly without opening Settings. Alternatively use global_action 'quick_settings' to adjust slider."
            )
        }

        return when (op) {
            "auto_on" -> {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                jsonOk("brightness", op, JSONObject().put("auto_mode", true), "Auto-brightness enabled directly.")
            }
            "auto_off", "manual" -> {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                jsonOk("brightness", op, JSONObject().put("auto_mode", false), "Manual brightness mode enabled.")
            }
            "set" -> {
                val pct = value ?: return jsonError("brightness", op, "Missing numeric 'value' (1..100 percent).")
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, percentToBrightnessByte(pct))
                val updatedPct = levelToPercent(Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS), 255)
                jsonOk("brightness", op, JSONObject().put("brightness_percent", updatedPct), "Brightness set directly to $updatedPct%.")
            }
            "adjust", "up", "down" -> {
                val delta = when (op) {
                    "up" -> (value ?: 15.0)
                    "down" -> -(value ?: 15.0)
                    else -> value ?: return jsonError("brightness", op, "Missing numeric 'value' delta percent.")
                }
                val targetPct = (curPct + delta).coerceIn(1.0, 100.0)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, percentToBrightnessByte(targetPct))
                val updatedPct = levelToPercent(Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS), 255)
                jsonOk("brightness", op, JSONObject().put("brightness_percent", updatedPct), "Brightness adjusted directly to $updatedPct%.")
            }
            else -> jsonError("brightness", op, "Unsupported brightness operation '$op'. Use: get, set, adjust, up, down, auto_on, auto_off.")
        }
    }

    private fun handleDndDomain(context: Context, op: String, value: Double?, text: String): String {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return jsonError("dnd", op, "NotificationManager unavailable")
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (op == "get" || op == "status") {
            val filter = nm.currentInterruptionFilter
            return jsonOk(
                "dnd", op,
                JSONObject()
                    .put("dnd_active", filter != NotificationManager.INTERRUPTION_FILTER_ALL)
                    .put("interruption_filter", filter)
                    .put("ringer_mode", am?.let { ringerModeLabel(it.ringerMode) } ?: "unknown")
                    .put("policy_access_granted", nm.isNotificationPolicyAccessGranted),
                "DND status read."
            )
        }

        val modeHint = text.trim().lowercase(Locale.ROOT)
        if (modeHint == "vibrate" || op == "vibrate") {
            am?.ringerMode = AudioManager.RINGER_MODE_VIBRATE
            return jsonOk("dnd", op, JSONObject().put("ringer_mode", "vibrate"), "Switched phone to Vibrate mode.")
        }
        if (modeHint == "normal" || op == "normal") {
            am?.ringerMode = AudioManager.RINGER_MODE_NORMAL
            return jsonOk("dnd", op, JSONObject().put("ringer_mode", "normal"), "Switched phone to Normal Ring mode.")
        }

        if (!nm.isNotificationPolicyAccessGranted) {
            return jsonPermissionNeeded(
                "dnd", op,
                "ACCESS_NOTIFICATION_POLICY",
                "Notification Policy access needed to toggle Do Not Disturb / Silent silently. Use global_action 'quick_settings' as safe alternative."
            )
        }
        val filter = when {
            op == "off" || modeHint == "off" || value == 0.0 -> NotificationManager.INTERRUPTION_FILTER_ALL
            op == "alarms" || modeHint == "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            op == "silent" || modeHint == "total" || modeHint == "silent" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
        }
        nm.setInterruptionFilter(filter)
        return jsonOk("dnd", op, JSONObject().put("interruption_filter", filter), "DND filter updated silently.")
    }

    private fun handleVibrateDomain(context: Context, op: String, durationMs: Long, value: Double?): String {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        } ?: return jsonError("vibrate", op, "Vibrator unavailable")

        if (!vibrator.hasVibrator()) {
            return jsonError("vibrate", op, "Device has no vibration motor")
        }
        if (op == "cancel" || op == "stop") {
            vibrator.cancel()
            return jsonOk("vibrate", op, JSONObject().put("cancelled", true), "Vibration stopped.")
        }
        val ms = when {
            durationMs > 0L -> durationMs
            value != null && value > 0 -> value.toLong()
            else -> 260L
        }.coerceIn(40L, 4_000L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(ms)
        }
        return jsonOk("vibrate", op, JSONObject().put("duration_ms", ms), "Vibrated for ${ms}ms.")
    }

    private fun handleMediaDomain(context: Context, op: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return jsonError("media", op, "AudioManager unavailable")
        val keyCode = when (op) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next", "skip_next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev", "skip_previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            else -> return jsonError("media", op, "Unsupported media op '$op'. Use: play, pause, play_pause, next, previous, stop.")
        }
        val now = android.os.SystemClock.uptimeMillis()
        TapMindAgentService.markSyntheticMediaControlWindow()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return jsonOk("media", op, JSONObject().put("dispatched", op), "Media command '$op' dispatched silently.")
    }

    private fun handleSystemInfoDomain(context: Context, op: String): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val batIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else (bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1)
        val statusExtra = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = statusExtra == BatteryManager.BATTERY_STATUS_CHARGING || statusExtra == BatteryManager.BATTERY_STATUS_FULL
        val tempTenths = batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNet = cm?.activeNetwork
        val caps = activeNet?.let { cm.getNetworkCapabilities(it) }
        val networkType = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "connected"
        }

        val stat = StatFs(Environment.getDataDirectory().path)
        val freeStorageGb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)
        val totalStorageGb = (stat.blockCountLong * stat.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)

        val actMgr = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        actMgr?.getMemoryInfo(memInfo)
        val freeRamGb = memInfo.availMem / (1024.0 * 1024.0 * 1024.0)
        val totalRamGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val bandState = TapMindBluetoothBandManager.getInstance(context).refreshState()
        val timeFmt = SimpleDateFormat("hh:mm a, EEEE, dd MMM yyyy", Locale.getDefault())

        val data = JSONObject()
            .put("time_date", timeFmt.format(Date()))
            .put("battery_percent", batteryPct)
            .put("charging", isCharging)
            .put("battery_temp_c", (tempTenths / 10.0))
            .put("network", networkType)
            .put("storage_free_gb", ((freeStorageGb * 10).roundToInt() / 10.0))
            .put("storage_total_gb", ((totalStorageGb * 10).roundToInt() / 10.0))
            .put("ram_free_gb", ((freeRamGb * 10).roundToInt() / 10.0))
            .put("ram_total_gb", ((totalRamGb * 10).roundToInt() / 10.0))
            .put("screen_on", pm?.isInteractive ?: true)
            .put("torch_enabled", lastTorchEnabled)
            .put("band_connected", bandState.isAuthorizedBandConnected)
            .put("band_name", bandState.connectedAudioDeviceName)
        if (am != null) {
            data.put("music_volume_pct", levelToPercent(am.getStreamVolume(AudioManager.STREAM_MUSIC), am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)))
            data.put("ring_volume_pct", levelToPercent(am.getStreamVolume(AudioManager.STREAM_RING), am.getStreamMaxVolume(AudioManager.STREAM_RING).coerceAtLeast(1)))
            data.put("alarm_volume_pct", levelToPercent(am.getStreamVolume(AudioManager.STREAM_ALARM), am.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)))
            data.put("ringer_mode", ringerModeLabel(am.ringerMode))
        }
        return jsonOk("system_info", op.ifBlank { "get" }, data, "Live device telemetry retrieved silently.")
    }

    private fun handleClipboardDomain(context: Context, op: String, text: String): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return jsonError("clipboard", op, "ClipboardManager unavailable")
        return when (op) {
            "set", "copy" -> {
                if (text.isBlank()) return jsonError("clipboard", op, "Missing 'text' to copy.")
                cm.setPrimaryClip(ClipData.newPlainText("TapMind", text))
                jsonOk("clipboard", op, JSONObject().put("length", text.length), "Copied to clipboard silently.")
            }
            "get", "read" -> {
                val value = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                jsonOk("clipboard", op, JSONObject().put("text", value), if (value.isBlank()) "Clipboard is empty." else "Clipboard text read.")
            }
            else -> jsonError("clipboard", op, "Unsupported clipboard op '$op'. Use: get, set.")
        }
    }

    private fun handleNotificationDomain(context: Context, op: String, label: String, text: String): String {
        val title = label.ifBlank { "TapMind Reminder" }
        val body = text.ifBlank { title }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ch = android.app.NotificationChannel(
                ALERT_CHANNEL_ID,
                "TapMind Reminders",
                NotificationManager.IMPORTANCE_HIGH
            )
            nm?.createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        val id = (System.currentTimeMillis() and 0x7FFF_FFFF).toInt().coerceAtLeast(5000)
        return runCatching {
            NotificationManagerCompat.from(context).notify(id, notif)
            jsonOk("notification", op.ifBlank { "post" }, JSONObject().put("notification_id", id).put("title", title), "Posted notification silently.")
        }.getOrElse { err ->
            jsonPermissionNeeded("notification", op, "POST_NOTIFICATIONS", err.message ?: "Notification permission missing")
        }
    }

    private fun handleGlobalActionDomain(a11y: TapMindAccessibilityService?, op: String): String {
        val service = a11y ?: return jsonError("global_action", op, "AccessibilityService is not connected.")
        val mapped = when (op) {
            "back" -> "BACK"
            "home" -> "HOME"
            "recents", "overview" -> "RECENTS"
            "notifications", "notif" -> "NOTIFICATIONS"
            "dismiss_notifications" -> "DISMISS_NOTIFICATIONS"
            "quick_settings", "qs" -> "QUICK_SETTINGS"
            "lock_screen", "lock" -> "LOCK_SCREEN"
            "screenshot" -> "TAKE_SCREENSHOT"
            "split_screen" -> "SPLIT_SCREEN"
            "power_dialog" -> "POWER_DIALOG"
            else -> return jsonError("global_action", op, "Unsupported global action '$op'.")
        }
        val outcome = service.performSystemGlobalKeyAction(mapped)
        val ok = !outcome.startsWith("Failed", ignoreCase = true) && !outcome.startsWith("Unsupported", ignoreCase = true)
        return if (ok) {
            jsonOk("global_action", op, JSONObject().put("action", mapped), outcome)
        } else {
            jsonError("global_action", op, outcome)
        }
    }

    private fun handleTimerAlarmDomain(
        op: String,
        value: Double?,
        durationMs: Long,
        label: String,
        onTimerAction: ((operation: String, seconds: Int, label: String) -> String)?
    ): String {
        val cb = onTimerAction ?: return jsonError("timer_alarm", op, "Timer/Alarm handler unavailable")
        val seconds = when {
            durationMs > 0L -> (durationMs / 1000L).toInt()
            value != null && value > 0 -> value.toInt()
            else -> 0
        }
        val msg = cb(op, seconds, label.ifBlank { "TapMind Timer" })
        return jsonOk("timer_alarm", op, JSONObject().put("seconds", seconds).put("label", label), msg)
    }

    private fun ringerModeLabel(mode: Int): String = when (mode) {
        AudioManager.RINGER_MODE_SILENT -> "silent"
        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
        else -> "normal"
    }

    private fun jsonOk(domain: String, op: String, data: JSONObject, message: String): String {
        return JSONObject()
            .put("status", "ok")
            .put("domain", domain)
            .put("operation", op)
            .put("data", data)
            .put("message", message)
            .toString()
    }

    private fun jsonPermissionNeeded(domain: String, op: String, permission: String, message: String): String {
        return JSONObject()
            .put("status", "permission_needed")
            .put("domain", domain)
            .put("operation", op)
            .put("permission", permission)
            .put("message", message)
            .toString()
    }

    private fun jsonError(domain: String, op: String, message: String): String {
        return JSONObject()
            .put("status", "error")
            .put("domain", domain)
            .put("operation", op)
            .put("message", message)
            .toString()
    }
}
