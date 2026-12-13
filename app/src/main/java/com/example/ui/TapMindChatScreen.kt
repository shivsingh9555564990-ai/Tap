package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.agent.AgentLiveState
import com.example.agent.AgentRunStatus
import com.example.agent.PermissionStatusReport
import com.example.agent.PermissionUtils
import com.example.ai.MaleVoicePlaybackState
import com.example.ai.UpfrontInputFieldSpec
import com.example.data.ChatMessageEntity
import com.example.data.ChatSessionEntity
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import com.example.agent.TapMindAppMode
import com.example.agent.TranslatorDirection
import com.example.band.BluetoothBandState
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindErrorRose
import com.example.ui.theme.TapMindIndigo
import com.example.ui.theme.TapMindSuccessGreen
import com.example.ui.theme.TapMindWarningAmber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class TapMindNavTab(val label: String) {
    TASK_AGENT("Task"),
    NORMAL_AI("Normal AI"),
    NOTES_PDF("Notes PDF"),
    BAND_HUB("Band Hub")
}

@Composable
fun TapMindChatScreen(
    viewModel: ChatViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val taskMessages by viewModel.taskMessages.collectAsStateWithLifecycle()
    val taskSessions by viewModel.taskSessions.collectAsStateWithLifecycle()
    val activeTaskSessionId by viewModel.activeTaskSessionId.collectAsStateWithLifecycle()
    val normalMessages by viewModel.normalMessages.collectAsStateWithLifecycle()
    val normalSessions by viewModel.normalSessions.collectAsStateWithLifecycle()
    val activeNormalSessionId by viewModel.activeNormalSessionId.collectAsStateWithLifecycle()
    val memories by viewModel.memories.collectAsStateWithLifecycle()
    val lectureNotes by viewModel.lectureNotes.collectAsStateWithLifecycle()
    val liveState by viewModel.agentLiveState.collectAsStateWithLifecycle()
    val bandState by viewModel.bandState.collectAsStateWithLifecycle()
    val maleVoiceState by viewModel.maleVoiceState.collectAsStateWithLifecycle()
    val permissionStatus by viewModel.permissionStatus.collectAsStateWithLifecycle()
    val inputText by viewModel.inputText.collectAsStateWithLifecycle()
    val providerConfig by viewModel.providerConfig.collectAsStateWithLifecycle()
    val fetchedModelsByProvider by viewModel.fetchedModelsByProvider.collectAsStateWithLifecycle()
    val isFetchingModels by viewModel.isFetchingModels.collectAsStateWithLifecycle()
    val providerStatusMessage by viewModel.providerStatusMessage.collectAsStateWithLifecycle()
    val guardianName by viewModel.guardianName.collectAsStateWithLifecycle()
    val guardianPhone by viewModel.guardianPhone.collectAsStateWithLifecycle()

    var showProviderSheet by remember { mutableStateOf(false) }
    var showChatSessionsSheet by remember { mutableStateOf(false) }
    // Open directly on Normal AI tab so Voice-First Gemini Live WebSocket is ready to test right away
    var activeTab by remember { mutableStateOf(TapMindNavTab.NORMAL_AI) }

    val isNormalTab = activeTab == TapMindNavTab.NORMAL_AI
    val displayedMessages = if (isNormalTab) normalMessages else taskMessages
    val displayedSessions = if (isNormalTab) normalSessions else taskSessions
    val displayedSessionId = if (isNormalTab) activeNormalSessionId else activeTaskSessionId

    // Separate LazyListState per mode prevents stale scroll offsets / blank viewports on tab switches
    val normalListState = rememberLazyListState()
    val taskListState = rememberLazyListState()
    val activeListState = if (isNormalTab) normalListState else taskListState
    var scrollToBottomJob by remember { mutableStateOf<Job?>(null) }
    var lastScrollBtnClickMs by remember { mutableStateOf(0L) }

    // Automatically follow AI Auto-Intent Routing between Task Mode and Normal AI Mode
    LaunchedEffect(liveState.activeAppMode) {
        if (activeTab == TapMindNavTab.TASK_AGENT || activeTab == TapMindNavTab.NORMAL_AI) {
            when (liveState.activeAppMode) {
                TapMindAppMode.TASK_MODE -> activeTab = TapMindNavTab.TASK_AGENT
                TapMindAppMode.NORMAL_MODE -> activeTab = TapMindNavTab.NORMAL_AI
                TapMindAppMode.AUTO_MODE -> Unit
            }
        }
    }

    BackHandler(enabled = activeTab != TapMindNavTab.NORMAL_AI) {
        activeTab = TapMindNavTab.NORMAL_AI
        viewModel.selectAppMode(TapMindAppMode.NORMAL_MODE)
    }

    // Re-check all permissions & Bluetooth band connection on resume
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissions()
                viewModel.refreshBandState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshPermissions()
        if (!granted) {
            PermissionUtils.openNotificationSettingsDirect(context)
        }
    }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshPermissions()
        viewModel.refreshBandState()
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshPermissions()
    }

    var pendingEnableWakeWordAfterMicGrant by remember { mutableStateOf(false) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshPermissions()
        if (granted && pendingEnableWakeWordAfterMicGrant) {
            pendingEnableWakeWordAfterMicGrant = false
            if (!liveState.isHeyMindWakeWordEnabled) {
                viewModel.toggleHeyMindWakeWord()
            }
        } else {
            pendingEnableWakeWordAfterMicGrant = false
            if (!granted) {
                PermissionUtils.openAppDetailsSettings(context)
            }
        }
    }

    val assistantRoleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshPermissions()
        if (!PermissionUtils.isDefaultAssistantEnabled(context)) {
            PermissionUtils.openDefaultAssistantSettingsDirect(context)
        }
    }

    // Built-in Android Speech-to-Text launcher for manual mic button in chat bar
    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                viewModel.sendUnifiedCommand(spoken)
            }
        }
    }

    val coroutineScope = rememberCoroutineScope()

    // Safe auto-scroll to latest message without colliding with manual down-arrow taps
    LaunchedEffect(displayedSessionId, activeTab) {
        scrollToBottomJob?.cancel()
        if (displayedMessages.isNotEmpty()) {
            val targetIdx = (displayedMessages.size - 1).coerceAtLeast(0)
            runCatching { activeListState.scrollToItem(targetIdx) }
        }
    }

    LaunchedEffect(displayedMessages.size) {
        if (displayedMessages.isNotEmpty() && scrollToBottomJob?.isActive != true) {
            val targetIdx = (displayedMessages.size - 1).coerceAtLeast(0)
            runCatching { activeListState.scrollToItem(targetIdx) }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TapMindTopHeader(
                liveState = liveState,
                permissionStatus = permissionStatus,
                sessionsCount = displayedSessions.size,
                onNewChat = { viewModel.startNewChatForMode(isNormal = isNormalTab) },
                onOpenChatSessions = { showChatSessionsSheet = true },
                onOpenProviderSettings = {
                    viewModel.clearProviderStatusMessage()
                    showProviderSheet = true
                },
                onToggleMute = { viewModel.toggleVoiceMute() }
            )
        },
        bottomBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (activeTab == TapMindNavTab.TASK_AGENT || activeTab == TapMindNavTab.NORMAL_AI) {
                    val isNormalLocked = activeTab == TapMindNavTab.NORMAL_AI && !bandState.isAppUnlockedForBand
                    val isAiRunning = liveState.status == AgentRunStatus.RUNNING ||
                        liveState.status == AgentRunStatus.PLANNING ||
                        liveState.status == AgentRunStatus.ASKING_USER_VOICE ||
                        liveState.isNormalAiResponding ||
                        liveState.liveGoogleSearchStatus.isNotBlank()
                    TapMindChatInputBar(
                        inputText = inputText,
                        isListeningVoice = liveState.isListeningVoice,
                        isAiRunning = isAiRunning,
                        isNormalMode = activeTab == TapMindNavTab.NORMAL_AI,
                        isLockedByBand = isNormalLocked,
                        onInputChanged = viewModel::updateInputText,
                        onSendClick = {
                            if (!permissionStatus.isNotificationEnabled &&
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                            ) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            viewModel.sendUnifiedCommand()
                        },
                        onStopAiClick = {
                            if (liveState.status == AgentRunStatus.RUNNING ||
                                liveState.status == AgentRunStatus.PLANNING ||
                                liveState.status == AgentRunStatus.ASKING_USER_VOICE
                            ) {
                                viewModel.stopAgent()
                            }
                        },
                        onMicClick = {
                            if (!permissionStatus.isMicrophoneEnabled) {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else if (activeTab == TapMindNavTab.NORMAL_AI) {
                                viewModel.triggerNormalVoiceTurn()
                            } else {
                                val voiceIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                    putExtra(
                                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                                    )
                                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                                    putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                                    putExtra(RecognizerIntent.EXTRA_PROMPT, "बोलिए TapMind को क्या करना है...")
                                }
                                runCatching { voiceLauncher.launch(voiceIntent) }.onFailure {
                                    viewModel.triggerVoiceListenNow()
                                }
                            }
                        }
                    )
                }

                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 4.dp
                ) {
                    NavigationBarItem(
                        selected = activeTab == TapMindNavTab.TASK_AGENT,
                        onClick = {
                            activeTab = TapMindNavTab.TASK_AGENT
                            viewModel.selectAppMode(TapMindAppMode.TASK_MODE)
                        },
                        icon = { Icon(Icons.Default.TouchApp, contentDescription = "Task Mode") },
                        label = { Text("Task") },
                        modifier = Modifier.testTag("nav_tab_task")
                    )
                    NavigationBarItem(
                        selected = activeTab == TapMindNavTab.NORMAL_AI,
                        onClick = {
                            activeTab = TapMindNavTab.NORMAL_AI
                            viewModel.selectAppMode(TapMindAppMode.NORMAL_MODE)
                        },
                        icon = { Icon(Icons.Default.SmartToy, contentDescription = "Normal Band AI") },
                        label = { Text("Normal AI") },
                        modifier = Modifier.testTag("nav_tab_normal_ai")
                    )
                    NavigationBarItem(
                        selected = activeTab == TapMindNavTab.NOTES_PDF,
                        onClick = { activeTab = TapMindNavTab.NOTES_PDF },
                        icon = { Icon(Icons.Default.Description, contentDescription = "Notes PDF") },
                        label = { Text("Notes PDF") },
                        modifier = Modifier.testTag("nav_tab_notes_pdf")
                    )
                    NavigationBarItem(
                        selected = activeTab == TapMindNavTab.BAND_HUB,
                        onClick = {
                            activeTab = TapMindNavTab.BAND_HUB
                            viewModel.refreshBandState()
                        },
                        icon = {
                            Icon(
                                imageVector = if (bandState.isAuthorizedBandConnected) {
                                    Icons.Default.BluetoothConnected
                                } else {
                                    Icons.Default.Headphones
                                },
                                contentDescription = "Smart Band Hub"
                            )
                        },
                        label = { Text("Band Hub") },
                        modifier = Modifier.testTag("nav_tab_band_hub")
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Persistent Bluetooth Smart Band & Zero-Phone-Speaker Status Strip
            SmartBandStatusStrip(
                bandState = bandState,
                liveState = liveState,
                onOpenBandHub = {
                    activeTab = TapMindNavTab.BAND_HUB
                    viewModel.refreshBandState()
                }
            )

            when (activeTab) {
                TapMindNavTab.BAND_HUB -> {
                    SmartBandHubScreen(
                        liveState = liveState,
                        bandState = bandState,
                        permissionStatus = permissionStatus,
                        memories = memories,
                        guardianName = guardianName,
                        guardianPhone = guardianPhone,
                        onRequestBluetoothPermission = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                bluetoothPermissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.BLUETOOTH_CONNECT,
                                        Manifest.permission.BLUETOOTH_SCAN
                                    )
                                )
                            }
                        },
                        onRequestLocationPermission = {
                            locationPermissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        },
                        onRequestMicPermission = {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        },
                        onOpenBluetoothSettings = { PermissionUtils.openBluetoothSettingsDirect(context) },
                        onRefreshBand = { viewModel.refreshBandState() },
                        onTestBandSpeaker = { viewModel.testBandSpeakerAudio() },
                        onBindBandDevice = { name, addr -> viewModel.bindAuthorizedBand(name, addr) },
                        onClearAuthorizedBand = { viewModel.clearAuthorizedBand() },
                        onToggleHardwareLock = { viewModel.setHardwareLockEnabled(it) },
                        onSelectActivationMode = { viewModel.selectActivationMode(it) },
                        onSelectTranslatorMode = { viewModel.selectTranslatorMode(it) },
                        onStartStudyTimer = { mins, lbl -> viewModel.startStudyTimer(mins, lbl) },
                        onCancelStudyTimer = { viewModel.cancelStudyTimer() },
                        onRunOfflineUtility = { viewModel.runOfflineUtilityCheck() },
                        onAddMemory = { k, v -> viewModel.addPersonalMemory(k, v) },
                        onDeleteMemory = { viewModel.deletePersonalMemory(it) },
                        onSaveDocumentToVault = { key, label, uri -> viewModel.saveDocumentToVault(key, label, uri) },
                        onDeleteDocumentFromVault = { key -> viewModel.removeDocumentFromVault(key) },
                        onSaveGuardian = { n, p -> viewModel.saveGuardianContact(n, p) },
                        onTriggerSos = { viewModel.triggerEmergencySos() },
                        onClearFeedback = { viewModel.clearBandHubFeedback() }
                    )
                }

                TapMindNavTab.NOTES_PDF -> {
                    NotesPdfScreen(
                        liveState = liveState,
                        lectureNotes = lectureNotes,
                        onSelectMicSource = { viewModel.selectLectureMicSource(it) },
                        onStartRecording = {
                            if (!permissionStatus.isMicrophoneEnabled) {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                viewModel.startLectureRecording()
                            }
                        },
                        onStopRecording = { viewModel.stopLectureRecordingAndGeneratePdf() },
                        onReadNoteOnBand = { viewModel.readNoteAloudOnBand(it) },
                        onDeleteNote = { viewModel.deleteLectureNote(it) }
                    )
                }

                TapMindNavTab.TASK_AGENT, TapMindNavTab.NORMAL_AI -> {
                    if (activeTab == TapMindNavTab.TASK_AGENT) {
                        // 1. Live Permission Check & Direct Settings Redirect Banner
                        AnimatedVisibility(
                            visible = !permissionStatus.allGranted,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            PermissionRedirectBanner(
                                permissionStatus = permissionStatus,
                                onEnableAccessibility = {
                                    PermissionUtils.openAccessibilitySettingsDirect(context)
                                },
                                onEnableNotifications = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        PermissionUtils.openNotificationSettingsDirect(context)
                                    }
                                },
                                onEnableMicrophone = {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                },
                                onEnableDefaultAssistant = {
                                    val roleIntent = PermissionUtils.createAssistantRoleRequestIntent(context)
                                    if (roleIntent != null) {
                                        runCatching { assistantRoleLauncher.launch(roleIntent) }.onFailure {
                                            PermissionUtils.openDefaultAssistantSettingsDirect(context)
                                        }
                                    } else {
                                        PermissionUtils.openDefaultAssistantSettingsDirect(context)
                                    }
                                }
                            )
                        }
                    }

                    // 1b. AI Auto-Intent Routing Strip (Zero Hardcoding — Task vs Normal)
                    AutoIntentRoutingStrip(
                        isEnabled = liveState.isAutoIntentRoutingEnabled,
                        lastDecision = liveState.lastAutoRouteDecision,
                        onToggle = { viewModel.setAutoIntentRoutingEnabled(!liveState.isAutoIntentRoutingEnabled) }
                    )

                    // 1c. Voice-First Persistent Gemini Live WebSocket Hero Card (100% Parity in BOTH Normal AI & Task Mode)
                    if (activeTab == TapMindNavTab.NORMAL_AI) {
                        NormalLiveVoiceHeroCard(
                            liveState = liveState,
                            isLockedByBand = !bandState.isAppUnlockedForBand,
                            onConnectLiveVoice = {
                                if (!permissionStatus.isMicrophoneEnabled) {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else {
                                    viewModel.connectNormalLiveVoiceSession(startVoiceLoop = true)
                                }
                            },
                            onDisconnectLive = { viewModel.disconnectNormalLiveVoiceSession() }
                        )
                    } else if (activeTab == TapMindNavTab.TASK_AGENT) {
                        TaskLiveVoiceHeroCard(
                            liveState = liveState,
                            onConnectLiveTask = {
                                if (!permissionStatus.isMicrophoneEnabled) {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else {
                                    viewModel.connectTaskLiveVoiceSession(startVoiceLoop = true)
                                }
                            },
                            onDisconnectLiveTask = { viewModel.disconnectTaskLiveVoiceSession() }
                        )
                    }

                    // 1c-2. Real-Time Live Google Search Status Pill (Active in BOTH Normal AI & Task Mode)
                    AnimatedVisibility(
                        visible = liveState.liveGoogleSearchStatus.isNotBlank(),
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        LiveGoogleSearchStatusBanner(statusText = liveState.liveGoogleSearchStatus)
                    }

                    // 1d. "Hey TapMind" Hands-Free Wake Word Control Strip
                    HeyMindWakeWordStrip(
                        isEnabled = liveState.isHeyMindWakeWordEnabled,
                        isActivelyListening = liveState.isWakeWordListening,
                        onToggle = {
                            if (!permissionStatus.isMicrophoneEnabled) {
                                pendingEnableWakeWordAfterMicGrant = true
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                viewModel.toggleHeyMindWakeWord()
                            }
                        }
                    )

                    // 1e. Band Hardware Lock Banner in Normal AI Mode when Hardware Lock is explicitly ON & Band disconnected
                    AnimatedVisibility(
                        visible = activeTab == TapMindNavTab.NORMAL_AI && !bandState.isAppUnlockedForBand
                    ) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = TapMindErrorRose.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, TapMindErrorRose.copy(alpha = 0.5f))
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Default.Lock, contentDescription = null, tint = TapMindErrorRose)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Smart Band Locked • Connect M3 Speaker",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = TapMindErrorRose,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "Hardware Lock is ON. Connect your Bluetooth Band or disable Hardware Lock in Band Hub.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                OutlinedButton(
                                    onClick = { activeTab = TapMindNavTab.BAND_HUB },
                                    modifier = Modifier.testTag("unlock_band_hub_cta")
                                ) {
                                    Text("Band Hub")
                                }
                            }
                        }
                    }

                    // In-chat LiveExecutionBanner removed per user request for clean chat UX:
                    // Send button now spins like modern AI bots while running, and OS Notification/HUD Bar
                    // continues handling Pause/Resume/Stop/Mic while the bot automates apps like YouTube/Chrome!

                    // 2b. Upfront Required User Inputs Card
                    AnimatedVisibility(
                        visible = liveState.pendingUpfrontInputs != null,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        val prompt = liveState.pendingUpfrontInputs
                        if (prompt != null) {
                            UpfrontTaskInputsBanner(
                                promptTitleHindi = prompt.promptTitleHindi,
                                fields = prompt.fields,
                                onAttachDocumentUri = { key, labelHindi, uri ->
                                    val saved = viewModel.saveDocumentToVault(key, labelHindi, uri)
                                    saved?.let { "SAVED_DOCUMENT: ${it.displayName} (${it.mimeType}) | file=${it.localFilePath}" }
                                },
                                onSubmitFields = { filledMap ->
                                    viewModel.submitUpfrontInputs(filledMap)
                                }
                            )
                        }
                    }

                    // 3. Strictly Isolated Chat Area (Task Agent History vs Normal AI History)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        if (displayedMessages.isEmpty() && liveState.normalLivePartialTranscript.isBlank()) {
                            EmptyChatWelcomeState(
                                onQuickPromptClick = { quickCommand ->
                                    viewModel.sendUnifiedCommand(quickCommand)
                                }
                            )
                        } else {
                            LazyColumn(
                                state = activeListState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag(if (isNormalTab) "normal_chat_messages_list" else "chat_messages_list"),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                items(displayedMessages, key = { it.id }) { msg ->
                                    ChatMessageItem(
                                        message = msg,
                                        maleVoiceState = maleVoiceState,
                                        onToggleSpeakMaleVoice = { id, text ->
                                            viewModel.toggleSpeakMessageWithGeminiMaleVoice(id, text)
                                        },
                                        onRunSuggestedTask = { nextTask ->
                                            viewModel.sendUnifiedCommand(nextTask)
                                        }
                                    )
                                }
                                if (isNormalTab && liveState.normalLivePartialTranscript.isNotBlank()) {
                                    item(key = "live_streaming_preview") {
                                        Surface(
                                            shape = RoundedCornerShape(16.dp),
                                            color = TapMindCyan.copy(alpha = 0.12f),
                                            border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.45f)),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Text(
                                                    text = "⚡ LIVE STREAMING (${liveState.normalLiveWsModel.ifBlank { "Gemini Live" }})",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = TapMindCyan,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                Text(
                                                    text = liveState.normalLivePartialTranscript,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Modern AI-Style Floating Scroll-to-Bottom Down-Arrow Button (Glitch-Proof on Rapid Taps!)
                            val showScrollToBottom by remember(displayedMessages.size, activeListState) {
                                derivedStateOf {
                                    displayedMessages.isNotEmpty() && activeListState.canScrollForward
                                }
                            }
                            androidx.compose.animation.AnimatedVisibility(
                                visible = showScrollToBottom,
                                enter = fadeIn() + scaleIn(initialScale = 0.85f),
                                exit = fadeOut() + scaleOut(targetScale = 0.85f),
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 16.dp, bottom = 14.dp)
                            ) {
                                SmallFloatingActionButton(
                                    onClick = {
                                        val now = System.currentTimeMillis()
                                        val isRapidRepeatTap = (now - lastScrollBtnClickMs) < 450L
                                        lastScrollBtnClickMs = now
                                        scrollToBottomJob?.cancel()
                                        scrollToBottomJob = coroutineScope.launch {
                                            try {
                                                val total = activeListState.layoutInfo.totalItemsCount
                                                    .takeIf { it > 0 } ?: displayedMessages.size
                                                val targetIdx = (total - 1).coerceAtLeast(0)
                                                if (isRapidRepeatTap) {
                                                    // Instant non-canceling snap prevents blank viewport on rapid taps
                                                    activeListState.scrollToItem(index = targetIdx, scrollOffset = 0)
                                                } else {
                                                    activeListState.animateScrollToItem(index = targetIdx, scrollOffset = 0)
                                                }
                                            } catch (_: CancellationException) {
                                                // Safe cancellation when user taps again or switches tab
                                            }
                                        }
                                    },
                                    shape = CircleShape,
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = TapMindCyan,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .border(1.2.dp, TapMindCyan.copy(alpha = 0.65f), CircleShape)
                                        .testTag("scroll_to_bottom_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowDown,
                                        contentDescription = "Scroll to latest message",
                                        modifier = Modifier.size(26.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showProviderSheet) {
        AiProviderSettingsSheet(
            currentConfig = providerConfig,
            fetchedModelsByProvider = fetchedModelsByProvider,
            isFetchingModels = isFetchingModels,
            statusMessage = providerStatusMessage,
            onFetchModels = { draft, targetMode -> viewModel.fetchModelsForDraft(draft, targetMode) },
            onSaveAndRunDirect = { updated -> viewModel.saveProviderConfigAndRunDirect(updated) },
            onDismiss = { showProviderSheet = false }
        )
    }

    if (showChatSessionsSheet) {
        ChatSessionsHistorySheet(
            sheetTitle = if (isNormalTab) "Normal AI History" else "Task Mode History",
            sheetSubtitle = if (isNormalTab) {
                "Normal Live AI ki alag history (Task Mode se 100% separate)"
            } else {
                "Mobile Automation Tasks ki alag history (Normal AI se 100% separate)"
            },
            sessions = displayedSessions,
            activeSessionId = displayedSessionId,
            onStartNewChat = {
                viewModel.startNewChatForMode(isNormal = isNormalTab)
                showChatSessionsSheet = false
            },
            onSelectSession = { sessionId ->
                viewModel.switchToChatSession(sessionId)
                showChatSessionsSheet = false
            },
            onDeleteSession = { sessionId ->
                viewModel.deleteChatSession(sessionId)
            },
            onDismiss = { showChatSessionsSheet = false }
        )
    }
}

@Composable
private fun TapMindTopHeader(
    liveState: AgentLiveState,
    permissionStatus: PermissionStatusReport,
    sessionsCount: Int,
    onNewChat: () -> Unit,
    onOpenChatSessions: () -> Unit,
    onOpenProviderSettings: () -> Unit,
    onToggleMute: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.img_tapmind_bot_avatar_1796527085242),
                    contentDescription = "TapMind Agent Avatar",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .border(1.5.dp, TapMindCyan, CircleShape)
                )

                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        val dotColor = when {
                            !permissionStatus.allGranted -> TapMindWarningAmber
                            liveState.isListeningVoice || liveState.isSpeaking ||
                                liveState.status == AgentRunStatus.RUNNING ||
                                liveState.status == AgentRunStatus.PLANNING -> TapMindCyan
                            liveState.status == AgentRunStatus.PAUSED -> TapMindWarningAmber
                            else -> TapMindSuccessGreen
                        }
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                    }

                    Text(
                        text = buildString {
                            append(
                                when {
                                    liveState.isListeningVoice -> "🎙️ सुन रहा हूँ"
                                    liveState.isSpeaking -> "🔊 बोल रहा है"
                                    liveState.isActiveOrPaused -> "Active Task"
                                    else -> "Ready"
                                }
                            )
                            if (liveState.activeModel.isNotBlank()) {
                                append(" • ${liveState.activeModel}")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable(onClick = onOpenProviderSettings)
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                // + New Chat button (creates a separate fresh chat without losing previous chats!)
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = onNewChat)
                        .testTag("new_chat_button"),
                    color = TapMindCyan.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.6f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.AddComment,
                            contentDescription = "New Chat",
                            tint = TapMindCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "New Chat",
                            style = MaterialTheme.typography.labelMedium,
                            color = TapMindCyan,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                // Saved Chat Sessions switcher button
                IconButton(
                    onClick = onOpenChatSessions,
                    modifier = Modifier.testTag("open_chat_sessions_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Forum,
                        contentDescription = "Saved Chats ($sessionsCount)",
                        tint = TapMindCyan
                    )
                }

                IconButton(
                    onClick = onOpenProviderSettings,
                    modifier = Modifier.testTag("ai_provider_settings_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = stringResource(R.string.ai_provider_settings_desc),
                        tint = TapMindCyan
                    )
                }

                IconButton(
                    onClick = onToggleMute,
                    modifier = Modifier.testTag("toggle_voice_mute_button")
                ) {
                    Icon(
                        imageVector = if (liveState.isVoiceMuted) {
                            Icons.AutoMirrored.Filled.VolumeOff
                        } else {
                            Icons.AutoMirrored.Filled.VolumeUp
                        },
                        contentDescription = if (liveState.isVoiceMuted) "Unmute Voice" else "Mute Voice",
                        tint = if (liveState.isVoiceMuted) TapMindWarningAmber else TapMindCyan
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatSessionsHistorySheet(
    sheetTitle: String,
    sheetSubtitle: String,
    sessions: List<ChatSessionEntity>,
    activeSessionId: Long,
    onStartNewChat: () -> Unit,
    onSelectSession: (Long) -> Unit,
    onDeleteSession: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = sheetTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = sheetSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Button(
                    onClick = onStartNewChat,
                    modifier = Modifier.testTag("sheet_new_chat_button"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TapMindCyan,
                        contentColor = Color(0xFF080D1A)
                    ),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.AddComment,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "+ New Chat",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(sessions, key = { it.id }) { session ->
                    val isCurrent = session.id == activeSessionId
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onSelectSession(session.id) }
                            .testTag("chat_session_item_${session.id}"),
                        color = if (isCurrent) {
                            TapMindCyan.copy(alpha = 0.14f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                        },
                        border = BorderStroke(
                            1.dp,
                            if (isCurrent) TapMindCyan else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = session.title.ifBlank { "Chat #${session.id}" },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (isCurrent) {
                                        Surface(
                                            color = TapMindCyan,
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text(
                                                text = "ACTIVE",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFF080D1A),
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    } else if (session.isTaskCompleted) {
                                        Surface(
                                            color = TapMindSuccessGreen.copy(alpha = 0.2f),
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text(
                                                text = "DONE ✓",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TapMindSuccessGreen,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = formatTimestamp(session.updatedAt),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            IconButton(
                                onClick = { onDeleteSession(session.id) },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = "Delete chat session",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

@Composable
private fun HeyMindWakeWordStrip(
    isEnabled: Boolean,
    isActivelyListening: Boolean,
    onToggle: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onToggle)
            .testTag("hey_mind_wake_word_toggle"),
        color = if (isEnabled) {
            TapMindSuccessGreen.copy(alpha = 0.14f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (isEnabled) TapMindSuccessGreen else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Default.RecordVoiceOver,
                    contentDescription = "Hey Mind Wake Word",
                    tint = if (isEnabled) TapMindSuccessGreen else TapMindCyan,
                    modifier = Modifier.size(20.dp)
                )
                Column {
                    Text(
                        text = if (isEnabled) {
                            if (isActivelyListening) "\"Hey Mind\" Listening 🎙️" else "\"Hey Mind\" Wake Word ON"
                        } else {
                            "\"Hey Mind\" Hands-Free Wake Word"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (isEnabled) {
                            "बोलें \"Hey Mind\" या \"Hey Mind Chrome open karo\""
                        } else {
                            "Tap to enable hands-free wakeup by saying \"Hey Mind\""
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Surface(
                color = if (isEnabled) TapMindSuccessGreen else MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(10.dp),
                border = if (isEnabled) null else BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.6f))
            ) {
                Text(
                    text = if (isEnabled) "ON" else "OFF",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (isEnabled) Color(0xFF080D1A) else TapMindCyan,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                )
            }
        }
    }
}

@Composable
private fun PermissionRedirectBanner(
    permissionStatus: PermissionStatusReport,
    onEnableAccessibility: () -> Unit,
    onEnableNotifications: () -> Unit,
    onEnableMicrophone: () -> Unit,
    onEnableDefaultAssistant: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("permission_redirect_banner"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        border = BorderStroke(1.dp, TapMindWarningAmber.copy(alpha = 0.6f)),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Permissions status",
                    tint = TapMindWarningAmber,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.permission_banner_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            if (!permissionStatus.isAccessibilityEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.TouchApp,
                            contentDescription = "Accessibility Touch Control",
                            tint = TapMindCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Touch & Top Popup Control (Accessibility)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Required for exact clicks, scrolling & Top On-Screen Popup",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Button(
                        onClick = onEnableAccessibility,
                        modifier = Modifier.testTag("enable_accessibility_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TapMindCyan,
                            contentColor = Color(0xFF080D1A)
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Open Settings",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (!permissionStatus.isDefaultAssistantEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "Default Digital Assistant",
                            tint = TapMindCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Default Assistant (Wake from Home Button)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Set TapMind in place of Google/Gemini to wake Top Popup anytime",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onEnableDefaultAssistant,
                        modifier = Modifier.testTag("enable_assistant_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Set Assistant",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (!permissionStatus.isMicrophoneEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.RecordVoiceOver,
                            contentDescription = "Voice Microphone Control",
                            tint = TapMindSuccessGreen,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "2-Way Voice Conversation (Mic)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "AI asks in Hindi & auto-listens to your spoken reply",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onEnableMicrophone,
                        modifier = Modifier.testTag("enable_microphone_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Allow Mic",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (!permissionStatus.isNotificationEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.NotificationsActive,
                            contentDescription = "Notification Control",
                            tint = TapMindIndigo,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Live Notification Bot Bar",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "See AI status, Pause/Stop & Reply from notification",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onEnableNotifications,
                        modifier = Modifier.testTag("enable_notification_button"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Allow",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveExecutionBanner(
    liveState: AgentLiveState,
    onSpeakNow: () -> Unit,
    onPauseResume: () -> Unit,
    onStop: () -> Unit
) {
    val isPaused = liveState.status == AgentRunStatus.PAUSED
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag("live_execution_banner"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        ),
        border = BorderStroke(
            1.dp,
            when {
                liveState.isListeningVoice -> TapMindSuccessGreen
                isPaused -> TapMindWarningAmber
                else -> TapMindCyan
            }
        ),
        shape = RoundedCornerShape(14.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        color = when {
                            liveState.isListeningVoice -> TapMindSuccessGreen
                            isPaused -> TapMindWarningAmber
                            else -> TapMindCyan
                        },
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = liveState.activeActionBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF080D1A),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = when {
                            liveState.isListeningVoice -> "🎙️ माइक चालू है — अभी बोलिए"
                            liveState.isSpeaking -> "🔊 बोल रहा है (Devanagari Male Voice)"
                            isPaused -> "Bot Paused in Notification"
                            else -> "Bot Running in Notification"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = liveState.liveStatusLine,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilledIconButton(
                    onClick = onSpeakNow,
                    modifier = Modifier
                        .size(38.dp)
                        .testTag("banner_speak_now_button"),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                ) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = "Speak to Agent Now",
                        tint = TapMindCyan
                    )
                }

                FilledIconButton(
                    onClick = onPauseResume,
                    modifier = Modifier
                        .size(38.dp)
                        .testTag("pause_resume_button"),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                ) {
                    Icon(
                        imageVector = if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                        contentDescription = if (isPaused) "Resume Agent" else "Pause Agent",
                        tint = if (isPaused) TapMindSuccessGreen else TapMindWarningAmber
                    )
                }

                FilledIconButton(
                    onClick = onStop,
                    modifier = Modifier
                        .size(38.dp)
                        .testTag("stop_agent_button"),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                ) {
                    Icon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = "Stop Agent",
                        tint = TapMindErrorRose
                    )
                }
            }
        }
    }
}

@Composable
private fun UpfrontTaskInputsBanner(
    promptTitleHindi: String,
    fields: List<UpfrontInputFieldSpec>,
    onAttachDocumentUri: (key: String, labelHindi: String, uri: Uri) -> String?,
    onSubmitFields: (Map<String, String>) -> Unit
) {
    val fieldValues = remember(fields) {
        androidx.compose.runtime.mutableStateMapOf<String, String>().apply {
            fields.forEach { put(it.key, it.currentValue) }
        }
    }
    val attachedDocNames = remember(fields) {
        androidx.compose.runtime.mutableStateMapOf<String, String>()
    }
    var activePickerSpec by remember { mutableStateOf<UpfrontInputFieldSpec?>(null) }

    val docPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val spec = activePickerSpec ?: return@rememberLauncherForActivityResult
        if (uri != null) {
            val savedSummary = onAttachDocumentUri(spec.key, spec.labelHindi, uri)
            if (!savedSummary.isNullOrBlank()) {
                fieldValues[spec.key] = savedSummary
                val prettyName = savedSummary.substringAfter("SAVED_DOCUMENT: ").substringBefore(" (").ifBlank { "Saved" }
                attachedDocNames[spec.key] = prettyName
            }
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag("upfront_task_inputs_banner"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        border = BorderStroke(1.5.dp, TapMindCyan),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "📝 $promptTitleHindi",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )

            fields.forEach { spec ->
                if (spec.isDocument) {
                    val isAttached = fieldValues[spec.key]?.isNotBlank() == true
                    val attachedLabel = attachedDocNames[spec.key]
                        ?: fieldValues[spec.key]?.substringAfter("SAVED_DOCUMENT: ")?.substringBefore(" (").orEmpty()
                    OutlinedButton(
                        onClick = {
                            activePickerSpec = spec
                            docPickerLauncher.launch(arrayOf("image/*", "application/pdf", "*/*"))
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("upfront_doc_picker_${spec.key}"),
                        border = BorderStroke(
                            1.2.dp,
                            if (isAttached) TapMindSuccessGreen else TapMindCyan
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = if (isAttached) Icons.Default.CheckCircle else Icons.Default.AttachFile,
                            contentDescription = "Attach ${spec.labelHindi}",
                            tint = if (isAttached) TapMindSuccessGreen else TapMindCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (isAttached) {
                                "✓ ${spec.labelHindi}: ${attachedLabel.ifBlank { "Saved to Vault" }}"
                            } else {
                                "📎 ${spec.labelHindi} चुनें (Permanently Save)"
                            },
                            color = if (isAttached) TapMindSuccessGreen else TapMindCyan,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = fieldValues[spec.key].orEmpty(),
                        onValueChange = { fieldValues[spec.key] = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("upfront_input_${spec.key}"),
                        label = { Text(spec.labelHindi) },
                        placeholder = {
                            if (spec.placeholder.isNotBlank()) {
                                Text(spec.placeholder)
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TapMindCyan,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline
                        )
                    )
                }
            }

            Button(
                onClick = {
                    onSubmitFields(fieldValues.toMap())
                },
                enabled = fields.all { fieldValues[it.key]?.isNotBlank() == true },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("submit_upfront_inputs_button"),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TapMindCyan,
                    contentColor = Color(0xFF080D1A)
                ),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    text = "✓ सेव करें और बिना रुके टास्क शुरू करें",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun EmptyChatWelcomeState(
    @Suppress("UNUSED_PARAMETER") onQuickPromptClick: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_tapmind_bot_avatar_1796527085242),
            contentDescription = "TapMind Autonomous Agent Core",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(76.dp)
                .clip(CircleShape)
                .border(2.dp, TapMindCyan.copy(alpha = 0.7f), CircleShape)
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "TapMind AI Dost & Tasker",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground
        )

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = "Normal baat karni ho ya phone pe koi task karwana ho — neeche likho ya 🎙️ bol do.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(max = 420.dp)
        )
    }
}

@Composable
private fun ChatMessageItem(
    message: ChatMessageEntity,
    maleVoiceState: MaleVoicePlaybackState,
    onToggleSpeakMaleVoice: (Long, String) -> Unit,
    onRunSuggestedTask: (String) -> Unit
) {
    val context = LocalContext.current
    val isUser = message.sender == "USER"
    val timeText = formatTimestamp(message.timestamp)
    var copiedRecently by remember(message.id) { mutableStateOf(false) }

    LaunchedEffect(copiedRecently) {
        if (copiedRecently) {
            delay(2000L)
            copiedRecently = false
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        if (isUser) {
            Surface(
                modifier = Modifier.widthIn(max = 320.dp),
                shape = RoundedCornerShape(
                    topStart = 18.dp,
                    topEnd = 18.dp,
                    bottomStart = 18.dp,
                    bottomEnd = 4.dp
                ),
                color = TapMindIndigo
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(
                        text = message.text,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.72f),
                        modifier = Modifier.align(Alignment.End)
                    )
                }
            }
        } else {
            val (borderColor, badgeColor) = when (message.sender) {
                "PLAN" -> TapMindCyan to TapMindCyan
                "STEP" -> TapMindIndigo to TapMindIndigo
                "NORMAL_AI" -> TapMindCyan to TapMindCyan
                "ERROR" -> TapMindErrorRose to TapMindErrorRose
                "SUGGESTION" -> TapMindCyan to TapMindSuccessGreen
                else -> TapMindSuccessGreen to TapMindSuccessGreen
            }

            val suggestions = message.suggestedNextTasks
                ?.split("|")
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                .orEmpty()

            Card(
                modifier = Modifier.widthIn(max = 360.dp),
                shape = RoundedCornerShape(
                    topStart = 4.dp,
                    topEnd = 16.dp,
                    bottomStart = 16.dp,
                    bottomEnd = 16.dp
                ),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                border = BorderStroke(1.dp, borderColor.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val icon = when (message.sender) {
                                "ERROR" -> Icons.Default.ErrorOutline
                                "SYSTEM", "SUGGESTION" -> Icons.Default.CheckCircle
                                else -> Icons.Default.TouchApp
                            }
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = badgeColor,
                                modifier = Modifier.size(15.dp)
                            )
                            if (!message.actionBadge.isNullOrBlank()) {
                                Surface(
                                    color = badgeColor.copy(alpha = 0.16f),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = message.actionBadge,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = badgeColor,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }

                        Text(
                            text = timeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Text(
                        text = message.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    if (suggestions.isNotEmpty()) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            suggestions.forEachIndexed { idx, suggestion ->
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onRunSuggestedTask(suggestion) }
                                        .testTag("suggested_next_task_$idx"),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.5f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = suggestion,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = TapMindCyan,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.Send,
                                            contentDescription = "Run suggested task",
                                            tint = TapMindCyan,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Action Row below EVERY completed AI reply (Copy Paragraph + Ultra-Fast Gemini Human Male Voice)
                    if (message.text.isNotBlank()) {
                        val isThisMsgActive = maleVoiceState.activeMessageId == message.id
                        val isThisMsgLoading = isThisMsgActive && maleVoiceState.isLoading
                        val isThisMsgPlaying = isThisMsgActive && maleVoiceState.isPlaying

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (copiedRecently) {
                                    TapMindSuccessGreen.copy(alpha = 0.16f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (copiedRecently) TapMindSuccessGreen.copy(alpha = 0.6f)
                                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("TapMind AI", message.text))
                                        copiedRecently = true
                                    }
                                    .testTag("copy_msg_${message.id}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(
                                        imageVector = if (copiedRecently) Icons.Default.Check else Icons.Default.ContentCopy,
                                        contentDescription = "Copy message",
                                        tint = if (copiedRecently) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = if (copiedRecently) "Copied" else "Copy",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = if (copiedRecently) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = when {
                                    isThisMsgPlaying -> TapMindCyan.copy(alpha = 0.2f)
                                    isThisMsgLoading -> TapMindIndigo.copy(alpha = 0.18f)
                                    else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                                },
                                border = BorderStroke(
                                    1.dp,
                                    when {
                                        isThisMsgPlaying -> TapMindCyan.copy(alpha = 0.75f)
                                        isThisMsgLoading -> TapMindIndigo.copy(alpha = 0.65f)
                                        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                                    }
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        onToggleSpeakMaleVoice(message.id, message.text)
                                    }
                                    .testTag("speak_msg_${message.id}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    when {
                                        isThisMsgLoading -> {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                strokeWidth = 2.dp,
                                                color = TapMindCyan
                                            )
                                            Text(
                                                text = "Voice...",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = TapMindCyan
                                            )
                                        }
                                        isThisMsgPlaying -> {
                                            Icon(
                                                imageVector = Icons.Default.Stop,
                                                contentDescription = "Stop voice",
                                                tint = TapMindCyan,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Text(
                                                text = "Stop",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = TapMindCyan
                                            )
                                        }
                                        else -> {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                                contentDescription = "Listen in natural male voice",
                                                tint = TapMindCyan,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Text(
                                                text = "Listen",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Medium,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (isThisMsgActive && !isThisMsgLoading && !isThisMsgPlaying && maleVoiceState.errorHint.isNotBlank()) {
                            Text(
                                text = maleVoiceState.errorHint,
                                style = MaterialTheme.typography.labelSmall,
                                color = TapMindWarningAmber
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmartBandStatusStrip(
    bandState: BluetoothBandState,
    liveState: AgentLiveState,
    onOpenBandHub: () -> Unit
) {
    val isConnected = bandState.isAuthorizedBandConnected
    val accent = if (isConnected) TapMindSuccessGreen else TapMindWarningAmber
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenBandHub)
            .testTag("smart_band_status_strip"),
        color = accent.copy(alpha = 0.12f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = if (isConnected) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                    contentDescription = "Bluetooth Band connection",
                    tint = accent,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = buildString {
                        append(bandState.statusSummary)
                        if (liveState.translatorMode != TranslatorDirection.OFF) {
                            append(" • 🌐 ${liveState.translatorMode.label}")
                        }
                        if (liveState.activeTimerRemainingSec > 0) {
                            val m = liveState.activeTimerRemainingSec / 60
                            val s = liveState.activeTimerRemainingSec % 60
                            append(" • ⏱️ %02d:%02d".format(m, s))
                        }
                        if (liveState.isRecordingLecture) {
                            append(" • 🔴 REC")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = if (isConnected) "BT Only" else "Connect →",
                style = MaterialTheme.typography.labelSmall,
                color = TapMindCyan,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun TapMindChatInputBar(
    inputText: String,
    isListeningVoice: Boolean,
    isAiRunning: Boolean = false,
    isNormalMode: Boolean = false,
    isLockedByBand: Boolean = false,
    onInputChanged: (String) -> Unit,
    onSendClick: () -> Unit,
    onStopAiClick: () -> Unit = {},
    onMicClick: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconButton(
                onClick = onMicClick,
                enabled = !isLockedByBand,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("voice_mic_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Mic,
                    contentDescription = "Voice Command Input",
                    tint = when {
                        isLockedByBand -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        isListeningVoice -> TapMindSuccessGreen
                        else -> TapMindCyan
                    }
                )
            }

            OutlinedTextField(
                value = inputText,
                onValueChange = onInputChanged,
                enabled = !isLockedByBand,
                modifier = Modifier
                    .weight(1f)
                    .testTag("chat_message_input"),
                placeholder = {
                    Text(
                        text = when {
                            isLockedByBand -> "🔒 Connect M3 Smart Band to unlock Normal AI..."
                            isListeningVoice -> "🎙️ सुन रहा हूँ... बोलिए"
                            isNormalMode -> "Type message (Secondary) • Live Voice WS above…"
                            else -> stringResource(R.string.chat_input_placeholder)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                singleLine = false,
                maxLines = 3,
                shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (inputText.isNotBlank() && !isLockedByBand && !isAiRunning) {
                            onSendClick()
                        }
                    }
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = TapMindCyan,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                    focusedContainerColor = MaterialTheme.colorScheme.background,
                    unfocusedContainerColor = MaterialTheme.colorScheme.background
                )
            )

            FilledIconButton(
                onClick = {
                    if (isAiRunning) {
                        onStopAiClick()
                    } else {
                        onSendClick()
                    }
                },
                enabled = isAiRunning || (inputText.isNotBlank() && !isLockedByBand),
                modifier = Modifier
                    .size(48.dp)
                    .testTag(if (isAiRunning) "send_spinning_busy_button" else "send_start_button"),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = if (isAiRunning) TapMindCyan.copy(alpha = 0.2f) else TapMindCyan,
                    contentColor = if (isAiRunning) TapMindCyan else MaterialTheme.colorScheme.onPrimary,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            ) {
                if (isAiRunning) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(30.dp),
                            strokeWidth = 2.6.dp,
                            color = TapMindCyan
                        )
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = "AI Running — Tap to Stop",
                            tint = TapMindCyan,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(R.string.action_send_start)
                    )
                }
            }
        }
    }
}

@Composable
private fun AutoIntentRoutingStrip(
    isEnabled: Boolean,
    lastDecision: String,
    onToggle: () -> Unit
) {
    val accent = if (isEnabled) TapMindCyan else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .testTag("auto_intent_routing_strip"),
        color = if (isEnabled) TapMindIndigo.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isEnabled) {
                        "🤖 AI Auto-Detect Mode: ON (Task vs Normal)"
                    } else {
                        "🤖 AI Auto-Detect Mode: OFF (Manual Tab)"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (lastDecision.isNotBlank() && isEnabled) {
                    Text(
                        text = lastDecision,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (isEnabled) TapMindCyan.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = if (isEnabled) "AUTO ON" else "MANUAL",
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }
    }
}

@Composable
private fun NormalLiveVoiceHeroCard(
    liveState: AgentLiveState,
    isLockedByBand: Boolean,
    onConnectLiveVoice: () -> Unit,
    onDisconnectLive: () -> Unit
) {
    val isConnected = liveState.isNormalLiveWsConnected
    val isConnecting = liveState.isNormalLiveWsConnecting
    val borderColor = when {
        isConnected -> TapMindSuccessGreen.copy(alpha = 0.65f)
        isConnecting -> TapMindWarningAmber.copy(alpha = 0.65f)
        else -> TapMindCyan.copy(alpha = 0.55f)
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("normal_live_voice_hero_card"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isConnected) {
                TapMindSuccessGreen.copy(alpha = 0.11f)
            } else {
                TapMindCyan.copy(alpha = 0.09f)
            }
        ),
        border = BorderStroke(1.2.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.RecordVoiceOver,
                        contentDescription = "Gemini Live Voice WebSocket",
                        tint = if (isConnected) TapMindSuccessGreen else TapMindCyan,
                        modifier = Modifier.size(22.dp)
                    )
                    Column {
                        Text(
                            text = when {
                                isConnected -> "⚡ Gemini Live Voice Connected"
                                isConnecting -> "⚡ Connecting Live WebSocket..."
                                else -> "🎙️ Voice-First Normal AI (Live WS)"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = when {
                                isConnected -> buildString {
                                    append(liveState.normalLiveWsModel.ifBlank { "gemini-4-live" })
                                    if (liveState.normalLiveWsLatencyMs > 0) append(" • ${liveState.normalLiveWsLatencyMs}ms")
                                    append(" • Live Search • Stays Open")
                                }
                                else -> "Connect once for continuous hands-free voice + Live Google Search & Memory"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isConnected) {
                    Button(
                        onClick = onDisconnectLive,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("disconnect_normal_live_ws_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TapMindErrorRose,
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = "Disconnect Live Session",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Disconnect Live Session",
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else {
                    Button(
                        onClick = onConnectLiveVoice,
                        enabled = !isConnecting && !isLockedByBand,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("connect_normal_live_ws_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TapMindCyan,
                            contentColor = Color(0xFF080D1A)
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "Start Live Voice",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isConnecting) "Connecting..." else "Start Live Voice (Connect Once)",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskLiveVoiceHeroCard(
    liveState: AgentLiveState,
    onConnectLiveTask: () -> Unit,
    onDisconnectLiveTask: () -> Unit
) {
    val isConnected = liveState.isTaskLiveWsConnected
    val isConnecting = liveState.isTaskLiveWsConnecting
    val borderColor = when {
        isConnected -> TapMindSuccessGreen.copy(alpha = 0.65f)
        isConnecting -> TapMindWarningAmber.copy(alpha = 0.65f)
        else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("task_live_voice_hero_card"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isConnected) {
                TapMindSuccessGreen.copy(alpha = 0.11f)
            } else {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.09f)
            }
        ),
        border = BorderStroke(1.2.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = "Task Mode Gemini Live WebSocket",
                        tint = if (isConnected) TapMindSuccessGreen else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Column {
                        Text(
                            text = when {
                                isConnected -> "⚡ Task Live WebSocket Connected"
                                isConnecting -> "⚡ Connecting Task Live WS..."
                                else -> "🎙️ Persistent Task Mode (Gemini Live WS)"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = when {
                                isConnected -> buildString {
                                    append(liveState.taskLiveWsModel.ifBlank { "gemini-4-live" })
                                    if (liveState.taskLiveWsLatencyMs > 0) append(" • ${liveState.taskLiveWsLatencyMs}ms")
                                    append(" • 🌐 Live Search • Stays Open Across Tasks")
                                }
                                else -> "Connect once — runs unlimited phone tasks + Live Google Search in 1 open session"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isConnected) {
                    Button(
                        onClick = onDisconnectLiveTask,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("disconnect_task_live_ws_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TapMindErrorRose,
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = "Disconnect Task Live Session",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Disconnect Task Live Session",
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else {
                    Button(
                        onClick = onConnectLiveTask,
                        enabled = !isConnecting,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("connect_task_live_ws_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "Start Live Task Session",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isConnecting) "Connecting..." else "Start Live Task Session (Connect Once)",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveGoogleSearchStatusBanner(statusText: String) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("live_google_search_banner"),
        shape = RoundedCornerShape(12.dp),
        color = TapMindCyan.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.55f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = TapMindCyan
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun formatTimestamp(timestamp: Long): String {
    val sdf = SimpleDateFormat("hh:mm a", Locale.getDefault())
    return sdf.format(Date(timestamp))
}
