package com.example.agent

import android.Manifest
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.content.ContextCompat

data class PermissionStatusReport(
    val isAccessibilityEnabled: Boolean,
    val isNotificationEnabled: Boolean,
    val isMicrophoneEnabled: Boolean,
    val isDefaultAssistantEnabled: Boolean,
    val isBluetoothEnabled: Boolean = true,
    val isLocationEnabled: Boolean = false,
    val isOverlayEnabled: Boolean = false,
    val isBatteryOptimizationIgnored: Boolean = false
) {
    val allCoreGranted: Boolean
        get() = isAccessibilityEnabled && isNotificationEnabled && isMicrophoneEnabled

    val allGranted: Boolean
        get() = allCoreGranted && isDefaultAssistantEnabled && (isAccessibilityEnabled || isOverlayEnabled)
}

object PermissionUtils {

    fun checkAllPermissions(context: Context): PermissionStatusReport {
        val accessibilityOn = isAccessibilityServiceEnabled(context)
        val notificationOn = isNotificationPermissionGranted(context)
        val micOn = isMicrophonePermissionGranted(context)
        val assistantOn = isDefaultAssistantEnabled(context)
        val bluetoothOn = isBluetoothPermissionGranted(context)
        val locationOn = isLocationPermissionGranted(context)
        val overlayOn = isOverlayPermissionGranted(context)
        val batteryUnrestricted = isBatteryOptimizationIgnored(context)
        return PermissionStatusReport(
            isAccessibilityEnabled = accessibilityOn,
            isNotificationEnabled = notificationOn,
            isMicrophoneEnabled = micOn,
            isDefaultAssistantEnabled = assistantOn,
            isBluetoothEnabled = bluetoothOn,
            isLocationEnabled = locationOn,
            isOverlayEnabled = overlayOn,
            isBatteryOptimizationIgnored = batteryUnrestricted
        )
    }

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            runCatching { pm?.isIgnoringBatteryOptimizations(context.packageName) == true }.getOrDefault(false)
        } else {
            true
        }
    }

    fun openBatteryOptimizationSettingsDirect(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
                .onFailure { openAppDetailsSettings(context) }
        } else {
            openAppDetailsSettings(context)
        }
    }

    fun isOverlayPermissionGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        } else {
            true
        }
    }

    fun isBluetoothPermissionGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isLocationPermissionGranted(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        if (TapMindAccessibilityService.instance.value != null) {
            return true
        }
        val expectedComponent = ComponentName(context, TapMindAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        return enabledServices.split(':')
            .mapNotNull { ComponentName.unflattenFromString(it) }
            .any { it.packageName == expectedComponent.packageName && it.className == expectedComponent.className }
    }

    fun isNotificationPermissionGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isMicrophonePermissionGranted(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isDefaultAssistantEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            if (roleManager != null &&
                roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT) &&
                roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)
            ) {
                return true
            }
        }
        val currentAssistant = runCatching {
            Settings.Secure.getString(context.contentResolver, "assistant")
        }.getOrNull().orEmpty()
        val currentVoiceService = runCatching {
            Settings.Secure.getString(context.contentResolver, "voice_interaction_service")
        }.getOrNull().orEmpty()
        return currentAssistant.contains(context.packageName, ignoreCase = true) ||
            currentVoiceService.contains(context.packageName, ignoreCase = true)
    }

    fun createAssistantRoleRequestIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                return roleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
            }
        }
        return null
    }

    fun openBluetoothSettingsDirect(context: Context) {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { openAppDetailsSettings(context) }
    }

    fun openDefaultAssistantSettingsDirect(context: Context) {
        val voiceInputIntent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val defaultAppsIntent = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(voiceInputIntent)
        }.onFailure {
            runCatching {
                context.startActivity(defaultAppsIntent)
            }.onFailure {
                openAppDetailsSettings(context)
            }
        }
    }

    fun openAccessibilitySettingsDirect(context: Context) {
        val componentName = ComponentName(context, TapMindAccessibilityService::class.java).flattenToString()
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val bundle = Bundle()
            bundle.putString(":settings:fragment_args_key", componentName)
            putExtra(":settings:fragment_args_key", componentName)
            putExtra(":settings:show_fragment_args", bundle)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
    }

    fun openNotificationSettingsDirect(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            openAppDetailsSettings(context)
        }
    }

    fun openOverlaySettingsDirect(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
                .onFailure { openAppDetailsSettings(context) }
        } else {
            openAppDetailsSettings(context)
        }
    }

    fun getMissingLectureRecordingPermissions(
        context: Context,
        micSource: LectureMicSource
    ): List<String> {
        val missing = mutableListOf<String>()
        if (!isMicrophonePermissionGranted(context)) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !isNotificationPermissionGranted(context)
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            micSource == LectureMicSource.BAND_MIC &&
            !isBluetoothPermissionGranted(context)
        ) {
            missing.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        return missing
    }

    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
