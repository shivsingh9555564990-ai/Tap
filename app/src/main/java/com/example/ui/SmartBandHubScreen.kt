package com.example.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Emergency
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.agent.AgentLiveState
import com.example.agent.BandActivationMode
import com.example.agent.PermissionStatusReport
import com.example.agent.TranslatorDirection
import com.example.band.BluetoothBandState
import com.example.data.NormalMemoryEntity
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindErrorRose
import com.example.ui.theme.TapMindIndigo
import com.example.ui.theme.TapMindSuccessGreen
import com.example.ui.theme.TapMindWarningAmber

@Composable
fun SmartBandHubScreen(
    liveState: AgentLiveState,
    bandState: BluetoothBandState,
    permissionStatus: PermissionStatusReport,
    memories: List<NormalMemoryEntity>,
    guardianName: String,
    guardianPhone: String,
    onRequestBluetoothPermission: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onRefreshBand: () -> Unit,
    onTestBandSpeaker: () -> Unit,
    onBindBandDevice: (name: String, address: String) -> Unit,
    onClearAuthorizedBand: () -> Unit,
    onToggleHardwareLock: (Boolean) -> Unit,
    onSelectActivationMode: (BandActivationMode) -> Unit,
    onSelectTranslatorMode: (TranslatorDirection) -> Unit,
    onStartStudyTimer: (minutes: Int, label: String) -> Unit,
    onCancelStudyTimer: () -> Unit,
    onRunOfflineUtility: () -> Unit,
    onAddMemory: (key: String, value: String) -> Unit,
    onDeleteMemory: (Long) -> Unit,
    onSaveDocumentToVault: (key: String, labelHindi: String, uri: Uri) -> Unit,
    onDeleteDocumentFromVault: (key: String) -> Unit,
    onSaveGuardian: (name: String, phone: String) -> Unit,
    onTriggerSos: () -> Unit,
    onClearFeedback: () -> Unit
) {
    var memoryKey by remember { mutableStateOf("") }
    var memoryValue by remember { mutableStateOf("") }
    var docLabelInput by remember { mutableStateOf("") }
    var pendingDocKey by remember { mutableStateOf("document") }
    var pendingDocLabel by remember { mutableStateOf("Document") }
    var editGuardianName by remember(guardianName) { mutableStateOf(guardianName) }
    var editGuardianPhone by remember(guardianPhone) { mutableStateOf(guardianPhone) }

    val vaultDocPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            onSaveDocumentToVault(pendingDocKey, pendingDocLabel, uri)
            docLabelInput = ""
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("smart_band_hub_screen"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 0. Live Action Feedback Banner (Shows immediate real result for Offline Check, SOS, Band Test, Save, Vault)
        if (liveState.lastBandHubFeedback.isNotBlank()) {
            item(key = "band_hub_live_feedback") {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = TapMindCyan.copy(alpha = 0.14f),
                    border = BorderStroke(1.2.dp, TapMindCyan.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("band_hub_feedback_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = liveState.lastBandHubFeedback,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = onClearFeedback,
                            modifier = Modifier
                                .size(32.dp)
                                .testTag("dismiss_band_feedback_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss feedback",
                                tint = TapMindCyan,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }

        // 1. Hardware-Locked M3 Smart Band & Zero-Phone-Speaker Status
        item {
            val isConnected = bandState.isAuthorizedBandConnected
            val accent = if (isConnected) TapMindSuccessGreen else TapMindErrorRose
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.2.dp, accent.copy(alpha = 0.55f))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(accent.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isConnected) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                                    contentDescription = "Smart Band Bluetooth status",
                                    tint = accent
                                )
                            }
                            Column {
                                Text(
                                    text = "TapMind Smart Band (M3)",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = bandState.statusSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = accent
                                )
                            }
                        }
                        IconButton(
                            onClick = onRefreshBand,
                            modifier = Modifier.testTag("band_refresh_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Refresh Bluetooth Band status",
                                tint = TapMindCyan
                            )
                        }
                    }

                    // Strict Zero Phone Speaker Guarantee Badge
                    Surface(
                        color = TapMindCyan.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.35f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Headphones,
                                contentDescription = null,
                                tint = TapMindCyan,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Strict Band-Only Audio Active: Phone speaker is permanently blocked. Voice plays ONLY through your Bluetooth Smart Band.",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    // Hardware Lock Toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Band Hardware Lock",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (bandState.authorizedBandName.isNotBlank()) {
                                    "Bound to: ${bandState.authorizedBandName} (${bandState.authorizedBandAddress})"
                                } else {
                                    "Lock Normal Band AI to your paired M3 Speaker"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = bandState.hardwareLockEnabled,
                            onCheckedChange = onToggleHardwareLock,
                            modifier = Modifier.testTag("hardware_lock_switch")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!permissionStatus.isBluetoothEnabled) {
                            Button(
                                onClick = onRequestBluetoothPermission,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("grant_bluetooth_button"),
                                colors = ButtonDefaults.buttonColors(containerColor = TapMindCyan)
                            ) {
                                Text("Grant Bluetooth", color = Color(0xFF080D1A), fontWeight = FontWeight.Bold)
                            }
                        }
                        OutlinedButton(
                            onClick = onOpenBluetoothSettings,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("open_bt_settings_button")
                        ) {
                            Text("Pair M3 in Settings")
                        }
                        if (bandState.authorizedBandName.isNotBlank()) {
                            OutlinedButton(
                                onClick = onClearAuthorizedBand,
                                modifier = Modifier.testTag("unbind_band_button")
                            ) {
                                Text("Unbind")
                            }
                        }
                    }

                    // Real Band-Only Audio Test Button (Verifies Bluetooth output & zero phone speaker leak)
                    OutlinedButton(
                        onClick = onTestBandSpeaker,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("test_band_speaker_button"),
                        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.55f))
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = null,
                            tint = TapMindCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (bandState.isAuthorizedBandConnected) {
                                "Test Smart Band Audio Output"
                            } else {
                                "Verify Band Audio Gate (Phone Speaker Muted)"
                            },
                            color = TapMindCyan,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    if (bandState.pairedDevices.isNotEmpty()) {
                        Text(
                            text = "Paired Bluetooth Devices (Tap to Bind M3 Band)",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            bandState.pairedDevices.take(6).forEach { device ->
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { onBindBandDevice(device.name, device.address) }
                                        .testTag("paired_bt_${device.address}"),
                                    color = if (device.isAuthorized) {
                                        TapMindSuccessGreen.copy(alpha = 0.14f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                                    },
                                    border = BorderStroke(
                                        1.dp,
                                        if (device.isAuthorized) TapMindSuccessGreen else MaterialTheme.colorScheme.outlineVariant
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = device.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = buildString {
                                                    append(device.address)
                                                    if (device.isConnectedNow) append(" • Connected")
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (device.isConnectedNow) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        if (device.isAuthorized) {
                                            Icon(
                                                imageVector = Icons.Default.CheckCircle,
                                                contentDescription = "Bound Band",
                                                tint = TapMindSuccessGreen,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Default.Lock,
                                                contentDescription = "Bind this Band",
                                                tint = TapMindCyan,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. 3 Flexible Activation Modes
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Band Activation Mode",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Choose how you wake TapMind while your phone stays locked in your pocket.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        BandActivationMode.entries.forEach { mode ->
                            val selected = liveState.activationMode == mode
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    if ((mode == BandActivationMode.WAKE_WORD || mode == BandActivationMode.ALWAYS_ON_LIVE) &&
                                        !permissionStatus.isMicrophoneEnabled
                                    ) {
                                        onRequestMicPermission()
                                    }
                                    onSelectActivationMode(mode)
                                },
                                label = {
                                    Text(
                                        text = mode.title,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("activation_mode_${mode.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        }

        // 3. Pocket Utilities: Live Translator, Study Timer, Offline Utility
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Translator
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Translate, contentDescription = null, tint = TapMindCyan)
                        Text(
                            text = "Hindi ↔ English Live Translator",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TranslatorDirection.entries.forEach { dir ->
                            FilterChip(
                                selected = liveState.translatorMode == dir,
                                onClick = { onSelectTranslatorMode(dir) },
                                label = { Text(dir.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("translator_${dir.name.lowercase()}")
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(2.dp))

                    // Study Timer
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Timer, contentDescription = null, tint = TapMindWarningAmber)
                        Text(
                            text = "Voice Study Timer & Band Alert",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (liveState.activeTimerRemainingSec > 0) {
                        val m = liveState.activeTimerRemainingSec / 60
                        val s = liveState.activeTimerRemainingSec % 60
                        Surface(
                            color = TapMindWarningAmber.copy(alpha = 0.15f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "⏱️ ${liveState.activeTimerLabel}: %02d:%02d".format(m, s),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = TapMindWarningAmber,
                                    fontWeight = FontWeight.Bold
                                )
                                OutlinedButton(
                                    onClick = onCancelStudyTimer,
                                    modifier = Modifier.testTag("cancel_study_timer_button")
                                ) {
                                    Text("Cancel")
                                }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(5 to "5m", 15 to "15m", 25 to "25m", 45 to "45m").forEach { (mins, lbl) ->
                                OutlinedButton(
                                    onClick = { onStartStudyTimer(mins, "$lbl Study Timer") },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("timer_preset_${mins}m"),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                                ) {
                                    Text(lbl)
                                }
                            }
                        }
                    }

                    // Offline Quick Utility
                    OutlinedButton(
                        onClick = onRunOfflineUtility,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("offline_utility_button")
                    ) {
                        Icon(Icons.Default.WifiOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Offline Check: Time, Date, Battery & Band")
                    }
                }
            }
        }

        // 4. Long-Term Personal Memory Vault
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Psychology, contentDescription = null, tint = TapMindIndigo)
                        Text(
                            text = "Long-Term Personal Memory (${memories.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = "Normal AI remembers your name, exam/class, goals, and study preferences permanently.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = memoryKey,
                            onValueChange = { memoryKey = it },
                            label = { Text("Topic") },
                            placeholder = { Text("Exam") },
                            singleLine = true,
                            modifier = Modifier
                                .weight(0.42f)
                                .testTag("memory_key_input")
                        )
                        OutlinedTextField(
                            value = memoryValue,
                            onValueChange = { memoryValue = it },
                            label = { Text("Fact") },
                            placeholder = { Text("NEET 2026") },
                            singleLine = true,
                            modifier = Modifier
                                .weight(0.58f)
                                .testTag("memory_value_input")
                        )
                    }
                    Button(
                        onClick = {
                            if (memoryKey.isNotBlank() && memoryValue.isNotBlank()) {
                                onAddMemory(memoryKey, memoryValue)
                                memoryKey = ""
                                memoryValue = ""
                            }
                        },
                        enabled = memoryKey.isNotBlank() && memoryValue.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("save_memory_button")
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Save to Long-Term Memory")
                    }
                }
            }
        }

        if (memories.isNotEmpty()) {
            items(memories, key = { it.id }) { mem ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = mem.factKey,
                                style = MaterialTheme.typography.labelLarge,
                                color = TapMindCyan,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = mem.factValue,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        IconButton(
                            onClick = { onDeleteMemory(mem.id) },
                            modifier = Modifier.testTag("delete_memory_${mem.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = "Delete memory",
                                tint = TapMindErrorRose
                            )
                        }
                    }
                }
            }
        }

        // 4b. Permanent Saved Document Vault (Pre-Task Auto-Reuse — Zero Repeated Asking!)
        item(key = "saved_document_vault_card") {
            val savedDocsList = liveState.savedDocuments.values.toList()
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Description, contentDescription = null, tint = TapMindCyan)
                        Text(
                            text = "Saved Document Vault (${savedDocsList.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = "Documents saved here (Aadhaar, PAN, Photo, Resume, PDF) are permanently stored locally so AI never asks you twice before starting a task.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = docLabelInput,
                            onValueChange = { docLabelInput = it },
                            label = { Text("Document Name (e.g. Aadhaar / Resume)") },
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("vault_doc_label_input")
                        )
                        Button(
                            onClick = {
                                val label = docLabelInput.trim().ifBlank { "Saved Document" }
                                pendingDocLabel = label
                                pendingDocKey = label.lowercase().replace(Regex("[^a-z0-9]+"), "_")
                                vaultDocPickerLauncher.launch(arrayOf("image/*", "application/pdf", "*/*"))
                            },
                            modifier = Modifier.testTag("add_vault_doc_button"),
                            colors = ButtonDefaults.buttonColors(containerColor = TapMindCyan)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AttachFile,
                                contentDescription = "Pick document",
                                tint = Color(0xFF080D1A),
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Add", color = Color(0xFF080D1A), fontWeight = FontWeight.Bold)
                        }
                    }
                    // Quick 1-tap document vault buttons
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("aadhaar" to "Aadhaar", "pan_card" to "PAN", "passport_photo" to "Photo", "resume" to "Resume").forEach { (key, title) ->
                            OutlinedButton(
                                onClick = {
                                    pendingDocKey = key
                                    pendingDocLabel = title
                                    vaultDocPickerLauncher.launch(arrayOf("image/*", "application/pdf", "*/*"))
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("quick_vault_$key")
                            ) {
                                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }

                    if (savedDocsList.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            savedDocsList.forEach { doc ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                    border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.35f))
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "📄 ${doc.labelHindi}",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = TapMindCyan,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = doc.displayName,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        IconButton(
                                            onClick = { onDeleteDocumentFromVault(doc.key) },
                                            modifier = Modifier.testTag("delete_vault_doc_${doc.key}")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.DeleteOutline,
                                                contentDescription = "Delete saved document",
                                                tint = TapMindErrorRose
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 5. Emergency SOS Guardian Setup & 1-Tap Trigger
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, TapMindErrorRose.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Emergency, contentDescription = null, tint = TapMindErrorRose)
                        Text(
                            text = "Emergency SOS Trigger",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = TapMindErrorRose
                        )
                    }
                    Text(
                        text = "Say \"Emergency SOS\" on your Band or tap below to open a pre-filled SOS alert with your live GPS location link.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = editGuardianName,
                        onValueChange = { editGuardianName = it },
                        label = { Text("Guardian Name") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("sos_guardian_name_input")
                    )
                    OutlinedTextField(
                        value = editGuardianPhone,
                        onValueChange = { editGuardianPhone = it },
                        label = { Text("Guardian Phone Number") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("sos_guardian_phone_input")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onSaveGuardian(editGuardianName, editGuardianPhone) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("save_guardian_button")
                        ) {
                            Text("Save Contact")
                        }
                        if (!permissionStatus.isLocationEnabled) {
                            OutlinedButton(
                                onClick = onRequestLocationPermission,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("grant_location_button")
                            ) {
                                Text("Enable GPS")
                            }
                        }
                    }
                    Button(
                        onClick = onTriggerSos,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("trigger_sos_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = TapMindErrorRose)
                    ) {
                        Icon(Icons.Default.Emergency, contentDescription = null, tint = Color.White)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Trigger Emergency SOS Now", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
