package com.example.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.ai.AgentActionDecision
import com.example.ai.AgentActionType
import com.example.ai.AgentPlanResult
import com.example.ai.AiProviderConfigStore
import com.example.ai.ChainedSubAction
import com.example.ai.ErrorSolutionProposal
import com.example.ai.GeminiLiveWebSocketEngine
import com.example.ai.GroqLivePipeEngine
import com.example.ai.LiveAgentPipe
import com.example.ai.LiveTurnDecision
import com.example.ai.SuperAvonAiClient
import com.example.ai.UserAgentControlIntent
import com.example.ai.UserVoiceReplyIntent
import com.example.data.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.KeyEvent
import com.example.ai.AutoRouteTarget
import com.example.ai.NormalLiveWebSocketEngine
import com.example.ai.TapMindIntentRouter
import com.example.ai.TapMindNormalAiEngine
import com.example.band.LocalUtilityMatch
import com.example.band.TapMindBluetoothBandManager
import com.example.band.TapMindUtilityEngine
import com.example.notes.LectureRecorderManager
import com.example.notes.NotesPdfGenerator

class TapMindAgentService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var executionJob: Job? = null
    private var normalAiJob: Job? = null
    private var autoRouteJob: Job? = null
    private var normalLiveVoiceLoopJob: Job? = null
    private var taskLiveVoiceLoopJob: Job? = null
    private var studyTimerJob: Job? = null
    private var lectureTickerJob: Job? = null
    private var alwaysOnLiveJob: Job? = null
    private var longTaskWakeLock: PowerManager.WakeLock? = null
    private var bandMediaSession: MediaSession? = null

    private val chatRepository by lazy { ChatRepository.getInstance(applicationContext) }
    private val bandManager by lazy { TapMindBluetoothBandManager.getInstance(applicationContext) }
    private val normalAiEngine by lazy { TapMindNormalAiEngine(applicationContext, chatRepository) }
    private val normalLiveWsEngine by lazy {
        NormalLiveWebSocketEngine(applicationContext, chatRepository).apply {
            onLiveSearchStatus = { status ->
                AgentRuntimeState.update { it.copy(liveGoogleSearchStatus = status) }
            }
        }
    }
    private val taskPipeMutex = kotlinx.coroutines.sync.Mutex()

    @Volatile
    private var persistentTaskPipe: LiveAgentPipe? = null

    @Volatile
    private var persistentTaskPipeFingerprint: String = ""

    @Volatile
    private var persistentTaskPipeForcedLiveWs: Boolean = false

    private val serviceFallbackHudOverlay by lazy {
        OnScreenHudOverlay(applicationContext, useApplicationOverlay = true)
    }

    private val lectureRecorder by lazy { LectureRecorderManager(applicationContext, bandManager) }
    private val notificationManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }
    private val voiceController by lazy { TapMindVoiceController(applicationContext) }

    private fun extractConnectedModelFromPipe(pipe: LiveAgentPipe?, fallback: String = ""): String {
        return when (pipe) {
            is com.example.ai.GeminiLiveWebSocketEngine -> pipe.connectedModel.ifBlank { fallback }
            is com.example.ai.GeminiDirectKeyLiveEngine -> pipe.connectedModel.ifBlank { fallback }
            is com.example.ai.GroqLivePipeEngine -> fallback.ifBlank { "Groq Live Pipe" }
            else -> fallback
        }
    }

    private fun computeTaskPipeFingerprint(endpoint: com.example.ai.ResolvedProviderEndpoint): String {
        return "${endpoint.mode.name}|${endpoint.primaryApiKey.takeLast(8)}|${endpoint.selectedModel}"
    }

    /**
     * SINGLE-TUNNEL GUARANTEE FOR TASK MODE:
     * Both the one-tap "Connect Live" button AND direct Task commands share ONE single persistent tunnel!
     * Strictly honors the 3 isolated roots (Firebase Free / My Gemini Key / My Groq Key) with ZERO mixing,
     * and NEVER forces WebSocket when user selected a standard non-live model without tapping Connect Live WS.
     */
    private suspend fun acquireOrReusePersistentTaskPipe(
        endpoint: com.example.ai.ResolvedProviderEndpoint,
        forceLiveWebSocket: Boolean
    ): LiveAgentPipe? = taskPipeMutex.withLock {
        val baseFingerprint = computeTaskPipeFingerprint(endpoint)
        val currentPipe = persistentTaskPipe
        if (currentPipe != null &&
            currentPipe.isConnected &&
            persistentTaskPipeFingerprint == baseFingerprint &&
            (!forceLiveWebSocket || persistentTaskPipeForcedLiveWs || endpoint.useGeminiLiveWebSocket)
        ) {
            return@withLock currentPipe
        }

        // If user selected a standard non-live Firebase model and did NOT explicitly ask for Live WS,
        // do NOT force a WebSocket connection — let Task Mode run straight on fast Firebase streaming!
        if (!forceLiveWebSocket &&
            endpoint.mode == com.example.ai.AiProviderMode.FIREBASE_FREE &&
            !endpoint.useGeminiLiveWebSocket
        ) {
            if (currentPipe != null) {
                runCatching { currentPipe.close() }
                persistentTaskPipe = null
                persistentTaskPipeFingerprint = ""
                persistentTaskPipeForcedLiveWs = false
            }
            return@withLock null
        }

        // Close any stale pipe from a different provider/model before opening the single new tunnel
        if (currentPipe != null) {
            runCatching { currentPipe.close() }
            persistentTaskPipe = null
            persistentTaskPipeFingerprint = ""
            persistentTaskPipeForcedLiveWs = false
        }

        val newPipe: LiveAgentPipe = when (endpoint.mode) {
            com.example.ai.AiProviderMode.GROQ_LIVE_PIPE -> com.example.ai.GroqLivePipeEngine(
                apiKeys = endpoint.apiKeys,
                selectedKeyIndex = endpoint.selectedKeyIndex,
                preferredModel = endpoint.selectedModel,
                onActiveKeyRotated = { rotatedIdx ->
                    com.example.ai.AiProviderConfigStore.updateProfileCacheAndSave(
                        context = applicationContext,
                        targetMode = com.example.ai.AiProviderMode.GROQ_LIVE_PIPE,
                        selectedKeyIndex = rotatedIdx
                    )
                }
            )
            com.example.ai.AiProviderMode.GEMINI_LIVE_WEBSOCKET -> com.example.ai.GeminiDirectKeyLiveEngine(
                apiKeys = endpoint.apiKeys,
                selectedKeyIndex = endpoint.selectedKeyIndex,
                preferredModel = endpoint.selectedModel,
                preferLiveWebSocket = forceLiveWebSocket || endpoint.useGeminiLiveWebSocket,
                onActiveKeyRotated = { rotatedIdx ->
                    com.example.ai.AiProviderConfigStore.updateProfileCacheAndSave(
                        context = applicationContext,
                        targetMode = com.example.ai.AiProviderMode.GEMINI_LIVE_WEBSOCKET,
                        selectedKeyIndex = rotatedIdx
                    )
                }
            )
            com.example.ai.AiProviderMode.FIREBASE_FREE -> com.example.ai.GeminiLiveWebSocketEngine(
                preferredModel = endpoint.selectedModel.takeIf {
                    com.example.ai.GeminiDirectKeyLiveEngine.isBidiOnlyModel(it)
                } ?: com.example.ai.GeminiLiveWebSocketEngine.PRIMARY_LIVE_MODEL
            ).apply {
                onLiveSearchStatus = { status ->
                    AgentRuntimeState.update { it.copy(liveGoogleSearchStatus = status) }
                }
            }
        }
        persistentTaskPipe = newPipe
        persistentTaskPipeFingerprint = baseFingerprint
        persistentTaskPipeForcedLiveWs = forceLiveWebSocket
        newPipe
    }

    /**
     * Closes only non-persistent pipes; NEVER tears down the active single persistent Task tunnel
     * between tasks (stays warm & connected across tasks until explicit Disconnect or provider switch).
     */
    private suspend fun closePipeIfEphemeral(pipe: LiveAgentPipe?) {
        if (pipe != null && pipe !== persistentTaskPipe) {
            runCatching { pipe.close() }
        }
    }

    private suspend fun closePersistentTaskPipe() = taskPipeMutex.withLock {
        val pipe = persistentTaskPipe
        persistentTaskPipe = null
        persistentTaskPipeFingerprint = ""
        persistentTaskPipeForcedLiveWs = false
        if (pipe != null) {
            runCatching { pipe.close() }
        }
    }

    @Volatile
    private var pendingUpfrontFieldsDeferred: CompletableDeferred<Map<String, String>>? = null

    @Volatile
    private var activeLoopSession: AgentLoopSessionState? = null

    @Volatile
    private var lastPostedNotificationKey: String = ""

    @Volatile
    private var isHardKilledByUser: Boolean = false

    private fun clearUserHardKillGate() {
        isHardKilledByUser = false
        runCatching { TapMindAccessibilityService.instance.value?.allowHudAfterUserClose() }
        runCatching { serviceFallbackHudOverlay.allowShowAfterNewUserStart() }
    }

    private val userUnlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                val queuedTask = AgentRuntimeState.state.value.pendingUnlockTaskCommand?.trim().orEmpty()
                if (queuedTask.isNotBlank()) {
                    AgentRuntimeState.update { it.copy(pendingUnlockTaskCommand = null) }
                    promoteToForeground(
                        title = "TapMind • फ़ोन अनलॉक ✓",
                        body = "क्यू किया गया टास्क शुरू हो रहा है: $queuedTask",
                        badge = "UNLOCKED ⚡",
                        isPaused = false,
                        isRunning = true,
                        showHud = true
                    )
                    launchAgentTask(queuedTask, fromNotification = false)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        AiProviderConfigStore.init(applicationContext)
        AgentRuntimeState.ensureVaultLoaded(applicationContext)
        bandManager.startMonitoring()
        createNotificationChannel()
        registerUserUnlockReceiver()
        setupBandMediaSession()
        syncActivationModeEngine()
    }

    private fun registerUserUnlockReceiver() {
        runCatching {
            ContextCompat.registerReceiver(
                this,
                userUnlockReceiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure { e ->
            Log.w(TAG, "Failed to register ACTION_USER_PRESENT receiver: ${e.message}")
        }
    }

    /**
     * Intercepts M3 Mini Bluetooth Speaker tactile 1-click button presses (Play/Pause/Hook)
     * so users can trigger voice AI or stop/start class recording straight from their wrist!
     */
    private fun setupBandMediaSession() {
        runCatching {
            val session = MediaSession(applicationContext, "TapMindSmartBandButtonSession")
            session.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (event?.action == KeyEvent.ACTION_DOWN) {
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                            KeyEvent.KEYCODE_HEADSETHOOK,
                            KeyEvent.KEYCODE_MEDIA_PLAY,
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                                handleSmartBandPhysicalButtonClick()
                                return true
                            }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }

                override fun onPlay() {
                    handleSmartBandPhysicalButtonClick()
                }

                override fun onPause() {
                    handleSmartBandPhysicalButtonClick()
                }
            })
            val state = PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE
                )
                .setState(PlaybackState.STATE_PAUSED, 0L, 1.0f)
                .build()
            session.setPlaybackState(state)
            session.isActive = true
            bandMediaSession = session
        }.onFailure { e ->
            Log.w(TAG, "Band MediaSession init warning: ${e.message}")
        }
    }

    private fun handleSmartBandPhysicalButtonClick() {
        if (lectureRecorder.isRecording) {
            stopLectureRecordingAndGeneratePdf()
            return
        }
        val mode = AgentRuntimeState.state.value.activeAppMode
        promoteToForeground(
            title = "TapMind Band • 1-Click 🎙️",
            body = if (mode == TapMindAppMode.NORMAL_MODE) "Normal Band AI सुन रहा है..." else "बोलिए क्या करना है...",
            badge = "BAND BTN 🎙️",
            isPaused = false,
            isRunning = true,
            showHud = mode == TapMindAppMode.TASK_MODE,
            includeMicrophone = true
        )
        if (mode == TapMindAppMode.NORMAL_MODE) {
            triggerNormalModeVoiceTurn()
        } else {
            triggerAssistantWakeupPopupAndListen()
        }
    }

    private fun syncActivationModeEngine() {
        val state = AgentRuntimeState.state.value
        when (state.activationMode) {
            BandActivationMode.WAKE_WORD -> {
                stopAlwaysOnLiveLoop()
                if (state.isHeyMindWakeWordEnabled && PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
                    startHeyMindHotwordEngine()
                } else {
                    voiceController.stopHeyMindWakeWordListening()
                }
            }
            BandActivationMode.BAND_BUTTON -> {
                stopAlwaysOnLiveLoop()
                voiceController.stopHeyMindWakeWordListening()
            }
            BandActivationMode.ALWAYS_ON_LIVE -> {
                voiceController.stopHeyMindWakeWordListening()
                startAlwaysOnLiveLoop()
            }
        }
    }

    private fun startHeyMindHotwordEngine() {
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
            AgentRuntimeState.setHeyMindWakeWordEnabled(applicationContext, false)
            return
        }
        promoteToForeground(
            title = "TapMind • 🎙️ \"Hey Remind\" Ready",
            body = "बंद ऐप में भी \"Hey Remind\" बोलें — सीधे Top HUD Bar + Mic खुलेगा",
            badge = "HEY REMIND 🎙️",
            isPaused = false,
            isRunning = AgentRuntimeState.state.value.isActiveOrPaused,
            showHud = false,
            includeMicrophone = true
        )
        voiceController.startHeyMindWakeWordListening { inlineCommand ->
            clearUserHardKillGate()
            val live = AgentRuntimeState.state.value
            val currentMode = live.activeAppMode
            // ALWAYS wake straight into the Top HUD Bar + Mic over the current screen — NEVER launch MainActivity Home Screen!
            if (inlineCommand.isNotBlank()) {
                promoteToForeground(
                    title = "TapMind • Hey Remind ⚡",
                    body = inlineCommand,
                    badge = "HEY REMIND ⚡",
                    isPaused = false,
                    isRunning = true,
                    showHud = true,
                    includeMicrophone = true
                )
                if (live.isAutoIntentRoutingEnabled || currentMode == TapMindAppMode.AUTO_MODE) {
                    routeUserIntentWithAi(inlineCommand, fromVoice = true, keepTopHud = true)
                } else if (currentMode == TapMindAppMode.NORMAL_MODE) {
                    serviceScope.launch {
                        chatRepository.addNormalUserMessage("🎙️ Hey Remind: $inlineCommand")
                    }
                    handleNormalModeMessage(inlineCommand, fromVoice = true, showHudOverlay = true)
                } else {
                    serviceScope.launch {
                        chatRepository.addUserMessage("🎙️ Hey Remind: $inlineCommand")
                    }
                    launchAgentTask(inlineCommand, fromNotification = false)
                }
            } else {
                promoteToForeground(
                    title = "TapMind • \"Hey Remind\" Awake 🎙️",
                    body = "जी बोलिए, मैं सुन रहा हूँ...",
                    badge = "LISTENING 🎙️",
                    isPaused = false,
                    isRunning = true,
                    showHud = true,
                    includeMicrophone = true
                )
                triggerAssistantWakeupPopupAndListen()
            }
        }
    }

    private fun currentStepProgress(session: AgentLoopSessionState): Pair<Int, Int> {
        val total = maxOf(session.milestones.size, session.stepNum).coerceAtLeast(1)
        val current = session.stepNum.coerceIn(1, total)
        return current to total
    }

    private suspend fun waitForAccessibilityServiceReady(maxWaitMs: Long = 2200L): TapMindAccessibilityService? {
        TapMindAccessibilityService.instance.value?.let { return it }
        if (!PermissionUtils.isAccessibilityServiceEnabled(applicationContext)) {
            return null
        }
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            delay(90L)
            TapMindAccessibilityService.instance.value?.let { return it }
        }
        return TapMindAccessibilityService.instance.value
    }

    private fun acquireLongTaskWakeLock() {
        runCatching {
            if (longTaskWakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            longTaskWakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TapMind:ContinuousMultiHourAgentWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseLongTaskWakeLock() {
        runCatching {
            if (longTaskWakeLock?.isHeld == true) {
                longTaskWakeLock?.release()
            }
            longTaskWakeLock = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_START_TASK -> {
                val command = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                val fromNotification = intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)
                if (command.isNotBlank()) {
                    clearUserHardKillGate()
                    promoteToForeground(
                        title = "TapMind",
                        body = "Thinking...",
                        badge = "THINKING",
                        isPaused = false,
                        isRunning = true,
                        showHud = false
                    )
                    launchAgentTask(command, fromNotification)
                }
            }
            ACTION_ASSISTANT_WAKEUP -> {
                clearUserHardKillGate()
                promoteToForeground(
                    title = "TapMind Assistant Awake 🎙️",
                    body = "जी बताइए, क्या करना है? (माइक चालू हो रहा है...)",
                    badge = "WAKE 🎙️",
                    isPaused = false,
                    isRunning = true,
                    showHud = true,
                    includeMicrophone = true
                )
                triggerAssistantWakeupPopupAndListen()
            }
            ACTION_VOICE_LISTEN -> {
                clearUserHardKillGate()
                promoteToForeground(
                    title = "TapMind • 🎙️ सुन रहा हूँ",
                    body = "बोलिए आगे क्या करना है...",
                    badge = "LISTENING 🎙️",
                    isPaused = false,
                    isRunning = true,
                    showHud = true,
                    includeMicrophone = true
                )
                triggerManualVoiceListenFromNotification()
            }
            ACTION_TOGGLE_WAKE_WORD -> {
                val nowEnabled = AgentRuntimeState.toggleHeyMindWakeWord(applicationContext)
                if (nowEnabled) {
                    if (PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
                        startHeyMindHotwordEngine()
                        voiceController.speakDevanagariNonBlocking("हे माइंड वेकअप वर्ड चालू हो गया है।")
                    } else {
                        AgentRuntimeState.setHeyMindWakeWordEnabled(applicationContext, false)
                    }
                } else {
                    voiceController.stopHeyMindWakeWordListening()
                    if (!AgentRuntimeState.state.value.isActiveOrPaused) {
                        updateLiveNotificationAndHud(
                            title = "TapMind • Ready",
                            body = "\"Hey Mind\" Wake Word बंद है",
                            badge = "READY",
                            isPaused = false,
                            isRunning = false,
                            showHud = false
                        )
                    }
                }
            }
            ACTION_SYNC_WAKE_WORD -> {
                AgentRuntimeState.ensureVaultLoaded(applicationContext)
                if (AgentRuntimeState.state.value.isHeyMindWakeWordEnabled &&
                    PermissionUtils.isMicrophonePermissionGranted(applicationContext)
                ) {
                    startHeyMindHotwordEngine()
                } else {
                    voiceController.stopHeyMindWakeWordListening()
                }
            }
            ACTION_TOGGLE_MUTE -> {
                val isNowMuted = AgentRuntimeState.toggleVoiceMute()
                if (isNowMuted) {
                    voiceController.stopSpeaking()
                }
            }
            ACTION_RUN_SUGGESTION -> {
                val suggestedCommand = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                if (suggestedCommand.isNotBlank()) {
                    clearUserHardKillGate()
                    promoteToForeground(
                        title = "TapMind",
                        body = "Thinking...",
                        badge = "THINKING",
                        isPaused = false,
                        isRunning = true,
                        showHud = true
                    )
                    launchAgentTask(suggestedCommand, fromNotification = true)
                }
            }
            ACTION_REPLY -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val replyText = results?.getCharSequence(KEY_NOTIFICATION_REPLY)?.toString()?.trim().orEmpty()
                if (replyText.isNotBlank()) {
                    clearUserHardKillGate()
                    promoteToForeground(
                        title = "TapMind",
                        body = "Thinking...",
                        badge = "THINKING",
                        isPaused = false,
                        isRunning = true,
                        showHud = true
                    )
                    launchAgentTask(replyText, fromNotification = true)
                }
            }
            ACTION_PAUSE -> {
                voiceController.stopSpeaking()
                pauseExecution(
                    reason = "टास्क पॉज़ हो गया है — ▶ दबाकर आगे बढ़ाएँ या ✖ Close से बंद करें।",
                    speakAloud = true
                )
            }
            ACTION_RESUME -> {
                clearUserHardKillGate()
                resumeExecution()
            }
            ACTION_STOP -> {
                voiceController.stopSpeaking()
                stopExecution("Stopped by user.")
            }
            ACTION_HARD_KILL -> {
                executeEmergencyHardKill()
            }
            ACTION_START_NORMAL -> {
                val prompt = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                if (prompt.isNotBlank()) {
                    clearUserHardKillGate()
                    promoteToForeground(
                        title = "TapMind Live AI ⚡",
                        body = "जवाब तैयार हो रहा है...",
                        badge = "LIVE AI ⚡",
                        isPaused = false,
                        isRunning = true,
                        showHud = false
                    )
                    handleNormalModeMessage(prompt, fromVoice = false)
                }
            }
            ACTION_AUTO_ROUTE_MESSAGE -> {
                val prompt = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                val fromVoice = intent.getBooleanExtra(EXTRA_FROM_VOICE, false)
                if (prompt.isNotBlank()) {
                    clearUserHardKillGate()
                    promoteToForeground(
                        title = "TapMind Auto AI 🤖",
                        body = "AI मोड समझ रहा है (Task vs Normal)...",
                        badge = "AUTO ROUTE 🤖",
                        isPaused = false,
                        isRunning = true,
                        showHud = false
                    )
                    routeUserIntentWithAi(prompt, fromVoice = fromVoice)
                }
            }
            ACTION_CONNECT_NORMAL_LIVE_WS -> {
                val startVoice = intent.getBooleanExtra(EXTRA_START_VOICE_LOOP, true)
                connectNormalLiveWsSession(startVoiceLoop = startVoice)
            }
            ACTION_DISCONNECT_NORMAL_LIVE_WS -> {
                disconnectNormalLiveWsSession()
            }
            ACTION_CONNECT_TASK_LIVE_WS -> {
                val startVoice = intent.getBooleanExtra(EXTRA_START_VOICE_LOOP, true)
                connectTaskLiveWsSession(startVoiceLoop = startVoice)
            }
            ACTION_DISCONNECT_TASK_LIVE_WS -> {
                disconnectTaskLiveWsSession()
            }
            ACTION_NORMAL_VOICE_TURN -> {
                promoteToForeground(
                    title = "TapMind Live AI 🎙️",
                    body = "सुन रहा हूँ... बोलिए",
                    badge = "LIVE VOICE 🎙️",
                    isPaused = false,
                    isRunning = true,
                    showHud = false,
                    includeMicrophone = true
                )
                triggerNormalModeVoiceTurn()
            }
            ACTION_SYNC_ACTIVATION_MODE -> {
                AgentRuntimeState.ensureVaultLoaded(applicationContext)
                syncActivationModeEngine()
            }
            ACTION_START_LECTURE_REC -> {
                val micName = intent.getStringExtra(EXTRA_MIC_SOURCE)
                val source = runCatching { LectureMicSource.valueOf(micName.orEmpty()) }
                    .getOrDefault(AgentRuntimeState.state.value.lectureMicSource)
                startLectureRecordingInService(source)
            }
            ACTION_STOP_LECTURE_REC -> {
                stopLectureRecordingAndGeneratePdf()
            }
            ACTION_SPEAK_BAND_ONLY -> {
                val text = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                val lang = intent.getStringExtra(EXTRA_LANG_TAG)?.trim().orEmpty().ifBlank { "hi-IN" }
                if (text.isNotBlank()) {
                    voiceController.speakSmartBandTextNonBlocking(text, languageTag = lang, flushQueue = true)
                }
            }
            ACTION_START_TIMER -> {
                val sec = intent.getIntExtra(EXTRA_TIMER_SECONDS, 0)
                val label = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty().ifBlank { "Study Timer" }
                if (sec > 0) startStudyTimer(sec, label)
            }
            ACTION_CANCEL_TIMER -> {
                cancelStudyTimer(speakConfirmation = true)
            }
            ACTION_TRIGGER_SOS -> {
                triggerEmergencySosInService()
            }
            ACTION_OFFLINE_UTILITY -> {
                runOfflineUtilitySummaryInService()
            }
            ACTION_PROVIDER_CONFIG_UPDATED -> {
                serviceScope.launch(Dispatchers.IO) {
                    runCatching { normalLiveWsEngine.disconnect() }
                    runCatching { closePersistentTaskPipe() }
                    AgentRuntimeState.update {
                        it.copy(
                            isNormalLiveWsConnected = false,
                            isNormalLiveWsConnecting = false,
                            isTaskLiveWsConnected = false,
                            isTaskLiveWsConnecting = false
                        )
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val st = AgentRuntimeState.state.value
        val keepWakeAlive = !isHardKilledByUser &&
            (st.isHeyMindWakeWordEnabled || st.activationMode == BandActivationMode.WAKE_WORD) &&
            PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        if (keepWakeAlive) {
            runCatching {
                val restartIntent = Intent(applicationContext, TapMindBootReceiver::class.java).apply {
                    action = TapMindBootReceiver.ACTION_RESTART_WAKE_SERVICE
                    setPackage(packageName)
                }
                val pi = PendingIntent.getBroadcast(
                    applicationContext,
                    707,
                    restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val am = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
                am?.set(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    android.os.SystemClock.elapsedRealtime() + 1200L,
                    pi
                )
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    /**
     * 100% AI-Powered Auto-Intent Routing (ZERO hardcoded keyword lists!).
     * Classifies user intent dynamically via active AI root and routes to strictly isolated Task or Normal history + engine.
     */
    private fun routeUserIntentWithAi(userText: String, fromVoice: Boolean, keepTopHud: Boolean = false) {
        val cleanText = userText.trim()
        if (cleanText.isBlank()) return
        autoRouteJob?.cancel()
        autoRouteJob = serviceScope.launch {
            AgentRuntimeState.update {
                it.copy(
                    isNormalAiResponding = true,
                    liveStatusLine = "🤖 AI ऑटो-डिटेक्ट कर रहा है (Task vs Normal)...",
                    activeActionBadge = "AUTO AI 🤖"
                )
            }
            try {
                val decision = TapMindIntentRouter.classifyIntent(cleanText)
                val userDisplay = if (fromVoice) "🎙️ $cleanText" else cleanText
                when (decision.target) {
                    AutoRouteTarget.TASK -> {
                        AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.TASK_MODE)
                        AgentRuntimeState.update {
                            it.copy(
                                isNormalAiResponding = false,
                                lastAutoRouteDecision = "🤖 Auto → Task Mode (${decision.reason})",
                                liveStatusLine = "🤖 Task Mode चुना गया • शुरू हो रहा है...",
                                activeActionBadge = "TASK AUTO ⚡"
                            )
                        }
                        if (normalLiveVoiceLoopJob?.isActive == true) {
                            normalLiveVoiceLoopJob?.cancel()
                            normalLiveVoiceLoopJob = null
                            AgentRuntimeState.update { it.copy(isNormalLiveVoiceLoopActive = false) }
                        }
                        chatRepository.addUserMessage(userDisplay)
                        promoteToForeground(
                            title = "TapMind Task Mode ⚡",
                            body = cleanText,
                            badge = "TASK MODE ⚡",
                            isPaused = false,
                            isRunning = true,
                            showHud = true
                        )
                        launchAgentTask(cleanText, fromNotification = false)
                    }
                    AutoRouteTarget.NORMAL -> {
                        AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.NORMAL_MODE)
                        AgentRuntimeState.update {
                            it.copy(
                                lastAutoRouteDecision = "🤖 Auto → Normal Live AI (${decision.reason})",
                                liveStatusLine = "⚡ Normal Live AI जवाब दे रहा है...",
                                activeActionBadge = "NORMAL LIVE ⚡"
                            )
                        }
                        chatRepository.addNormalUserMessage(userDisplay)
                        handleNormalModeMessage(cleanText, fromVoice = fromVoice, showHudOverlay = keepTopHud)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Auto intent routing error: ${e.message}, defaulting to Normal AI")
                AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.NORMAL_MODE)
                chatRepository.addNormalUserMessage(if (fromVoice) "🎙️ $cleanText" else cleanText)
                handleNormalModeMessage(cleanText, fromVoice = fromVoice, showHudOverlay = keepTopHud)
            }
        }
    }

    /**
     * Connects persistent single-connect Gemini Live WebSocket ONCE for Normal AI Mode and optionally starts
     * the continuous Voice-First hands-free conversation loop until the user explicitly taps Disconnect.
     */
    private fun connectNormalLiveWsSession(startVoiceLoop: Boolean) {
        val bandState = bandManager.refreshState()
        if (!bandState.isAppUnlockedForBand) {
            serviceScope.launch {
                val lockMsg = "🔒 Smart Band Hardware Lock ON है — पहले Bluetooth Band कनेक्ट करें या Band Hub में Lock ऑफ़ करें।"
                chatRepository.addNormalSystemMessage(lockMsg, badge = "BAND LOCKED 🔒")
            }
            return
        }

        val canUseMic = startVoiceLoop && PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        promoteToForeground(
            title = "TapMind Live AI ⚡",
            body = if (canUseMic) "Gemini Live WebSocket कनेक्ट हो रहा है (Voice-First)..." else "Gemini Live WebSocket कनेक्ट हो रहा है...",
            badge = "CONNECTING ⚡",
            isPaused = false,
            isRunning = true,
            showHud = false,
            includeMicrophone = canUseMic
        )

        serviceScope.launch {
            AgentRuntimeState.update {
                it.copy(
                    isNormalLiveWsConnecting = true,
                    liveStatusLine = "⚡ Live Voice सेशन कनेक्ट हो रहा है...",
                    activeActionBadge = "LIVE WS ⚡"
                )
            }
            val info = normalLiveWsEngine.connect(forceReconnect = false, forceLiveWebSocket = true)
            val searchTag = if (info.googleSearchEnabled) " • Live Search" else ""
            AgentRuntimeState.update {
                it.copy(
                    isNormalLiveWsConnecting = false,
                    isNormalLiveWsConnected = true,
                    normalLiveWsModel = info.modelName,
                    normalLiveWsLatencyMs = info.latencyMs,
                    activeModel = "${info.modelName}$searchTag",
                    liveStatusLine = if (canUseMic) {
                        "🎙️ Live Voice ON (${info.modelName}) • सीधे बोलिए (2.5s silence auto-send)"
                    } else {
                        "⚡ Live Connected (${info.modelName}) • टाइप या बोलकर बात करें"
                    },
                    activeActionBadge = "LIVE VOICE 🎙️"
                )
            }
            chatRepository.addNormalSystemMessage(
                text = if (info.connected) {
                    "⚡ Live WebSocket + Hands-Free Voice चालू (${info.modelName}, ${info.latencyMs}ms)$searchTag। AI के बोलने के बाद माइक अपने आप ऑन होगा — बस सीधे बोलते रहिए!"
                } else {
                    "🎙️ Hands-Free Live Voice सेशन चालू (${info.modelName}$searchTag)। AI के जवाब के बाद माइक ऑटो-ऑन होगा और 2-3 सेकंड चुप रहने पर ऑटो-सेंड हो जाएगा!"
                },
                badge = if (info.connected) "LIVE WS ⚡" else "LIVE VOICE 🎙️"
            )
            if (canUseMic) {
                startNormalLiveVoiceLoop()
            }
        }
    }

    private fun startNormalLiveVoiceLoop() {
        if (normalLiveVoiceLoopJob?.isActive == true) return
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) return
        AgentRuntimeState.update { it.copy(isNormalLiveVoiceLoopActive = true) }

        normalLiveVoiceLoopJob = serviceScope.launch {
            // Release wake-word recognizer cleanly before starting continuous Normal Mode voice loop
            voiceController.stopHeyMindWakeWordAndReleaseMic(hardwareSettleDelayMs = 260L)
            while (isActive && AgentRuntimeState.state.value.isNormalLiveWsConnected) {
                val st = AgentRuntimeState.state.value
                if (st.isNormalAiResponding || st.isSpeaking || st.isRecordingLecture || st.status == AgentRunStatus.RUNNING) {
                    delay(400L)
                    continue
                }
                val langTag = if (st.translatorMode == TranslatorDirection.EN_TO_HI) "en-IN" else "hi-IN"
                val spoken = voiceController.listenForUserVoiceReply(
                    timeoutMs = 14_000L,
                    languageTag = langTag,
                    updateAgentStatusToAsking = false
                )
                if (!isActive || !AgentRuntimeState.state.value.isNormalLiveWsConnected) break
                val cleanSpoken = spoken?.trim().orEmpty()
                // Smart Noise Filter: ignore background noise / 1-char blips / fillers; only send valid speech!
                if (TapMindVoiceController.isValidVoiceUtterance(cleanSpoken)) {
                    if (AgentRuntimeState.state.value.isAutoIntentRoutingEnabled) {
                        val decision = TapMindIntentRouter.classifyIntent(cleanSpoken)
                        if (decision.target == AutoRouteTarget.TASK) {
                            AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.TASK_MODE)
                            AgentRuntimeState.update {
                                it.copy(
                                    isNormalLiveVoiceLoopActive = false,
                                    lastAutoRouteDecision = "🤖 Auto → Task Mode (${decision.reason})"
                                )
                            }
                            chatRepository.addUserMessage("🎙️ $cleanSpoken")
                            launchAgentTask(cleanSpoken, fromNotification = false)
                            break
                        } else {
                            AgentRuntimeState.update {
                                it.copy(lastAutoRouteDecision = "🤖 Auto → Normal Live AI (${decision.reason})")
                            }
                        }
                    }
                    chatRepository.addNormalUserMessage("🎙️ $cleanSpoken")
                    handleNormalModeMessage(cleanSpoken, fromVoice = true)
                    normalAiJob?.join()
                    // Brief acoustic settle after AI finishes speaking before reopening mic automatically
                    delay(380L)
                } else {
                    delay(280L)
                }
            }
            AgentRuntimeState.update { it.copy(isNormalLiveVoiceLoopActive = false) }
        }
    }

    private fun disconnectNormalLiveWsSession() {
        normalLiveVoiceLoopJob?.cancel()
        normalLiveVoiceLoopJob = null
        normalAiJob?.cancel()
        normalAiJob = null
        voiceController.stopSpeaking()
        serviceScope.launch {
            normalLiveWsEngine.disconnect()
            AgentRuntimeState.update {
                it.copy(
                    isNormalLiveWsConnected = false,
                    isNormalLiveWsConnecting = false,
                    isNormalLiveVoiceLoopActive = false,
                    isNormalAiResponding = false,
                    normalLivePartialTranscript = "",
                    liveStatusLine = "Live Voice Disconnected • दोबारा चालू करने के लिए टैप करें",
                    activeActionBadge = "DISCONNECTED"
                )
            }
            chatRepository.addNormalSystemMessage(
                text = "🔴 Live Voice / WebSocket सेशन डिस्कनेक्ट कर दिया गया है।",
                badge = "DISCONNECTED"
            )
            updateLiveNotificationAndHud(
                title = "TapMind Ready",
                body = "Live Session Disconnected",
                badge = "IDLE",
                isPaused = false,
                isRunning = false,
                showHud = false
            )
            if (AgentRuntimeState.state.value.activationMode == BandActivationMode.WAKE_WORD) {
                voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 700L)
            }
        }
    }

    /**
     * Connects ONE unified persistent Task Mode tunnel (using the active Settings root:
     * Firebase Free / My Gemini Key / My Groq Key) — reused in 0ms by every Task command!
     */
    private fun connectTaskLiveWsSession(startVoiceLoop: Boolean) {
        val canUseMic = startVoiceLoop && PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        promoteToForeground(
            title = "TapMind Task Live ⚡",
            body = if (canUseMic) "Task Live Tunnel कनेक्ट हो रहा है (Voice-First)..." else "Task Live Tunnel कनेक्ट हो रहा है...",
            badge = "CONNECTING ⚡",
            isPaused = false,
            isRunning = true,
            showHud = false,
            includeMicrophone = canUseMic
        )

        serviceScope.launch {
            AgentRuntimeState.update {
                it.copy(
                    isTaskLiveWsConnecting = true,
                    liveStatusLine = "⚡ Task Mode Live Tunnel से जुड़ रहा है...",
                    activeActionBadge = "TASK LIVE ⚡"
                )
            }
            try {
                val endpoint = AiProviderConfigStore.resolveEndpoint()
                val pipe = acquireOrReusePersistentTaskPipe(endpoint, forceLiveWebSocket = true)
                    ?: throw IllegalStateException("Active provider could not initialize Task Live pipe.")
                val latencyMs = pipe.connect()
                val modelUsed = extractConnectedModelFromPipe(
                    pipe,
                    fallback = endpoint.selectedModel.ifBlank { endpoint.providerLabel }
                )
                AgentRuntimeState.update {
                    it.copy(
                        isTaskLiveWsConnecting = false,
                        isTaskLiveWsConnected = true,
                        taskLiveWsModel = modelUsed,
                        taskLiveWsLatencyMs = latencyMs,
                        activeModel = "$modelUsed • Live Search",
                        liveStatusLine = if (canUseMic) {
                            "⚡ Task Live Connected ($modelUsed) • सीधे टास्क बोलिए"
                        } else {
                            "⚡ Task Live Connected ($modelUsed) • टास्क बोलें या लिखें"
                        },
                        activeActionBadge = "TASK LIVE ⚡"
                    )
                }
                chatRepository.addSystemMessage(
                    text = "⚡ Task Mode Single Tunnel कनेक्ट हो गया ($modelUsed, ${latencyMs}ms)। अब इसी एक तेज़ कनेक्शन पर लगातार सारे टास्क चलेंगे (कोई डुप्लीकेट WebSocket नहीं)!",
                    badge = "TASK LIVE ⚡"
                )
                if (canUseMic) {
                    startTaskLiveVoiceLoop()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Log.e(TAG, "Task Live connect error: ${e.message}", e)
                AgentRuntimeState.update {
                    it.copy(
                        isTaskLiveWsConnecting = false,
                        isTaskLiveWsConnected = false,
                        liveStatusLine = "Task Live error: ${e.message?.take(90) ?: "Retry"}",
                        activeActionBadge = "RETRY"
                    )
                }
                chatRepository.addErrorMessage(
                    "Task Live Tunnel कनेक्ट नहीं हो सका: ${e.message?.take(140) ?: "Unknown error"}"
                )
            }
        }
    }

    private fun startTaskLiveVoiceLoop() {
        if (taskLiveVoiceLoopJob?.isActive == true) return
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) return
        AgentRuntimeState.update { it.copy(isTaskLiveVoiceLoopActive = true) }

        taskLiveVoiceLoopJob = serviceScope.launch {
            voiceController.stopHeyMindWakeWordAndReleaseMic(hardwareSettleDelayMs = 260L)
            while (isActive && AgentRuntimeState.state.value.isTaskLiveWsConnected) {
                val st = AgentRuntimeState.state.value
                val isBusyWithActiveTask = st.status == AgentRunStatus.RUNNING ||
                    st.status == AgentRunStatus.PLANNING ||
                    st.status == AgentRunStatus.ASKING_USER_VOICE ||
                    (st.status == AgentRunStatus.PAUSED && !st.isTaskCompletedPaused)
                if (isBusyWithActiveTask || st.isSpeaking || st.isRecordingLecture || st.isNormalAiResponding) {
                    delay(500L)
                    continue
                }
                val spoken = voiceController.listenForUserVoiceReply(
                    timeoutMs = 12_000L,
                    languageTag = "hi-IN",
                    updateAgentStatusToAsking = false
                )
                if (!isActive || !AgentRuntimeState.state.value.isTaskLiveWsConnected) break
                val cleanSpoken = spoken?.trim().orEmpty()
                if (TapMindVoiceController.isValidVoiceUtterance(cleanSpoken)) {
                    if (AgentRuntimeState.state.value.isAutoIntentRoutingEnabled) {
                        val decision = TapMindIntentRouter.classifyIntent(cleanSpoken)
                        if (decision.target == AutoRouteTarget.NORMAL) {
                            AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.NORMAL_MODE)
                            AgentRuntimeState.update {
                                it.copy(lastAutoRouteDecision = "🤖 Auto → Normal Live AI (${decision.reason})")
                            }
                            chatRepository.addNormalUserMessage("🎙️ $cleanSpoken")
                            handleNormalModeMessage(cleanSpoken, fromVoice = true)
                            normalAiJob?.join()
                            continue
                        } else {
                            AgentRuntimeState.update {
                                it.copy(lastAutoRouteDecision = "🤖 Auto → Task Live (${decision.reason})")
                            }
                        }
                    }
                    AgentRuntimeState.setActiveAppMode(applicationContext, TapMindAppMode.TASK_MODE)
                    chatRepository.addUserMessage("🎙️ $cleanSpoken")
                    promoteToForeground(
                        title = "TapMind Task Live ⚡",
                        body = cleanSpoken,
                        badge = "TASK LIVE ⚡",
                        isPaused = false,
                        isRunning = true,
                        showHud = true,
                        includeMicrophone = true
                    )
                    launchAgentTask(cleanSpoken, fromNotification = false)
                    delay(1200L)
                } else {
                    delay(350L)
                }
            }
            AgentRuntimeState.update { it.copy(isTaskLiveVoiceLoopActive = false) }
        }
    }

    private fun disconnectTaskLiveWsSession() {
        taskLiveVoiceLoopJob?.cancel()
        taskLiveVoiceLoopJob = null
        voiceController.stopSpeaking()
        serviceScope.launch {
            closePersistentTaskPipe()
            AgentRuntimeState.update {
                it.copy(
                    isTaskLiveWsConnected = false,
                    isTaskLiveWsConnecting = false,
                    isTaskLiveVoiceLoopActive = false,
                    liveGoogleSearchStatus = "",
                    liveStatusLine = "Task Live Session Disconnected • दोबारा कनेक्ट करने के लिए टैप करें",
                    activeActionBadge = "DISCONNECTED"
                )
            }
            chatRepository.addSystemMessage(
                text = "🔴 Task Mode Live Tunnel यूज़र द्वारा डिस्कनेक्ट कर दिया गया है।",
                badge = "DISCONNECTED"
            )
            updateLiveNotificationAndHud(
                title = "TapMind Ready",
                body = "Task Live Session Disconnected",
                badge = "IDLE",
                isPaused = false,
                isRunning = false,
                showHud = false
            )
            if (AgentRuntimeState.state.value.activationMode == BandActivationMode.WAKE_WORD) {
                voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 700L)
            }
        }
    }

    private fun handleNormalModeMessage(
        userText: String,
        fromVoice: Boolean,
        showHudOverlay: Boolean = false
    ) {
        val bandState = bandManager.refreshState()
        if (!bandState.isAppUnlockedForBand) {
            serviceScope.launch {
                val lockMsg = "🔒 TapMind Smart Band Locked: कृपया अपना अधिकृत Bluetooth Band (${bandState.authorizedBandName.ifBlank { "M3 Speaker" }}) कनेक्ट करें या Band Hub में Hardware Lock ऑफ़ करें।"
                chatRepository.addNormalSystemMessage(text = lockMsg, badge = "BAND LOCKED 🔒")
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "🔒 Band Disconnected — Connect M3 Band",
                        activeActionBadge = "BAND LOCKED 🔒",
                        lastBandAudioBlockedNotice = lockMsg
                    )
                }
            }
            return
        }

        // First check direct local utilities (Offline Time/Date/Battery, Timer, SOS, Translator toggle, Lecture Rec)
        val localUtility = TapMindUtilityEngine.matchLocalUtilityCommand(applicationContext, userText)
        if (localUtility != null) {
            when (localUtility) {
                is LocalUtilityMatch.OfflineReply -> {
                    serviceScope.launch {
                        chatRepository.addNormalAiReplyMessage(localUtility.displayText, badge = "OFFLINE UTILITY ⚡")
                        AgentRuntimeState.update {
                            it.copy(
                                isNormalAiResponding = false,
                                liveStatusLine = localUtility.spokenHindi,
                                activeActionBadge = "OFFLINE ⚡"
                            )
                        }
                        voiceController.speakDevanagariAndWait(localUtility.spokenHindi, flushQueue = true)
                    }
                    return
                }
                is LocalUtilityMatch.StartTimer -> {
                    startStudyTimer(localUtility.durationSeconds, localUtility.label)
                    return
                }
                LocalUtilityMatch.CancelTimer -> {
                    cancelStudyTimer(speakConfirmation = true)
                    return
                }
                is LocalUtilityMatch.SwitchTranslator -> {
                    AgentRuntimeState.setTranslatorMode(applicationContext, localUtility.direction)
                    serviceScope.launch {
                        val msg = when (localUtility.direction) {
                            TranslatorDirection.OFF -> "लाइव ट्रांसलेटर मोड बंद कर दिया गया है।"
                            TranslatorDirection.HI_TO_EN -> "हिंदी से इंग्लिश लाइव ट्रांसलेटर चालू है। अब हिंदी में बोलिए।"
                            TranslatorDirection.EN_TO_HI -> "इंग्लिश से हिंदी लाइव ट्रांसलेटर चालू है। अब इंग्लिश में बोलिए।"
                        }
                        chatRepository.addNormalAiReplyMessage("🌐 $msg", badge = "TRANSLATOR 🌐")
                        AgentRuntimeState.update { it.copy(isNormalAiResponding = false) }
                        voiceController.speakDevanagariAndWait(msg, flushQueue = true)
                    }
                    return
                }
                LocalUtilityMatch.TriggerSos -> {
                    triggerEmergencySosInService()
                    return
                }
                LocalUtilityMatch.StartLectureRecording -> {
                    startLectureRecordingInService(AgentRuntimeState.state.value.lectureMicSource)
                    return
                }
                LocalUtilityMatch.StopLectureRecording -> {
                    stopLectureRecordingAndGeneratePdf()
                    return
                }
            }
        }

        // If offline and not a utility, give helpful offline response strictly in Normal history
        if (!TapMindUtilityEngine.isNetworkOnline(applicationContext)) {
            serviceScope.launch {
                val offlineMsg = "इंटरनेट अभी बंद है। ऑफलाइन मोड में आप मुझसे समय, तारीख, फ़ोन बैटरी, बैंड स्टेटस या स्टडी टाइमर पूछ सकते हैं।"
                chatRepository.addNormalAiReplyMessage("📡 Offline Mode: $offlineMsg", badge = "OFFLINE 📡")
                AgentRuntimeState.update { it.copy(isNormalAiResponding = false) }
                voiceController.speakDevanagariAndWait(offlineMsg, flushQueue = true)
            }
            return
        }

        normalAiJob?.cancel()
        normalAiJob = serviceScope.launch {
            AgentRuntimeState.update {
                it.copy(
                    isNormalAiResponding = true,
                    normalLivePartialTranscript = "",
                    liveStatusLine = "⚡ Live AI जवाब तैयार कर रहा है...",
                    activeActionBadge = "NORMAL LIVE ⚡"
                )
            }
            try {
                val translatorDir = AgentRuntimeState.state.value.translatorMode
                val result = normalLiveWsEngine.sendTurnAndAwaitReply(
                    userMessage = userText,
                    translatorDirection = translatorDir,
                    onPartialText = { partial ->
                        AgentRuntimeState.update {
                            it.copy(
                                normalLivePartialTranscript = partial,
                                isNormalLiveWsConnected = normalLiveWsEngine.isConnected || it.isNormalLiveWsConnected,
                                normalLiveWsModel = normalLiveWsEngine.connectedModel
                            )
                        }
                    }
                )
                val memoryTag = if (result.savedMemories.isNotEmpty()) {
                    "\n🧠 Memory Saved: ${result.savedMemories.joinToString(", ") { "${it.first} = ${it.second}" }}"
                } else ""
                chatRepository.addNormalAiReplyMessage(
                    text = "${result.displayText}$memoryTag",
                    badge = when {
                        translatorDir != TranslatorDirection.OFF -> "TRANSLATOR 🌐"
                        result.usedLiveSearch -> "LIVE SEARCH 🌐"
                        else -> "LIVE AI ⚡"
                    }
                )
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        isNormalLiveWsConnected = normalLiveWsEngine.isConnected || it.isNormalLiveWsConnected,
                        normalLiveWsModel = normalLiveWsEngine.connectedModel,
                        normalLiveWsLatencyMs = normalLiveWsEngine.connectLatencyMs,
                        normalLivePartialTranscript = "",
                        activeModel = result.modelUsed,
                        liveStatusLine = result.displayText.take(120),
                        activeActionBadge = if (normalLiveWsEngine.isConnected) "LIVE WS ⚡" else "NORMAL AI ⚡"
                    )
                }
                updateLiveNotificationAndHud(
                    title = "TapMind Live AI ⚡",
                    body = result.displayText.take(140),
                    badge = "LIVE AI ⚡",
                    isPaused = false,
                    isRunning = AgentRuntimeState.state.value.isNormalLiveVoiceLoopActive,
                    showHud = showHudOverlay
                )
                voiceController.speakDevanagariAndWait(
                    devanagariText = result.spokenText,
                    flushQueue = true,
                    languageTag = result.spokenLanguageTag
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Normal AI turn error: ${e.message}", e)
                val errHindi = "अभी सर्वर से जुड़ने में दिक्कत आ रही है। कृपया दुबारा पूछें।"
                chatRepository.addNormalErrorMessage("Normal AI Error: ${e.message?.take(140) ?: "Unknown"}")
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        normalLivePartialTranscript = "",
                        liveStatusLine = errHindi,
                        activeActionBadge = "RETRY"
                    )
                }
                voiceController.speakDevanagariAndWait(errHindi, flushQueue = true)
            } finally {
                AgentRuntimeState.update {
                    it.copy(
                        isNormalAiResponding = false,
                        normalLivePartialTranscript = ""
                    )
                }
                if (AgentRuntimeState.state.value.activationMode == BandActivationMode.WAKE_WORD &&
                    fromVoice &&
                    !AgentRuntimeState.state.value.isNormalLiveVoiceLoopActive
                ) {
                    voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 900L)
                }
            }
        }
    }

    private fun triggerNormalModeVoiceTurn() {
        val bandState = bandManager.refreshState()
        if (!bandState.isAppUnlockedForBand) {
            serviceScope.launch {
                chatRepository.addNormalSystemMessage(
                    text = "🔒 Smart Band कनेक्ट नहीं है — पहले Bluetooth Band (${bandState.authorizedBandName.ifBlank { "M3" }}) कनेक्ट करें या Hardware Lock ऑफ़ करें।",
                    badge = "BAND LOCKED 🔒"
                )
            }
            return
        }
        normalAiJob?.cancel()
        normalAiJob = serviceScope.launch {
            val langTag = if (AgentRuntimeState.state.value.translatorMode == TranslatorDirection.EN_TO_HI) "en-IN" else "hi-IN"
            val spoken = voiceController.listenForUserVoiceReply(
                timeoutMs = 10_500L,
                languageTag = langTag,
                updateAgentStatusToAsking = false
            )
            if (!spoken.isNullOrBlank()) {
                if (AgentRuntimeState.state.value.isAutoIntentRoutingEnabled) {
                    routeUserIntentWithAi(spoken, fromVoice = true)
                } else {
                    chatRepository.addNormalUserMessage("🎙️ $spoken")
                    handleNormalModeMessage(spoken, fromVoice = true)
                }
            } else {
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "आवाज़ सुनाई नहीं दी — Live Voice शुरू करें या दोबारा बोलें",
                        activeActionBadge = "LIVE READY ⚡"
                    )
                }
                if (AgentRuntimeState.state.value.activationMode == BandActivationMode.WAKE_WORD) {
                    voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 800L)
                }
            }
        }
    }

    private fun startAlwaysOnLiveLoop() {
        if (alwaysOnLiveJob?.isActive == true) return
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) return
        promoteToForeground(
            title = "TapMind • Always-On Live Band 🎧",
            body = "बिना बटन और बिना वेक-वर्ड लगातार बातचीत चालू है",
            badge = "LIVE BAND 🎧",
            isPaused = false,
            isRunning = true,
            showHud = false,
            includeMicrophone = true
        )
        alwaysOnLiveJob = serviceScope.launch {
            while (isActive && AgentRuntimeState.state.value.activationMode == BandActivationMode.ALWAYS_ON_LIVE) {
                val st = AgentRuntimeState.state.value
                if (st.isRecordingLecture || st.isNormalAiResponding || st.isSpeaking || st.status == AgentRunStatus.RUNNING) {
                    delay(700L)
                    continue
                }
                val bandState = bandManager.refreshState()
                if (!bandState.isAppUnlockedForBand) {
                    delay(1500L)
                    continue
                }
                val langTag = if (st.translatorMode == TranslatorDirection.EN_TO_HI) "en-IN" else "hi-IN"
                val spoken = voiceController.listenForUserVoiceReply(
                    timeoutMs = 9_500L,
                    languageTag = langTag,
                    updateAgentStatusToAsking = false
                )
                if (!spoken.isNullOrBlank()) {
                    if (AgentRuntimeState.state.value.isAutoIntentRoutingEnabled) {
                        routeUserIntentWithAi(spoken, fromVoice = true)
                        autoRouteJob?.join()
                        normalAiJob?.join()
                    } else if (AgentRuntimeState.state.value.activeAppMode == TapMindAppMode.NORMAL_MODE) {
                        chatRepository.addNormalUserMessage("🎙️ $spoken")
                        handleNormalModeMessage(spoken, fromVoice = true)
                        normalAiJob?.join()
                    } else {
                        chatRepository.addUserMessage("🎙️ $spoken")
                        launchAgentTask(spoken, fromNotification = false)
                        delay(1500L)
                    }
                } else {
                    delay(450L)
                }
            }
        }
    }

    private fun stopAlwaysOnLiveLoop() {
        alwaysOnLiveJob?.cancel()
        alwaysOnLiveJob = null
    }

    private fun startStudyTimer(durationSeconds: Int, label: String) {
        studyTimerJob?.cancel()
        val mins = durationSeconds / 60
        val secs = durationSeconds % 60
        val humanDur = when {
            mins > 0 && secs > 0 -> "$mins मिनट $secs सेकंड"
            mins > 0 -> "$mins मिनट"
            else -> "$secs सेकंड"
        }
        AgentRuntimeState.update {
            it.copy(
                activeTimerLabel = label,
                activeTimerRemainingSec = durationSeconds,
                liveStatusLine = "⏱️ $label चालू ($humanDur)"
            )
        }
        serviceScope.launch {
            chatRepository.addNormalAiReplyMessage(
                text = "⏱️ $label सेट हो गया है ($humanDur)। समय पूरा होने पर आपके Smart Band पर अलर्ट मिलेगा।",
                badge = "TIMER ⏱️"
            )
            voiceController.speakDevanagariNonBlocking("$humanDur का $label शुरू हो गया है।", flushQueue = true)
        }
        studyTimerJob = serviceScope.launch {
            var remaining = durationSeconds
            while (remaining > 0 && isActive) {
                AgentRuntimeState.update { it.copy(activeTimerRemainingSec = remaining) }
                delay(1000L)
                remaining--
            }
            if (isActive) {
                AgentRuntimeState.update {
                    it.copy(
                        activeTimerLabel = "",
                        activeTimerRemainingSec = 0,
                        liveStatusLine = "⏰ $label पूरा हो गया!"
                    )
                }
                val alertHindi = "ध्यान दें! आपका $label पूरा हो गया है।"
                chatRepository.addNormalAiReplyMessage("⏰ $alertHindi", badge = "TIMER DONE ⏰")
                updateLiveNotificationAndHud(
                    title = "TapMind • ⏰ $label पूरा!",
                    body = alertHindi,
                    badge = "TIMER DONE",
                    isPaused = false,
                    isRunning = false,
                    showHud = false
                )
                voiceController.speakDevanagariAndWait(alertHindi, flushQueue = true)
            }
        }
    }

    private fun cancelStudyTimer(speakConfirmation: Boolean) {
        studyTimerJob?.cancel()
        studyTimerJob = null
        AgentRuntimeState.update {
            it.copy(activeTimerLabel = "", activeTimerRemainingSec = 0)
        }
        if (speakConfirmation) {
            serviceScope.launch {
                val msg = "स्टडी टाइमर रद्द कर दिया गया है।"
                chatRepository.addNormalAiReplyMessage("⏱️ $msg", badge = "TIMER OFF")
                voiceController.speakDevanagariNonBlocking(msg, flushQueue = true)
            }
        }
    }

    private fun triggerEmergencySosInService() {
        serviceScope.launch {
            val result = TapMindUtilityEngine.dispatchEmergencySos(applicationContext)
            chatRepository.addSystemMessage(text = result.displaySummary, badge = "EMERGENCY SOS 🚨")
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = result.spokenHindi,
                    activeActionBadge = "SOS 🚨",
                    lastBandHubFeedback = result.displaySummary
                )
            }
            voiceController.speakDevanagariAndWait(result.spokenHindi, flushQueue = true)
        }
    }

    private fun runOfflineUtilitySummaryInService() {
        serviceScope.launch {
            val report = TapMindUtilityEngine.buildOfflineStatusReport(applicationContext)
            val onlineLabel = if (TapMindUtilityEngine.isNetworkOnline(applicationContext)) "Online 🌐" else "Offline 📴"
            val fullSummary = "${report.displayText}\n📶 नेटवर्क: $onlineLabel"
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = "⚡ Offline Utility Checked",
                    lastBandHubFeedback = fullSummary
                )
            }
            chatRepository.addNormalAiReplyMessage(fullSummary, badge = "OFFLINE UTILITY ⚡")
            voiceController.speakDevanagariAndWait(report.spokenHindi, flushQueue = true)
        }
    }

    private fun startLectureRecordingInService(source: LectureMicSource) {
        if (lectureRecorder.isRecording) return
        if (!PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
            serviceScope.launch {
                val msg = "Class/Meeting रिकॉर्ड करने के लिए Microphone permission Allow करें।"
                AgentRuntimeState.update { it.copy(liveStatusLine = msg, activeActionBadge = "MIC NEEDED 🎙️") }
                chatRepository.addErrorMessage(msg)
            }
            return
        }
        serviceScope.launch {
            // Stop ALL active voice loops & SpeechRecognizers SYNCHRONOUSLY before claiming hardware mic!
            normalLiveVoiceLoopJob?.cancel()
            normalLiveVoiceLoopJob = null
            taskLiveVoiceLoopJob?.cancel()
            taskLiveVoiceLoopJob = null
            alwaysOnLiveJob?.cancel()
            alwaysOnLiveJob = null
            voiceController.stopSpeaking()
            AgentRuntimeState.update {
                it.copy(
                    isNormalLiveVoiceLoopActive = false,
                    isTaskLiveVoiceLoopActive = false,
                    liveStatusLine = "🎙️ माइक तैयार हो रहा है...",
                    activeActionBadge = "MIC INIT 🎙️"
                )
            }
            voiceController.stopHeyMindWakeWordAndReleaseMic(hardwareSettleDelayMs = 420L)

            acquireLongTaskWakeLock()
            promoteToForeground(
                title = "TapMind • 🔴 Lecture Recording चालू",
                body = "बैकग्राउंड में क्लास/मीटिंग रिकॉर्ड हो रही है — रोकने पर ऑटो Short Notes PDF बनेगा",
                badge = "REC 🔴",
                isPaused = false,
                isRunning = true,
                showHud = false,
                includeMicrophone = true
            )
            val result = withContext(Dispatchers.IO) {
                lectureRecorder.startRecordingWithDiagnostics(source)
            }
            if (!result.started) {
                releaseLongTaskWakeLock()
                val errText = result.errorMessage.ifBlank {
                    "ऑडियो रिकॉर्डिंग शुरू नहीं हो सकी। कृपया माइक अनुमति जाँचें।"
                }
                AgentRuntimeState.update {
                    it.copy(
                        isRecordingLecture = false,
                        lectureRecordingSeconds = 0,
                        liveStatusLine = errText,
                        activeActionBadge = "MIC ERROR"
                    )
                }
                chatRepository.addErrorMessage(errText)
                syncActivationModeEngine()
                return@launch
            }
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = "🔴 Lecture Recording चालू है — बोलिए या क्लास रिकॉर्ड होने दें",
                    activeActionBadge = "REC 🔴"
                )
            }
            lectureTickerJob?.cancel()
            lectureTickerJob = serviceScope.launch {
                while (isActive && lectureRecorder.isRecording) {
                    val sec = lectureRecorder.getElapsedSeconds()
                    AgentRuntimeState.update { it.copy(lectureRecordingSeconds = sec) }
                    delay(1000L)
                }
            }
        }
    }

    private fun stopLectureRecordingAndGeneratePdf() {
        lectureTickerJob?.cancel()
        lectureTickerJob = null
        val recorded = lectureRecorder.stopRecording()
        releaseLongTaskWakeLock()
        if (recorded == null) {
            serviceScope.launch {
                chatRepository.addSystemMessage("रिकॉर्डिंग बहुत छोटी थी, कृपया कम से कम 2-3 सेकंड रिकॉर्ड करें।", badge = "NOTES")
            }
            syncActivationModeEngine()
            return
        }
        serviceScope.launch {
            AgentRuntimeState.update {
                it.copy(
                    isProcessingLecturePdf = true,
                    liveStatusLine = "📄 AI आपके लेक्चर के Short Notes और PDF बना रहा है...",
                    activeActionBadge = "NOTES PDF 📄"
                )
            }
            voiceController.speakDevanagariNonBlocking(
                "रिकॉर्डिंग बंद हो गई है। अब मैं आपके लेक्चर के शॉर्ट नोट्स और पीडीएफ बना रहा हूँ।",
                flushQueue = true
            )
            try {
                val savedEntity = NotesPdfGenerator.generateNotesAndPdfFromAudio(applicationContext, recorded)
                chatRepository.saveLectureNote(savedEntity)
                chatRepository.addNormalAiReplyMessage(
                    text = "📄 Short Notes PDF तैयार: ${savedEntity.title} (${savedEntity.subject})\n${savedEntity.spokenSummaryHindi}",
                    badge = "NOTES PDF ✓"
                )
                AgentRuntimeState.update {
                    it.copy(
                        isProcessingLecturePdf = false,
                        liveStatusLine = "✅ Notes PDF तैयार: ${savedEntity.title}",
                        activeActionBadge = "PDF SAVED ✓"
                    )
                }
                updateLiveNotificationAndHud(
                    title = "TapMind • 📄 Short Notes PDF Ready",
                    body = "${savedEntity.title} — Notes PDF टैब में देखें और शेयर करें",
                    badge = "PDF READY ✓",
                    isPaused = false,
                    isRunning = false,
                    showHud = false
                )
                voiceController.speakDevanagariAndWait(savedEntity.spokenSummaryHindi, flushQueue = true)
            } catch (e: Throwable) {
                Log.e(TAG, "Notes PDF generation error: ${e.message}", e)
                chatRepository.addErrorMessage("Notes PDF बनाने में त्रुटि: ${e.message?.take(140) ?: "Unknown"}")
                AgentRuntimeState.update {
                    it.copy(
                        isProcessingLecturePdf = false,
                        liveStatusLine = "Notes PDF error",
                        activeActionBadge = "ERROR"
                    )
                }
                voiceController.speakDevanagariAndWait("माफ़ कीजिए, नोट्स पीडीएफ बनाने में त्रुटि आई है।", flushQueue = true)
            } finally {
                syncActivationModeEngine()
            }
        }
    }

    private fun triggerAssistantWakeupPopupAndListen() {
        executionJob?.cancel()
        executionJob = serviceScope.launch {
            val wakeHindi = "जी बताइए, क्या करना है?"
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.ASKING_USER_VOICE,
                    liveStatusLine = "🎙️ $wakeHindi",
                    activeActionBadge = "WAKE 🎙️"
                )
            }
            updateLiveNotificationAndHud(
                title = "TapMind • 🎙️ जी बताइए, क्या करना है?",
                body = "बोलिए क्या ओपन या सर्च करना है (✖ से कभी भी बंद करें)",
                badge = "WAKE 🎙️",
                isPaused = false,
                isRunning = true,
                isListeningMic = true,
                showHud = true
            )
            voiceController.speakDevanagariAndWait(wakeHindi)
            val spoken = voiceController.listenForUserVoiceReply(timeoutMs = 10_500L)
            if (!spoken.isNullOrBlank()) {
                chatRepository.addUserMessage("🎙️ $spoken")
                val eval = SuperAvonAiClient.interpretUserVoiceReplyWithAi(
                    questionAsked = wakeHindi,
                    userSpokenReply = spoken,
                    currentTaskGoal = activeLoopSession?.activeUserCommand.orEmpty()
                )
                when (eval.intent) {
                    UserVoiceReplyIntent.CLOSE_AGENT -> {
                        if (SuperAvonAiClient.isExplicitSelfCloseTapMindCommand(spoken)) {
                            val closeHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, मैं बंद हो रहा हूँ।" }
                            voiceController.speakDevanagariAndWait(closeHindi)
                            executeEmergencyHardKill()
                        } else {
                            launchAgentTask(eval.extractedCommand.ifBlank { spoken }, fromNotification = false)
                        }
                    }
                    UserVoiceReplyIntent.PAUSE_AGENT -> {
                        val pauseHindi = eval.spokenHindiResponse.ifBlank {
                            "आपके कहने पर पॉज़ हो गया हूँ — ऊपर पॉपअप से ▶ दबाएँ या अगला सुझाव क्लिक करें।"
                        }
                        pauseExecution(reason = pauseHindi, speakAloud = true)
                    }
                    UserVoiceReplyIntent.DECLINE_STEP -> {
                        val standbyHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, जब ज़रूरत हो बताइएगा।" }
                        chatRepository.addSystemMessage(standbyHindi, badge = "VOICE STANDBY")
                        voiceController.speakDevanagariAndWait(standbyHindi)
                        AgentRuntimeState.resetToIdle(standbyHindi)
                        updateLiveNotificationAndHud(
                            title = "TapMind • Standby Ready",
                            body = "जब ज़रूरत हो 🎙️ दबाएँ या Home होल्ड करें।",
                            badge = "READY",
                            isPaused = false,
                            isRunning = false,
                            showHud = true
                        )
                    }
                    UserVoiceReplyIntent.APPROVE,
                    UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION -> {
                        launchAgentTask(eval.extractedCommand.ifBlank { spoken }, fromNotification = false)
                    }
                }
            } else {
                updateLiveNotificationAndHud(
                    title = "TapMind • Ready on Screen",
                    body = "आवाज़ नहीं मिली — \"Hey Mind\" बोलें या ऊपर 🎙️ दबाएँ।",
                    badge = "READY 🎙️",
                    isPaused = false,
                    isRunning = false,
                    showHud = true
                )
                voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 900L)
            }
        }
    }

    private fun executeEmergencyHardKill() {
        isHardKilledByUser = true
        val prevSession = activeLoopSession
        val prevPipe = prevSession?.livePipe
        prevSession?.liveVideoStreamJob?.cancel()
        activeLoopSession = null
        pendingUpfrontFieldsDeferred?.cancel()
        pendingUpfrontFieldsDeferred = null
        executionJob?.cancel()
        executionJob = null
        autoRouteJob?.cancel()
        autoRouteJob = null
        normalAiJob?.cancel()
        normalAiJob = null
        lastPostedNotificationKey = ""
        voiceController.stopSpeaking()
        voiceController.stopHeyMindWakeWordListening()
        releaseLongTaskWakeLock()

        // Immediately latch & hide HUD, cancel notifications, and reset UI state SYNCHRONOUSLY before closing sockets!
        AgentRuntimeState.resetToIdle("Closed by user — all permissions intact, ready whenever you need.")
        runCatching {
            TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
            serviceFallbackHudOverlay.hide(explicitUserClose = true)
        }
        runCatching {
            notificationManager.cancel(NOTIFICATION_ID)
            notificationManager.cancelAll()
        }
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }

        serviceScope.launch(Dispatchers.IO) {
            closePipeIfEphemeral(prevPipe)
            closePersistentTaskPipe()
            runCatching {
                chatRepository.addSystemMessage(
                    text = "✖ Closed by user. AI & notification bar turned off cleanly (all permissions & history preserved).",
                    badge = "CLOSED ✖"
                )
            }
            withContext(Dispatchers.Main) {
                runCatching {
                    TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
                    serviceFallbackHudOverlay.hide(explicitUserClose = true)
                    notificationManager.cancel(NOTIFICATION_ID)
                    notificationManager.cancelAll()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun triggerManualVoiceListenFromNotification() {
        executionJob?.cancel()
        executionJob = serviceScope.launch {
            updateLiveNotificationAndHud(
                title = "TapMind • 🎙️ सुन रहा हूँ (Listening...)",
                body = "बोलिए आगे क्या करना है...",
                badge = "LISTENING 🎙️",
                isPaused = false,
                isRunning = true,
                isListeningMic = true
            )
            voiceController.speakDevanagariAndWait("बताइए, आगे क्या करना है?")
            val spoken = voiceController.listenForUserVoiceReply(timeoutMs = 10_000L)
            if (!spoken.isNullOrBlank()) {
                chatRepository.addUserMessage("🎙️ $spoken")
                val eval = SuperAvonAiClient.interpretUserVoiceReplyWithAi(
                    questionAsked = "बताइए, आगे क्या करना है?",
                    userSpokenReply = spoken,
                    currentTaskGoal = activeLoopSession?.activeUserCommand.orEmpty()
                )
                when (eval.intent) {
                    UserVoiceReplyIntent.CLOSE_AGENT -> {
                        if (SuperAvonAiClient.isExplicitSelfCloseTapMindCommand(spoken)) {
                            val closeHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, मैं बंद हो रहा हूँ।" }
                            voiceController.speakDevanagariAndWait(closeHindi)
                            executeEmergencyHardKill()
                        } else {
                            launchAgentTask(eval.extractedCommand.ifBlank { spoken }, fromNotification = false)
                        }
                    }
                    UserVoiceReplyIntent.PAUSE_AGENT -> {
                        val pauseHindi = eval.spokenHindiResponse.ifBlank {
                            "आपके कहने पर पॉज़ हो गया हूँ — ऊपर पॉपअप से ▶ दबाएँ या अगला सुझाव क्लिक करें।"
                        }
                        pauseExecution(reason = pauseHindi, speakAloud = true)
                    }
                    UserVoiceReplyIntent.DECLINE_STEP -> {
                        val standbyHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, मैंने रोक दिया है।" }
                        chatRepository.addSystemMessage(standbyHindi, badge = "VOICE STANDBY")
                        updateLiveNotificationAndHud(
                            title = "TapMind • Standby",
                            body = standbyHindi,
                            badge = "READY",
                            isPaused = false,
                            isRunning = false,
                            showHud = true
                        )
                        voiceController.speakDevanagariAndWait(standbyHindi)
                        AgentRuntimeState.resetToIdle(standbyHindi)
                    }
                    UserVoiceReplyIntent.APPROVE,
                    UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION -> {
                        launchAgentTask(eval.extractedCommand.ifBlank { spoken }, fromNotification = false)
                    }
                }
            } else {
                updateLiveNotificationAndHud(
                    title = "TapMind • Ready",
                    body = "आवाज़ नहीं मिली — ऊपर 🎙️ दबाएँ।",
                    badge = "READY 🎙️",
                    isPaused = false,
                    isRunning = false,
                    showHud = true
                )
            }
        }
    }

    private class AgentLoopSessionState(
        var activeUserCommand: String,
        val planResult: com.example.ai.AgentPlanResult,
        val isPlayStoreOnPhone: Boolean,
        val actionHistory: MutableList<String> = mutableListOf(),
        var stepNum: Int = 1,
        val failedElementsBlacklist: MutableSet<String> = mutableSetOf(),
        val unavailableAppsBlacklist: MutableSet<String> = mutableSetOf(),
        var lastClickedElementLabel: String? = null,
        var lastClickedElementId: Int? = null,
        var lastClickedPackage: String? = null,
        var sameTargetClickRepeatCount: Int = 0,
        var errorOrStuckStrikeCount: Int = 0,
        var consecutiveDownScrolls: Int = 0,
        var consecutiveUpScrolls: Int = 0,
        var activeSearchQueryInSession: String = "",
        var previousScreenSignature: String = "",
        var previousElementLabels: Set<String> = emptySet(),
        var identicalScreenCount: Int = 0,
        var firstStepLoadWaitDone: Boolean = false,
        var lastStepVerificationSummary: String = "",
        var lastStepConfirmedSuccess: Boolean = true,
        val milestones: MutableList<String> = mutableListOf(),
        val completedMilestones: MutableSet<Int> = mutableSetOf(),
        val workingMemoryNotes: MutableList<String> = mutableListOf(),
        val alreadySpokenHindiHistory: MutableList<String> = mutableListOf(),
        val requestedDeepAppXRayMap: MutableMap<String, String> = linkedMapOf(),
        var plannedSearchKeywords: String = "",
        var expectedEndScreen: String = "",
        val taskStartTimeMs: Long = System.currentTimeMillis(),
        var livePipe: LiveAgentPipe? = null,
        var liveVideoStreamJob: Job? = null,
        var rejectedLazyPauseCountOnScreen: Int = 0,
        var forceVisualAuditNextTurn: Boolean = false,
        var finalVerificationAuditCount: Int = 0,
        var checklistExhaustedAuditDoneAtCount: Int = -1,
        var livePipeBrokenFallenBackToStandard: Boolean = false,
        val recentScrollDirections: MutableList<String> = mutableListOf(),
        var consecutiveScrollCount: Int = 0,
        var blockedScrollLoopOnScreenCount: Int = 0,
        @Volatile var awaitingAiTurnResponse: Boolean = false
    )

    private fun launchAgentTask(initialUserCommand: String, fromNotification: Boolean) {
        // Smart Lock-Aware Task Execution (Pocket Mode):
        // If phone screen is locked during a Mobile Task (Mode 1), queue the command, alert strictly on Band,
        // and auto-execute immediately when the user unlocks the phone (ACTION_USER_PRESENT)!
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) {
            val unlockHindi = "यह मोबाइल टास्क है, कृपया फ़ोन अनलॉक करें। अनलॉक होते ही मैं अपने आप यह काम शुरू कर दूँगा।"
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.PAUSED,
                    activeGoal = initialUserCommand,
                    pendingUnlockTaskCommand = initialUserCommand,
                    liveStatusLine = "🔒 फ़ोन लॉक है — अनलॉक करते ही शुरू होगा: $initialUserCommand",
                    activeActionBadge = "UNLOCK PHONE 🔒",
                    isTaskCompletedPaused = false
                )
            }
            serviceScope.launch {
                chatRepository.addSystemMessage(
                    text = "🔒 Phone Locked: \"$initialUserCommand\" क्यू में है — फ़ोन अनलॉक होते ही TapMind अपने आप शुरू हो जाएगा।",
                    badge = "LOCK QUEUED 🔒"
                )
                voiceController.speakDevanagariAndWait(unlockHindi, flushQueue = true)
            }
            updateLiveNotificationAndHud(
                title = "TapMind • 🔒 फ़ोन अनलॉक करें",
                body = "अनलॉक होते ही शुरू होगा: $initialUserCommand",
                badge = "UNLOCK 🔒",
                isPaused = true,
                isRunning = false,
                showHud = false
            )
            return
        }

        // Clear any completed-paused flag when starting a fresh task
        AgentRuntimeState.update { it.copy(isTaskCompletedPaused = false, pendingUnlockTaskCommand = null) }

        // If the agent is currently PAUSED with a live session and the user selected a task-related suggestion
        // or replied from the Notification Bar, feed that guidance directly into the active session and resume!
        val existingSession = activeLoopSession
        if (fromNotification &&
            existingSession != null &&
            executionJob?.isActive == true &&
            AgentRuntimeState.state.value.status == AgentRunStatus.PAUSED
        ) {
            serviceScope.launch {
                chatRepository.addUserMessage("💡 $initialUserCommand")
            }
            existingSession.workingMemoryNotes.add("User Selected Suggestion / Reply on Pause: $initialUserCommand")
            existingSession.lastStepVerificationSummary =
                "User selected suggestion / replied from notification while paused: '$initialUserCommand'. Execute this immediately to continue the task!"
            existingSession.lastStepConfirmedSuccess = true
            resumeExecution()
            return
        }

        val previousSession = activeLoopSession
        val previousPipeToClose = previousSession?.livePipe
        previousSession?.liveVideoStreamJob?.cancel()
        executionJob?.cancel()
        acquireLongTaskWakeLock()
        executionJob = serviceScope.launch {
            closePipeIfEphemeral(previousPipeToClose)
            var currentSession: AgentLoopSessionState? = null
            try {
                val session = initializeSessionAndRunStep1(initialUserCommand, fromNotification)
                currentSession = session
                if (session != null) {
                    activeLoopSession = session
                    runContinuousExecutionLoop(session)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (t is OutOfMemoryError) {
                    System.gc()
                }
                Log.w(TAG, "Agent outer startup issue: ${t.message}")
            } finally {
                withContext(NonCancellable) {
                    if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING &&
                        AgentRuntimeState.state.value.status != AgentRunStatus.PAUSED
                    ) {
                        currentSession?.liveVideoStreamJob?.cancel()
                        activeLoopSession?.liveVideoStreamJob?.cancel()
                        closePipeIfEphemeral(currentSession?.livePipe)
                        closePipeIfEphemeral(activeLoopSession?.livePipe)
                        activeLoopSession = null
                        releaseLongTaskWakeLock()
                    }
                }
            }
        }
    }

    private suspend fun initializeSessionAndRunStep1(
        initialUserCommand: String,
        fromNotification: Boolean
    ): AgentLoopSessionState? {
        if (fromNotification) {
            chatRepository.addUserMessage(initialUserCommand)
        }

        chatRepository.resetTaskExecutionMemory()
        AgentRuntimeState.ensureVaultLoaded(applicationContext)

        // SINGLE-TUNNEL ROUTER:
        // Use the single unified persistent Task pipe if:
        //  - A persistent Task tunnel is already connected for the active provider, OR
        //  - Active provider uses Live WS, Direct Gemini Key, or Groq Live Pipe.
        // If Firebase Free + standard non-live model is selected (and user didn't open Live WS),
        // fall through cleanly to standard fast Firebase streaming without forcing WebSocket!
        val resolvedEndpoint = AiProviderConfigStore.resolveEndpoint()
        val hasMatchingOpenTaskPipe = persistentTaskPipe?.isConnected == true &&
            persistentTaskPipeFingerprint == computeTaskPipeFingerprint(resolvedEndpoint)
        if (hasMatchingOpenTaskPipe ||
            resolvedEndpoint.useGeminiLiveWebSocket ||
            resolvedEndpoint.useGeminiDirectApiKey ||
            resolvedEndpoint.useGroqLivePipe
        ) {
            return initializeUnifiedLivePipeSession(
                initialUserCommand = initialUserCommand,
                endpoint = resolvedEndpoint
            )
        }

        val liveA11yAtStart = waitForAccessibilityServiceReady(maxWaitMs = 1500L)
        val initialSnap = liveA11yAtStart?.captureScreenSnapshot()
        val currentForegroundPkg = initialSnap?.packageName
            ?.takeIf { it.isNotBlank() }
            ?: liveA11yAtStart?.getCurrentForegroundPackage()?.takeIf { it.isNotBlank() }
            .orEmpty()
        val initialScreenPreview = initialSnap?.elements?.joinToString("\n") { it.toPromptLine() }.orEmpty()
        val livePhoneNotifAndOtps = liveA11yAtStart?.getLivePhoneDataAndOtpSummary().orEmpty()
        val savedUserFieldsSummary = AgentRuntimeState.getSavedUserFieldsFormatted()

        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.PLANNING,
                activeGoal = initialUserCommand,
                currentStep = 0,
                liveStatusLine = "Inspecting phone state & building detailed step checklist...",
                activeActionBadge = "PLANNING 📋",
                pendingUpfrontInputs = null
            )
        }

        val appsSummary = AppLauncherHelper.getInstalledAppsSummary(applicationContext, forceRefresh = true)
        val isPlayStoreOnPhone = AppLauncherHelper.isPlayStoreInstalled(applicationContext)
        val currentSessionChatContext = chatRepository.getRecentSessionConversationForAi(limit = 6)

        val planResult = SuperAvonAiClient.generateDetailedPlan(
            userCommand = initialUserCommand,
            installedAppsSummary = appsSummary,
            currentForegroundPackage = currentForegroundPkg,
            currentScreenElementsPreview = initialScreenPreview,
            livePhoneDataAndOtps = livePhoneNotifAndOtps,
            savedUserFieldsSummary = savedUserFieldsSummary,
            recentChatConversationContext = currentSessionChatContext,
            isPlayStoreInstalled = isPlayStoreOnPhone
        )

        // MODE 0: Strict Explicit User Self-Close / Pause (NEVER auto-close unless user explicitly commanded TapMind itself to close!)
        if (planResult.agentControlIntent == UserAgentControlIntent.CLOSE_AGENT &&
            SuperAvonAiClient.isExplicitSelfCloseTapMindCommand(initialUserCommand)
        ) {
            val closeHindi = planResult.spokenHindiIntro.ifBlank { "ठीक है, मैं बंद हो रहा हूँ।" }
            voiceController.speakDevanagariAndWait(closeHindi)
            executeEmergencyHardKill()
            return null
        }
        if (planResult.agentControlIntent == UserAgentControlIntent.PAUSE_AGENT) {
            val pauseHindi = planResult.spokenHindiIntro.ifBlank {
                "आपके कहने पर पॉज़ हो गया हूँ — ऊपर पॉपअप से ▶ दबाएँ या अगला सुझाव क्लिक करें।"
            }
            pauseExecution(reason = pauseHindi, speakAloud = true)
            return null
        }

        // MODE 1: Friendly Conversational Chatbot / Dost
        if (planResult.isConversationalChatOnly) {
            val replyText = planResult.chatReplyText.ifBlank {
                planResult.spokenHindiIntro.ifBlank { "नमस्ते दोस्त! बताइए मैं आपकी कैसे मदद करूँ?" }
            }
            val spokenHindi = planResult.spokenHindiIntro.ifBlank { replyText }
            chatRepository.addSystemMessage(
                text = if (replyText == spokenHindi) "💬 $replyText" else "💬 $replyText\n🔊 $spokenHindi",
                badge = "DOST 💬 • ${planResult.modelUsed}",
                suggestedTasks = emptyList()
            )
            // Keep service alive if "Hey Mind" wake-word is enabled so TapMind never disappears on its own!
            if (AgentRuntimeState.state.value.isHeyMindWakeWordEnabled) {
                updateLiveNotificationAndHud(
                    title = "TapMind • Ready (\"Hey Mind\" Active 🎙️)",
                    body = spokenHindi,
                    badge = "HEY MIND 🎙️",
                    isPaused = false,
                    isRunning = false,
                    showHud = false
                )
                voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 1100L)
            } else {
                runCatching {
                    TapMindAccessibilityService.instance.value?.hideTopHudBar()
                }
            }
            voiceController.speakDevanagariNonBlocking(spokenHindi)
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.IDLE,
                    activeModel = planResult.modelUsed,
                    activeGoal = "Ready • Friendly Chat & Tasker",
                    currentStep = 0,
                    liveStatusLine = spokenHindi,
                    activeActionBadge = "DOST 💬"
                )
            }
            return null
        }

        // MODE 2: Autonomous Tasker with Live Stateful Checklist + On-Demand Deep App X-Ray + Upfront Required Fields
        val session = AgentLoopSessionState(
            activeUserCommand = initialUserCommand,
            planResult = planResult,
            isPlayStoreOnPhone = isPlayStoreOnPhone,
            milestones = planResult.milestones.ifEmpty { planResult.steps }.toMutableList(),
            plannedSearchKeywords = planResult.cleanSearchKeywords,
            expectedEndScreen = planResult.expectedEndScreen
        )
        if (!isPlayStoreOnPhone) {
            session.unavailableAppsBlacklist.add("Play Store")
            session.unavailableAppsBlacklist.add("com.android.vending")
        }

        // On-Demand Deep App X-Ray ONLY for the specific app(s) requested by the AI Planner
        if (planResult.requestDeepAppInfo.isNotEmpty()) {
            val xRayReport = AppLauncherHelper.getDeepAppXRayInfo(applicationContext, planResult.requestDeepAppInfo)
            if (xRayReport.isNotBlank()) {
                planResult.requestDeepAppInfo.forEach { app ->
                    session.requestedDeepAppXRayMap[app.lowercase()] = xRayReport
                }
                session.workingMemoryNotes.add("Pre-Inspected Deep App X-Ray: ${planResult.requestDeepAppInfo.joinToString()}")
            }
        }

        // Check if any upfront required fields or documents are still missing from the permanent user vault
        val savedVault = AgentRuntimeState.state.value.savedUserFields
        val savedDocs = AgentRuntimeState.state.value.savedDocuments
        val missingUpfrontSpecs = planResult.requiredUserInputsUpfront.map { spec ->
            val existingDoc = savedDocs[spec.key]
            val existingVal = existingDoc?.let { "SAVED_DOCUMENT: ${it.displayName} (${it.mimeType}) | file=${it.localFilePath}" }
                ?: savedVault[spec.key].orEmpty()
            spec.copy(currentValue = existingVal)
        }.filter { it.currentValue.isBlank() }

        val dynamicSteps = session.milestones
        val formattedPlan = buildString {
            append("Goal: ${planResult.goalSummary}\n")
            if (planResult.cleanSearchKeywords.isNotBlank()) {
                append("🔎 Search Keywords: \"${planResult.cleanSearchKeywords}\"\n")
            }
            if (planResult.requestDeepAppInfo.isNotEmpty()) {
                append("🔍 Deep App X-Ray Loaded: ${planResult.requestDeepAppInfo.joinToString(", ")}\n")
            }
            if (missingUpfrontSpecs.isNotEmpty()) {
                append("📝 Upfront Info Needed Before Starting: ${missingUpfrontSpecs.joinToString { it.labelHindi }}\n")
            }
            if (dynamicSteps.isNotEmpty()) {
                append("📋 Live Step Checklist (${dynamicSteps.size} Milestones — ticks [✓] as verified):\n")
                dynamicSteps.forEachIndexed { idx, ms ->
                    val prefix = if (idx == 0) "[🔄]" else "[ ]"
                    append("  $prefix $ms\n")
                }
            }
            if (planResult.spokenHindiIntro.isNotBlank()) {
                append("🔊 ${planResult.spokenHindiIntro}")
            }
        }.trim()

        chatRepository.addPlanMessage(
            planText = formattedPlan,
            modelUsed = planResult.modelUsed
        )

        // UPFRONT REQUIRED INPUT FIELDS COLLECTION (Before Step 1 so task NEVER has to pause midway!)
        if (missingUpfrontSpecs.isNotEmpty()) {
            val askFieldsHindi = "दोस्त, टास्क बिना रुके पूरा करने के लिए कृपया ऊपर दिख रहे बॉक्स में ज़रूरी जानकारी भरकर स्टार्ट दबाएँ।"
            val deferred = CompletableDeferred<Map<String, String>>()
            pendingUpfrontFieldsDeferred = deferred
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.AWAITING_UPFRONT_INPUTS,
                    liveStatusLine = askFieldsHindi,
                    activeActionBadge = "INPUT NEEDED 📝",
                    pendingUpfrontInputs = PendingUpfrontInputPrompt(
                        taskCommand = initialUserCommand,
                        promptTitleHindi = askFieldsHindi,
                        fields = missingUpfrontSpecs
                    )
                )
            }
            voiceController.speakDevanagariNonBlocking(askFieldsHindi)
            val submittedFields = deferred.await()
            pendingUpfrontFieldsDeferred = null
            AgentRuntimeState.saveUserFieldsToVault(applicationContext, submittedFields)
            submittedFields.forEach { (k, v) ->
                if (v.isNotBlank()) {
                    session.workingMemoryNotes.add("User Upfront Field [$k]: $v")
                }
            }
            AgentRuntimeState.update { it.copy(pendingUpfrontInputs = null) }
            chatRepository.addSystemMessage(
                text = "✅ जानकारी सेव हो गई है (${submittedFields.entries.joinToString { "${it.key}: ${it.value}" }}) — अब टास्क बिना रुके पूरा होगा!",
                badge = "SAVED & STARTING ✓"
            )
        } else {
            // Add already saved vault fields into session working memory so AI can reuse them immediately
            AgentRuntimeState.state.value.savedUserFields.forEach { (k, v) ->
                if (v.isNotBlank()) {
                    session.workingMemoryNotes.add("Saved User Field [$k]: $v")
                }
            }
            if (planResult.spokenHindiIntro.isNotBlank()) {
                session.alreadySpokenHindiHistory.add(planResult.spokenHindiIntro)
                voiceController.speakDevanagariNonBlocking(planResult.spokenHindiIntro)
            }
        }

        val accessibilityService = waitForAccessibilityServiceReady(maxWaitMs = 2200L)
        if (accessibilityService == null) {
            val warnHindi = "टास्क शुरू करने के लिए कृपया एक्सेसिबिलिटी परमिशन ऑन करें।"
            chatRepository.addErrorMessage(
                "Touch & UI Control (Accessibility Service) is currently OFF. $warnHindi"
            )
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.PAUSED,
                    liveStatusLine = warnHindi,
                    activeActionBadge = "PERMISSION NEEDED"
                )
            }
            updateLiveNotificationAndHud(
                title = "TapMind • Accessibility Needed",
                body = warnHindi,
                badge = "SETUP NEEDED",
                isPaused = true,
                isRunning = false
            )
            voiceController.speakDevanagariAndWait(warnHindi)
            return null
        }

        // PRE-TASK SENSITIVE DATA & PERMISSION GATE (Strictly ONLY for genuinely sensitive actions)
        if (planResult.needsPreTaskPermission && planResult.preTaskPermissionQuestionHindi.isNotBlank()) {
            val permitted = askUserPermissionForRiskyStep(
                liveA11y = accessibilityService,
                warningSummary = "Pre-Task Sensitive Permission Check for: ${planResult.goalSummary}",
                spokenQuestionHindi = planResult.preTaskPermissionQuestionHindi,
                stepNum = 0,
                actionHistory = session.actionHistory,
                scrollOnDecline = false
            )
            if (!permitted) {
                val cancelledHindi = "ठीक है, आपकी अनुमति के बिना मैंने यह सेंसिटिव टास्क शुरू नहीं किया।"
                chatRepository.addSystemMessage(cancelledHindi, badge = "CANCELLED 🛡️")
                AgentRuntimeState.resetToIdle(cancelledHindi)
                return null
            }
            if (planResult.preTaskInfoToFetchFromPhone.isNotBlank()) {
                val fetchedData = accessibilityService.peekNotificationShadeAndExtractData()
                if (fetchedData.isNotBlank()) {
                    session.workingMemoryNotes.add("Pre-Task Phone Data / OTP Fetched: $fetchedData")
                }
            }
        }

        val totalInitialSteps = dynamicSteps.size.coerceAtLeast(1)
        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.RUNNING,
                currentStep = 1,
                maxSteps = totalInitialSteps,
                activeModel = planResult.modelUsed,
                liveStatusLine = planResult.spokenHindiIntro.ifBlank { "Step 1/$totalInitialSteps शुरू हो रहा है..." },
                activeActionBadge = "STEP 1/$totalInitialSteps"
            )
        }
        updateLiveNotificationAndHud(
            title = "TapMind • Step 1/$totalInitialSteps",
            body = dynamicSteps.firstOrNull() ?: "Step 1/$totalInitialSteps शुरू हो रहा है...",
            badge = "STEP 1/$totalInitialSteps",
            isPaused = false,
            isRunning = true,
            progressCurrent = 1,
            progressTotal = totalInitialSteps
        )

        // TURBO ZERO-DELAY LAUNCH (Nanobrowser-style):
        // Execute planner's `initialActions` immediately in 1 API call (e.g. OPEN_APP Chrome -> TYPE query + Enter)
        // instead of wasting 5-8 seconds on a redundant 2nd API call just to start Step 1!
        val fastStartBatch = planResult.initialActions.filter {
            it.action != AgentActionType.DONE &&
                it.action != AgentActionType.PAUSE_FOR_USER &&
                it.action != AgentActionType.ASK_USER
        }
        if (fastStartBatch.isNotEmpty()) {
            val beforeSnap = accessibilityService.captureScreenSnapshot()
            val beforeSig = computeUiSignature(beforeSnap)
            val firstAct = fastStartBatch.first()
            val launchDecision = AgentActionDecision(
                thought = planResult.firstSingleStep.ifBlank { "Turbo Start: ${firstAct.action}" },
                action = firstAct.action,
                elementId = firstAct.elementId,
                text = firstAct.text,
                appNameOrPackage = firstAct.appNameOrPackage,
                activityName = firstAct.activityName,
                intentAction = firstAct.intentAction,
                url = firstAct.url,
                direction = firstAct.direction,
                scrollSteps = 1,
                scrollPixels = firstAct.scrollPixels,
                x = firstAct.x,
                y = firstAct.y,
                pressEnter = firstAct.pressEnter,
                chainedActions = fastStartBatch,
                modelUsed = planResult.modelUsed
            )
            val badge = launchDecision.toActionBadge()
            chatRepository.addStepMessage(
                stepNumber = session.stepNum,
                thought = "⚡ Turbo Start (${fastStartBatch.size} action${if (fastStartBatch.size > 1) "s" else ""}): ${launchDecision.thought}",
                actionBadge = badge
            )
            val launchOutcome = executeDecisionOrBatchOnDevice(
                session = session,
                a11y = accessibilityService,
                decision = launchDecision,
                forcePhysicalTouch = true
            )
            session.actionHistory.add("Step ${session.stepNum} [$badge]: ${launchDecision.thought} -> $launchOutcome")
            awaitStepCompletionVoiceAndVerify(
                session = session,
                liveA11y = accessibilityService,
                beforeSnapshot = beforeSnap,
                beforeSignature = beforeSig,
                decision = launchDecision,
                executionOutcome = launchOutcome
            )
            if (session.lastStepConfirmedSuccess && session.milestones.size > 1) {
                session.completedMilestones.add(0)
            }
            session.stepNum++
        }

        return session
    }

    /**
     * Unified Ultra-Fast Persistent Live Pipe Startup (Gemini Live WS ⚡ OR Groq Live Pipe ⚡):
     * - Connects ONCE per task (zero reconnects between steps).
     * - Auto-fetches saved User Vault fields + live phone notifications/OTPs before Turn 0.
     * - Supports `request_upfront_inputs` BEFORE Step 1 so any missing personal data is asked once up front.
     * - Auto-allows permissions/popups locally and executes end-to-end without bothering the user!
     */
    private suspend fun initializeUnifiedLivePipeSession(
        initialUserCommand: String,
        endpoint: com.example.ai.ResolvedProviderEndpoint
    ): AgentLoopSessionState? {
        if (SuperAvonAiClient.isExplicitSelfCloseTapMindCommand(initialUserCommand)) {
            val closeHindi = "ठीक है दोस्त, मैं बंद हो रहा हूँ।"
            voiceController.speakDevanagariAndWait(closeHindi)
            executeEmergencyHardKill()
            return null
        }

        val accessibilityService = waitForAccessibilityServiceReady(maxWaitMs = 2000L)
        val initialSnap = accessibilityService?.captureScreenSnapshot()
        val currentForegroundPkg = initialSnap?.packageName
            ?.takeIf { it.isNotBlank() }
            ?: accessibilityService?.getCurrentForegroundPackage()?.takeIf { it.isNotBlank() }
            .orEmpty()
        val initialCompactUi = initialSnap?.toFormattedPrompt().orEmpty()
        val livePhoneNotifAndOtps = accessibilityService?.getLivePhoneDataAndOtpSummary().orEmpty()
        val savedUserFieldsSummary = AgentRuntimeState.getSavedUserFieldsFormatted()
        val appsSummary = AppLauncherHelper.getInstalledAppsSummary(applicationContext, forceRefresh = true)
        val isPlayStoreOnPhone = AppLauncherHelper.isPlayStoreInstalled(applicationContext)
        val currentSessionChatContext = chatRepository.getRecentSessionConversationForAi(limit = 4)

        // CRITICAL SINGLE-TUNNEL RULE FOR TASK MODE:
        // Always acquire/reuse ONE single persistent Task tunnel for the active provider root!
        // Zero duplicate slow WebSockets whether user clicked "Connect Live" first or typed directly!
        val livePipe: LiveAgentPipe = acquireOrReusePersistentTaskPipe(
            endpoint = endpoint,
            forceLiveWebSocket = false
        ) ?: return null
        val pipeName = livePipe.pipeLabel
        val alreadyOpenPersistent = livePipe.isConnected
        val activePipeModel = extractConnectedModelFromPipe(
            livePipe,
            fallback = endpoint.selectedModel.ifBlank { endpoint.providerLabel }
        )

        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.PLANNING,
                activeGoal = initialUserCommand,
                currentStep = 0,
                liveStatusLine = if (alreadyOpenPersistent) {
                    "⚡ Running on Open Task Tunnel ($activePipeModel)..."
                } else {
                    "⚡ Connecting $pipeName..."
                },
                activeActionBadge = if (alreadyOpenPersistent) "LIVE TUNNEL ⚡" else "CONNECTING ⚡",
                pendingUpfrontInputs = null
            )
        }
        updateLiveNotificationAndHud(
            title = if (alreadyOpenPersistent) "TapMind • Running Task ⚡" else "TapMind • Connecting $pipeName",
            body = if (alreadyOpenPersistent) initialUserCommand else "$pipeName से जुड़ रहा हूँ...",
            badge = if (alreadyOpenPersistent) "LIVE ⚡" else "CONNECTING ⚡",
            isPaused = false,
            isRunning = true
        )

        val connectMs = try {
            val ms = if (alreadyOpenPersistent) livePipe.connectLatencyMs else livePipe.connect()
            val connectedModelNow = extractConnectedModelFromPipe(
                livePipe,
                fallback = endpoint.selectedModel.ifBlank { endpoint.providerLabel }
            )
            AgentRuntimeState.update {
                it.copy(
                    isTaskLiveWsConnected = true,
                    isTaskLiveWsConnecting = false,
                    taskLiveWsModel = connectedModelNow,
                    taskLiveWsLatencyMs = if (ms > 0L) ms else it.taskLiveWsLatencyMs
                )
            }
            ms
        } catch (ce: CancellationException) {
            closePipeIfEphemeral(livePipe)
            throw ce
        } catch (err: Throwable) {
            closePersistentTaskPipe()
            val errMsg = "$pipeName connect failed: ${err.message ?: "Unknown error"}"
            Log.e(TAG, errMsg, err)
            chatRepository.addErrorMessage(errMsg)
            AgentRuntimeState.resetToIdle(errMsg)
            updateLiveNotificationAndHud(
                title = "TapMind • Live Pipe Error",
                body = errMsg,
                badge = "PIPE ERROR",
                isPaused = false,
                isRunning = false,
                showHud = true
            )
            return null
        }

        var turn1: LiveTurnDecision? = null
        var turn1Err: Throwable? = null
        val turn1Screenshot = captureAnnotatedTurnScreenshot(
            a11y = accessibilityService,
            snapshot = initialSnap,
            banner = "TURN 1 VIEWPORT"
        )
        try {
            for (turn1Attempt in 1..2) {
                try {
                    turn1 = livePipe.sendInitialGoalAndAwaitAction(
                        goal = initialUserCommand,
                        installedAppsSummary = appsSummary,
                        currentPackage = currentForegroundPkg,
                        screenUiCompact = initialCompactUi,
                        savedFieldsSummary = savedUserFieldsSummary,
                        liveOtpsAndNotifs = livePhoneNotifAndOtps,
                        recentChatContext = currentSessionChatContext,
                        isPlayStoreInstalled = isPlayStoreOnPhone,
                        screenshotBitmap = turn1Screenshot
                    )
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    turn1Err = err
                    Log.w(TAG, "$pipeName Turn 1 attempt $turn1Attempt failed: ${err.message}")
                    if (turn1Attempt < 2) {
                        if (livePipe is com.example.ai.GeminiLiveWebSocketEngine) {
                            runCatching { livePipe.disconnect() }
                        } else {
                            runCatching { livePipe.close() }
                        }
                        delay(800L)
                        runCatching { livePipe.connect() }
                    }
                }
            }
        } catch (ce: CancellationException) {
            closePipeIfEphemeral(livePipe)
            throw ce
        } finally {
            runCatching { turn1Screenshot?.recycle() }
        }

        if (turn1 == null) {
            // Auto-recover seamlessly via standard HTTPS AI pipeline instead of shutting down the task!
            closePipeIfEphemeral(livePipe)
            Log.w(TAG, "$pipeName Turn 1 unavailable (${turn1Err?.message}); recovering via standard AI execution pipeline without stopping task")
            chatRepository.addSystemMessage(
                text = "🔄 $pipeName रिस्पॉन्स धीमा था — टास्क बिना रुके स्टैंडर्ड AI पाइपलाइन से जारी हो रहा है।",
                badge = "AUTO-RECOVER ⚡"
            )
            val fallbackDecision = decideNextActionWithResilientRetry(
                goal = initialUserCommand,
                planSteps = listOf("Start and execute: $initialUserCommand", "Verify completion on screen"),
                currentStepNumber = 1,
                currentPackage = currentForegroundPkg,
                screenElementsFormatted = initialCompactUi,
                persistedMemoryContext = "",
                alreadySearchedQuery = "",
                failedElementsBlacklist = emptySet(),
                actionHistory = emptyList(),
                isPlayStoreInstalled = isPlayStoreOnPhone,
                installedAppsSummary = appsSummary,
                liveNotificationsAndOtpSummary = livePhoneNotifAndOtps,
                savedUserFieldsSummary = savedUserFieldsSummary
            )
            turn1 = LiveTurnDecision(
                decision = fallbackDecision,
                roundTripMs = 1L,
                milestones = fallbackDecision.updatedRemainingSteps?.takeIf { it.isNotEmpty() }
                    ?: listOf(
                        fallbackDecision.createdSingleStep.ifBlank { fallbackDecision.thought.ifBlank { "Start: $initialUserCommand" } },
                        "Verify exact requested result on screen"
                    ),
                successCriteria = fallbackDecision.successCriteria.orEmpty(),
                modelUsed = "${fallbackDecision.modelUsed} (Recovered)"
            )
        }
        var activeTurn1: LiveTurnDecision = turn1

        // Conversational chat reply directly over the SAME open Live Pipe (ZERO hardcoded keyword blocking!)
        // Allows users to freely talk/explain tasks inside Task Mode without disconnecting the Live WebSocket!
        if (activeTurn1.isConversationalChatOnly) {
            val reply = activeTurn1.chatReplyHindi.ifBlank { "नमस्ते दोस्त! बताइए मैं क्या मदद करूँ?" }
            closePipeIfEphemeral(livePipe)
            chatRepository.addSystemMessage(
                text = "💬 $reply",
                badge = "$pipeName 💬 • ${connectMs}ms + ${activeTurn1.roundTripMs}ms",
                suggestedTasks = emptyList()
            )
            voiceController.speakDevanagariNonBlocking(reply)
            if (AgentRuntimeState.state.value.isHeyMindWakeWordEnabled) {
                updateLiveNotificationAndHud(
                    title = "TapMind • Ready (\"Hey Mind\" Active 🎙️)",
                    body = reply,
                    badge = "HEY MIND 🎙️",
                    isPaused = false,
                    isRunning = false,
                    showHud = false
                )
                voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 1100L)
            } else {
                runCatching { TapMindAccessibilityService.instance.value?.hideTopHudBar() }
            }
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.IDLE,
                    activeModel = activeTurn1.modelUsed,
                    activeGoal = "Ready • $pipeName",
                    currentStep = 0,
                    liveStatusLine = reply,
                    activeActionBadge = "READY ⚡"
                )
            }
            return null
        }

        // UPFRONT REQUIRED INPUTS & DOCUMENTS GATE (Task start se pehle jo zaroori document/info chahiye, ek baar mangega & permanently save karega!)
        val upfrontProvidedNotes = mutableListOf<String>()
        if (activeTurn1.upfrontInputsRequested.isNotEmpty()) {
            val savedVault = AgentRuntimeState.state.value.savedUserFields
            val savedDocs = AgentRuntimeState.state.value.savedDocuments
            val missingSpecs = activeTurn1.upfrontInputsRequested.map { spec ->
                val existingDoc = savedDocs[spec.key]
                val existingVal = existingDoc?.let { "SAVED_DOCUMENT: ${it.displayName} (${it.mimeType}) | file=${it.localFilePath}" }
                    ?: savedVault[spec.key].orEmpty()
                spec.copy(currentValue = existingVal)
            }.filter { it.currentValue.isBlank() }

            val resolvedFieldsMap = linkedMapOf<String, String>()
            activeTurn1.upfrontInputsRequested.forEach { spec ->
                val existingDoc = savedDocs[spec.key]
                val existing = existingDoc?.let { "SAVED_DOCUMENT: ${it.displayName} (${it.mimeType}) | file=${it.localFilePath}" }
                    ?: savedVault[spec.key].orEmpty()
                if (existing.isNotBlank()) resolvedFieldsMap[spec.key] = existing
            }

            if (missingSpecs.isNotEmpty()) {
                val askHindi = activeTurn1.upfrontInputsReasonHindi.ifBlank {
                    "दोस्त, टास्क बिना रुके पूरा करने के लिए कृपया यह ज़रूरी जानकारी एक बार भरकर स्टार्ट दबाएँ।"
                }
                val deferred = CompletableDeferred<Map<String, String>>()
                pendingUpfrontFieldsDeferred = deferred
                AgentRuntimeState.update {
                    it.copy(
                        status = AgentRunStatus.AWAITING_UPFRONT_INPUTS,
                        liveStatusLine = askHindi,
                        activeActionBadge = "INPUT NEEDED 📝",
                        pendingUpfrontInputs = PendingUpfrontInputPrompt(
                            taskCommand = initialUserCommand,
                            promptTitleHindi = askHindi,
                            fields = missingSpecs
                        )
                    )
                }
                voiceController.speakDevanagariNonBlocking(askHindi)
                val submitted = deferred.await()
                pendingUpfrontFieldsDeferred = null
                AgentRuntimeState.saveUserFieldsToVault(applicationContext, submitted)
                resolvedFieldsMap.putAll(submitted)
                AgentRuntimeState.update { it.copy(pendingUpfrontInputs = null) }
                chatRepository.addSystemMessage(
                    text = "✅ जानकारी सेव हो गई है — अब $pipeName पूरा टास्क बिना रुके खुद करेगा!",
                    badge = "SAVED & STARTING ⚡"
                )
            }

            resolvedFieldsMap.forEach { (k, v) ->
                if (v.isNotBlank()) upfrontProvidedNotes.add("$k=$v")
            }

            // Immediately push the collected/saved info over the EXACT SAME OPEN LIVE PIPE!
            val freshSnap = accessibilityService?.captureScreenSnapshot()
            val freshShot = captureAnnotatedTurnScreenshot(
                a11y = accessibilityService,
                snapshot = freshSnap,
                banner = "TURN 1 VIEWPORT"
            )
            activeTurn1 = try {
                livePipe.sendStepOutcomeAndAwaitNextAction(
                    goal = initialUserCommand,
                    stepNumber = 1,
                    lastActionOutcome = "USER PROVIDED ALL REQUIRED UPFRONT INPUTS: ${upfrontProvidedNotes.joinToString(", ")}. Now execute the full task end-to-end autonomously using `execute_actions`!",
                    lastStepSucceeded = true,
                    currentPackage = freshSnap?.packageName ?: currentForegroundPkg,
                    screenUiCompact = freshSnap?.toFormattedPrompt() ?: initialCompactUi,
                    checklistProgress = "",
                    failedElementsBlacklist = emptySet(),
                    loopWarning = "",
                    liveOtpsAndNotifs = accessibilityService?.getLivePhoneDataAndOtpSummary().orEmpty(),
                    installedAppsSummaryIfNeeded = appsSummary,
                    screenshotBitmap = freshShot
                )
            } finally {
                runCatching { freshShot?.recycle() }
            }
        }

        if (accessibilityService == null) {
            closePipeIfEphemeral(livePipe)
            val warnHindi = "टास्क शुरू करने के लिए कृपया एक्सेसिबिलिटी परमिशन ऑन करें।"
            chatRepository.addErrorMessage("Touch & UI Control (Accessibility Service) is currently OFF. $warnHindi")
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.PAUSED,
                    liveStatusLine = warnHindi,
                    activeActionBadge = "PERMISSION NEEDED"
                )
            }
            voiceController.speakDevanagariAndWait(warnHindi)
            return null
        }

        // MANDATORY UPFRONT PLAN GATE:
        // If AI jumped into Step 1 without creating an ordered step-by-step plan (>=2 milestones) or successCriteria,
        // lock in a concrete plan over the EXACT SAME open Live Pipe BEFORE executing anything so AI never wanders off-task!
        if (activeTurn1.milestones.size < 2 &&
            activeTurn1.decision.action != AgentActionType.PAUSE_FOR_USER
        ) {
            runCatching {
                val freshSnapForPlan = accessibilityService.captureScreenSnapshot()
                val planShot = captureAnnotatedTurnScreenshot(
                    a11y = accessibilityService,
                    snapshot = freshSnapForPlan,
                    banner = "TURN 1 PLAN VIEWPORT"
                )
                val planEnforcedTurn = try {
                    livePipe.sendStepOutcomeAndAwaitNextAction(
                        goal = initialUserCommand,
                        stepNumber = 1,
                        lastActionOutcome = "UPFRONT PLAN REQUIRED BEFORE STEP 1: You did not provide a step-by-step `milestones` list yet! First break ORIGINAL_USER_GOAL='$initialUserCommand' into an ordered concrete `milestones` list (2 to 10 clear steps from start to verified finish) AND exact `successCriteria` (exact visible on-screen proof), AND pass your Step 1 `actions` in `execute_actions` now!",
                        lastStepSucceeded = true,
                        currentPackage = freshSnapForPlan.packageName.ifBlank { currentForegroundPkg },
                        screenUiCompact = freshSnapForPlan.toFormattedPrompt().ifBlank { initialCompactUi },
                        checklistProgress = "",
                        failedElementsBlacklist = emptySet(),
                        loopWarning = "",
                        liveOtpsAndNotifs = accessibilityService.getLivePhoneDataAndOtpSummary(),
                        installedAppsSummaryIfNeeded = appsSummary,
                        screenshotBitmap = planShot
                    )
                } finally {
                    runCatching { planShot?.recycle() }
                }
                if (planEnforcedTurn.milestones.isNotEmpty() || !planEnforcedTurn.updatedMilestones.isNullOrEmpty()) {
                    activeTurn1 = planEnforcedTurn.copy(
                        milestones = planEnforcedTurn.milestones.ifEmpty {
                            planEnforcedTurn.updatedMilestones.orEmpty()
                        }
                    )
                }
            }.onFailure { err ->
                Log.w(TAG, "Optional Turn-1 plan enforcement skipped: ${err.message}")
            }
        }

        val initialMilestones = activeTurn1.milestones.ifEmpty {
            listOf(
                activeTurn1.decision.thought.ifBlank { "Start: $initialUserCommand" },
                "Verify exact final result on screen for: $initialUserCommand"
            )
        }
        val resolvedCriteria = activeTurn1.successCriteria.ifBlank {
            "Exact requested state for '$initialUserCommand' is visibly confirmed on screen"
        }
        val syntheticPlan = AgentPlanResult(
            goalSummary = initialUserCommand,
            firstSingleStep = initialMilestones.first(),
            steps = initialMilestones,
            initialActionHint = activeTurn1.decision.action.name,
            modelUsed = activeTurn1.modelUsed,
            expectedEndScreen = resolvedCriteria,
            milestones = initialMilestones
        )
        val session = AgentLoopSessionState(
            activeUserCommand = initialUserCommand,
            planResult = syntheticPlan,
            isPlayStoreOnPhone = isPlayStoreOnPhone,
            milestones = initialMilestones.toMutableList(),
            expectedEndScreen = resolvedCriteria,
            livePipe = if (livePipe.isConnected) livePipe else null,
            livePipeBrokenFallenBackToStandard = !livePipe.isConnected
        )
        upfrontProvidedNotes.forEach { session.workingMemoryNotes.add("User Upfront Field: $it") }
        AgentRuntimeState.state.value.savedUserFields.forEach { (k, v) ->
            if (v.isNotBlank()) session.workingMemoryNotes.add("Saved User Field [$k]: $v")
        }
        if (!isPlayStoreOnPhone) {
            session.unavailableAppsBlacklist.add("Play Store")
            session.unavailableAppsBlacklist.add("com.android.vending")
        }

        val breakdownLines = initialMilestones.mapIndexed { idx, step -> "${idx + 1}. $step" }.joinToString("\n")
        val criteriaSuffix = "\n✓ Verified Done Proof: $resolvedCriteria"
        chatRepository.addPlanMessage(
            planText = "⚡ $pipeName Connected in ${connectMs}ms • Turn 1 in ${activeTurn1.roundTripMs}ms (Goal-Locked • Verified Execution)\n📋 Step-by-Step Plan (${initialMilestones.size} steps — AI can add/remove mid-task):\n$breakdownLines$criteriaSuffix",
            modelUsed = activeTurn1.modelUsed
        )

        val totalSteps = session.milestones.size.coerceAtLeast(1)
        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.RUNNING,
                currentStep = 1,
                maxSteps = totalSteps,
                activeModel = activeTurn1.modelUsed,
                liveStatusLine = "⚡ $pipeName (${activeTurn1.roundTripMs}ms): ${activeTurn1.decision.thought}",
                activeActionBadge = "LIVE ⚡ 1/$totalSteps"
            )
        }
        updateLiveNotificationAndHud(
            title = "TapMind • $pipeName Step 1/$totalSteps",
            body = "Connected ${connectMs}ms • Turn 1: ${activeTurn1.roundTripMs}ms",
            badge = "LIVE ⚡",
            isPaused = false,
            isRunning = true,
            progressCurrent = 1,
            progressTotal = totalSteps
        )

        val snapForTurn1 = initialSnap ?: accessibilityService.captureScreenSnapshot()
        val sigForTurn1 = computeUiSignature(snapForTurn1)
        session.previousScreenSignature = sigForTurn1
        session.previousElementLabels = snapForTurn1.elements.map { it.label.lowercase().trim() }.toSet()

        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) {
            return session
        }

        // Never let Turn 1 lazily pause or prematurely finish!
        val guardedTurn1Decision = guardLivePipeDecision(session, snapForTurn1, activeTurn1.decision)
        if (guardedTurn1Decision == null) {
            session.stepNum++
            startLiveVideoStreamer(session, accessibilityService)
            return session
        }

        val shouldExit = recordAndExecuteGuardedDecision(
            session = session,
            liveA11y = accessibilityService,
            snapshot = snapForTurn1,
            currentSignature = sigForTurn1,
            decision = guardedTurn1Decision
        )
        if (shouldExit) {
            session.liveVideoStreamJob?.cancel()
            closePipeIfEphemeral(session.livePipe)
            session.livePipe = null
            return null
        }
        startLiveVideoStreamer(session, accessibilityService)
        return session
    }

    private suspend fun captureAnnotatedTurnScreenshot(
        a11y: TapMindAccessibilityService?,
        snapshot: ScreenUiSnapshot?,
        banner: String
    ): Bitmap? {
        if (a11y == null || snapshot == null || snapshot.isOwnTapMindAppScreen) {
            return null
        }
        val rawBmp = a11y.captureScreenBitmap(
            maxDimPx = 1440,
            hideHudDuringCapture = true,
            waitForCooldownIfNeeded = true
        ) ?: return null
        val annotated = a11y.createAnnotatedElementsBitmap(
            rawScreenshot = rawBmp,
            snapshot = snapshot,
            sliceBannerText = banner
        ) ?: rawBmp
        if (annotated !== rawBmp) {
            runCatching { rawBmp.recycle() }
        }
        return annotated
    }

    /**
     * Streams live annotated screen frames at ~1 FPS (`realtimeInput.video`) over open Gemini Live WebSockets
     * without delaying turn-by-turn actions, while pausing during active turn responses so turn screenshots
     * stay crystal clear and are never overwritten.
     */
    private fun startLiveVideoStreamer(
        session: AgentLoopSessionState,
        a11y: TapMindAccessibilityService
    ) {
        val pipe = session.livePipe ?: return
        if (!pipe.supportsLiveVideoStream) return
        session.liveVideoStreamJob?.cancel()
        session.liveVideoStreamJob = serviceScope.launch(Dispatchers.Default) {
            var lastFingerprint = 0L
            var lastSentAtMs = 0L
            delay(1050L)
            while (isActive && session.livePipe === pipe) {
                val status = AgentRuntimeState.state.value.status
                if (status == AgentRunStatus.IDLE) break
                if (status != AgentRunStatus.RUNNING || session.awaitingAiTurnResponse) {
                    delay(350L)
                    continue
                }
                val liveService = TapMindAccessibilityService.instance.value ?: a11y
                val fgPkg = runCatching { liveService.getCurrentForegroundPackage() }.getOrDefault("")
                if (fgPkg.isNotBlank() && fgPkg == applicationContext.packageName) {
                    delay(1050L)
                    continue
                }

                var rawBmp: Bitmap? = null
                var frameBmp: Bitmap? = null
                try {
                    rawBmp = liveService.captureScreenBitmap(
                        maxDimPx = 1024,
                        hideHudDuringCapture = true,
                        waitForCooldownIfNeeded = false
                    )
                    if (rawBmp != null && !rawBmp.isRecycled && !session.awaitingAiTurnResponse) {
                        val snap = runCatching { liveService.captureScreenSnapshot() }.getOrNull()
                        frameBmp = if (snap != null && !snap.isOwnTapMindAppScreen) {
                            liveService.createAnnotatedElementsBitmap(
                                rawScreenshot = rawBmp,
                                snapshot = snap,
                                sliceBannerText = "LIVE 1FPS STREAM"
                            ) ?: rawBmp
                        } else {
                            rawBmp
                        }
                        val fp = computeBitmapSampleFingerprint(rawBmp)
                        val now = System.currentTimeMillis()
                        val shouldSend = fp != lastFingerprint || (now - lastSentAtMs) >= 6000L
                        if (shouldSend && !session.awaitingAiTurnResponse) {
                            val jpegBytes = java.io.ByteArrayOutputStream().use { baos ->
                                frameBmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                                baos.toByteArray()
                            }
                            if (jpegBytes.isNotEmpty() && session.livePipe === pipe && !session.awaitingAiTurnResponse) {
                                pipe.pushLiveVideoFrame(jpegBytes)
                                lastFingerprint = fp
                                lastSentAtMs = now
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "1 FPS live video frame skipped: ${t.message}")
                } finally {
                    if (frameBmp != null && frameBmp !== rawBmp) {
                        runCatching { frameBmp.recycle() }
                    }
                    runCatching { rawBmp?.recycle() }
                }
                delay(1050L)
            }
        }
    }

    private fun computeBitmapSampleFingerprint(bmp: Bitmap): Long {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return 0L
        var hash = -3750763034362895579L
        val grid = 10
        for (gy in 1 until grid) {
            val y = ((h * gy) / grid).coerceIn(0, h - 1)
            for (gx in 1 until grid) {
                val x = ((w * gx) / grid).coerceIn(0, w - 1)
                val px = bmp.getPixel(x, y)
                // Quantize slightly so minor anti-aliasing/clock compression noise doesn't cause false churn
                val quantized = ((px shr 4) and 0x0F0F0F).toLong()
                hash = (hash xor quantized) * 1099511628211L
            }
        }
        return hash
    }

    /**
     * Minimal sanity guard:
     * NEVER allows Turn 1 `finish_task` before executing any step, and NEVER allows finishing while still
     * sitting on TapMind's own app or the home launcher (unless the user explicitly asked for Home/Close).
     */
    private fun guardLivePipeDecision(
        session: AgentLoopSessionState,
        snapshot: ScreenUiSnapshot,
        decision: AgentActionDecision
    ): AgentActionDecision? {
        val goalAsksHomeOrClose = session.activeUserCommand.contains("home", ignoreCase = true) ||
            session.activeUserCommand.contains("close", ignoreCase = true)
        val isOwnOrLauncher = snapshot.isOwnTapMindAppScreen ||
            snapshot.packageName.contains("launcher", ignoreCase = true)
        if (decision.action == AgentActionType.DONE &&
            (session.stepNum <= 1 || (isOwnOrLauncher && !goalAsksHomeOrClose))
        ) {
            session.lastStepVerificationSummary =
                "PREMATURE FINISH REJECTED: Step ${session.stepNum} on ${snapshot.packageName} — Goal '${session.activeUserCommand}' is NOT complete yet! Execute your planned milestones step by step and verify each step first."
            session.lastStepConfirmedSuccess = false
            session.forceVisualAuditNextTurn = true
            return null
        }
        return decision
    }

    /**
     * Applies dynamic mid-task plan edits from AI (`addMilestones`, `removeMilestoneIndices`, or `updatedMilestones`)
     * cleanly while keeping already-verified `[✓]` milestones intact so AI adapts without drifting off-goal!
     */
    private suspend fun applyDynamicPlanEdits(
        session: AgentLoopSessionState,
        addMilestones: List<String>,
        removeMilestoneIndices: List<Int>,
        updatedRemainingSteps: List<String>?,
        planChangeReason: String,
        allowRemovingCurrentActive: Boolean
    ) {
        val changeLog = mutableListOf<String>()
        val activeIdxBeforeRemoval = session.milestones.indices.firstOrNull { it !in session.completedMilestones }

        // 1. Remove unnecessary uncompleted milestones (highest index first to preserve lower indices!)
        //    Never allow silently deleting the active unverified milestone when previous step failed!
        val validRemovals = removeMilestoneIndices
            .distinct()
            .filter { idx ->
                idx in session.milestones.indices &&
                    idx !in session.completedMilestones &&
                    (allowRemovingCurrentActive || idx != activeIdxBeforeRemoval)
            }
            .sortedDescending()
        if (validRemovals.isNotEmpty() && session.milestones.size - validRemovals.size >= 1) {
            val removedLabels = mutableListOf<String>()
            for (rmIdx in validRemovals) {
                removedLabels.add("#$rmIdx ${session.milestones[rmIdx]}")
                session.milestones.removeAt(rmIdx)
                val shiftedCompleted = session.completedMilestones.map { c ->
                    if (c > rmIdx) c - 1 else c
                }.toSet()
                session.completedMilestones.clear()
                session.completedMilestones.addAll(shiftedCompleted)
            }
            changeLog.add("➖ Removed: ${removedLabels.reversed().joinToString(", ")}")
        }

        // 2. Replace remaining uncompleted steps if AI supplied updatedRemainingSteps
        val cleanedUpdated = updatedRemainingSteps?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
        if (cleanedUpdated.isNotEmpty()) {
            val completedList = session.milestones.filterIndexed { idx, _ -> idx in session.completedMilestones }
            session.milestones.clear()
            session.milestones.addAll(completedList)
            session.milestones.addAll(cleanedUpdated)
            session.completedMilestones.clear()
            for (i in completedList.indices) {
                session.completedMilestones.add(i)
            }
            session.checklistExhaustedAuditDoneAtCount = -1
            changeLog.add("🔄 Updated remaining steps (${cleanedUpdated.size})")
        }

        // 3. Add/insert newly discovered necessary steps right at the active milestone position
        val cleanedAdds = addMilestones.map { it.trim() }.filter { it.isNotBlank() }.filterNot { newStep ->
            session.milestones.any { it.equals(newStep, ignoreCase = true) }
        }
        if (cleanedAdds.isNotEmpty()) {
            val insertIdx = session.milestones.indices
                .firstOrNull { it !in session.completedMilestones }
                ?: session.milestones.size
            session.milestones.addAll(insertIdx, cleanedAdds)
            val shiftedCompleted = session.completedMilestones.map { c ->
                if (c >= insertIdx) c + cleanedAdds.size else c
            }.toSet()
            session.completedMilestones.clear()
            session.completedMilestones.addAll(shiftedCompleted)
            session.checklistExhaustedAuditDoneAtCount = -1
            changeLog.add("➕ Added: ${cleanedAdds.joinToString(", ")}")
        }

        if (changeLog.isNotEmpty()) {
            val reasonPart = if (planChangeReason.isNotBlank()) " ($planChangeReason)" else ""
            chatRepository.addSystemMessage(
                text = "📋 Live Plan Adjusted$reasonPart:\n${changeLog.joinToString("\n")}\n${formatChecklistProgressSummary(session)}",
                badge = "PLAN UPDATED 📋"
            )
        }
    }

    private fun formatChecklistProgressSummary(session: AgentLoopSessionState): String {
        if (session.milestones.isEmpty()) return ""
        val activeIdx = session.milestones.indices.firstOrNull { it !in session.completedMilestones }
        val listStr = session.milestones.mapIndexed { idx, label ->
            val icon = when {
                idx in session.completedMilestones -> "[✓]"
                idx == activeIdx -> "[🔄 ACTIVE]"
                else -> "[ ]"
            }
            "#$idx $icon $label"
        }.joinToString("\n")
        val exhaustedHint = if (activeIdx == null) {
            "\n⚠️ ALL ${session.milestones.size} PLANNED STEPS ARE [✓] COMPLETE — CHECK CURRENT STATUS ON LIVE SCREEN vs GOAL! If goal is NOT 100% done yet, create new continuation steps (`addMilestones`) right from here and continue!"
        } else {
            "\nACTIVE_STEP_LOCK: Complete & verify #$activeIdx BEFORE advancing to any later step!"
        }
        return if (session.expectedEndScreen.isNotBlank()) {
            "$listStr$exhaustedHint\nSUCCESS_CRITERIA: ${session.expectedEndScreen}"
        } else {
            "$listStr$exhaustedHint"
        }
    }

    private fun buildExhaustedChecklistStatusCheckPrompt(
        session: AgentLoopSessionState,
        snapshot: ScreenUiSnapshot
    ): String {
        val doneList = session.milestones.mapIndexedNotNull { idx, label ->
            if (idx in session.completedMilestones) "#$idx [✓] $label" else null
        }.joinToString(" | ")
        val recentActions = session.actionHistory.takeLast(5).joinToString(" -> ")
        val memNotes = session.workingMemoryNotes.takeLast(4).joinToString("; ")
        return buildString {
            append("🔍 MANDATORY EXHAUSTED-STEPS STATUS CHECK: All ${session.milestones.size} currently planned milestones are marked [✓]! ")
            append("Check carefully what has actually been done so far vs LIVE_SCREEN_UI + Screenshot and ORIGINAL_USER_GOAL='${session.activeUserCommand}' (SUCCESS_CRITERIA='${session.expectedEndScreen}').\n")
            if (doneList.isNotBlank()) append("Completed milestones: [$doneList]\n")
            if (recentActions.isNotBlank()) append("Recent executed actions: $recentActions\n")
            if (memNotes.isNotBlank()) append("Findings so far: $memNotes\n")
            append("Current open screen: ${snapshot.packageName}.\n")
            append("DECIDE HONESTLY: Is EVERY requirement of the goal 100% completed and visible on screen right now? ")
            append("If NOT done yet, DO NOT quit and DO NOT fake `finish_task` — immediately create new continuation steps from this exact current screen using `addMilestones` (or `updatedRemainingSteps`) AND execute the next step!")
        }
    }

    private suspend fun runContinuousExecutionLoop(session: AgentLoopSessionState) {
        val scope = serviceScope
        while (scope.isActive) {
            while (AgentRuntimeState.state.value.status == AgentRunStatus.PAUSED && scope.isActive) {
                delay(200L)
            }
            if (!scope.isActive || AgentRuntimeState.state.value.status == AgentRunStatus.IDLE) {
                break
            }

            val liveA11y = TapMindAccessibilityService.instance.value
            if (liveA11y == null) {
                delay(300L)
                continue
            }

            try {
                val shouldExitLoop = executeSingleLoopIteration(session, liveA11y)
                if (shouldExitLoop) {
                    break
                }
            } catch (stepCancel: CancellationException) {
                throw stepCancel
            } catch (stepErr: Throwable) {
                if (stepErr is OutOfMemoryError) {
                    System.gc()
                }
                Log.w(TAG, "Recovering from step ${session.stepNum} throwable without stopping loop: ${stepErr.message}")
                delay(200L)
                session.stepNum++
            }
        }
    }

    private suspend fun executeSingleLoopIteration(
        session: AgentLoopSessionState,
        liveA11y: TapMindAccessibilityService
    ): Boolean {
        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false
        val settledSnap = prepareSnapshotAndRunProactiveFixes(liveA11y) ?: return false
        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false

        // NANOBROWSER-STYLE SMART TEXT-FIRST + AUTO-VISION:
        // 1. Use the properly settled live Accessibility UI tree.
        // 2. Auto-attach an annotated Vision screenshot whenever visual verification is valuable
        //    (previous step failed, stuck/identical screen, sparse/unlabeled icons, every 4th step,
        //    OR when a mandatory Final Visual Verification Audit is active!).
        val snapshot = settledSnap

        val currentSignature = computeUiSignature(snapshot)
        if (currentSignature == session.previousScreenSignature && session.stepNum > 1) {
            session.identicalScreenCount++
            session.errorOrStuckStrikeCount++
            // Only blacklist after 2+ repeated failed taps on the exact same element (never on a single slow-load/focus click!)
            if (session.sameTargetClickRepeatCount >= 2) {
                if (!session.lastClickedElementLabel.isNullOrBlank()) {
                    session.failedElementsBlacklist.add("'${session.lastClickedElementLabel}' in ${session.lastClickedPackage}")
                }
                if (session.lastClickedElementId != null) {
                    session.failedElementsBlacklist.add("#${session.lastClickedElementId} in ${session.lastClickedPackage}")
                }
            }
        } else {
            session.identicalScreenCount = 0
            session.rejectedLazyPauseCountOnScreen = 0
            if (!session.lastClickedPackage.isNullOrBlank() && snapshot.packageName != session.lastClickedPackage) {
                session.failedElementsBlacklist.clear()
            }
        }
        session.previousScreenSignature = currentSignature

        val allPlannedStepsExhausted = session.milestones.isNotEmpty() &&
            session.milestones.indices.all { it in session.completedMilestones }
        val triggerExhaustedStatusCheckNow = allPlannedStepsExhausted &&
            session.checklistExhaustedAuditDoneAtCount != session.completedMilestones.size
        if (triggerExhaustedStatusCheckNow) {
            session.checklistExhaustedAuditDoneAtCount = session.completedMilestones.size
            session.forceVisualAuditNextTurn = true
            session.lastStepVerificationSummary = buildExhaustedChecklistStatusCheckPrompt(session, snapshot)
            chatRepository.addStepMessage(
                stepNumber = session.stepNum,
                thought = "🔍 Status Check: अभी तक के सारे ${session.milestones.size} स्टेप पूरे हो चुके हैं — AI चेक कर रहा है कि पूरा टास्क सच में पूरा हुआ या आगे के नए स्टेप जोड़ने हैं।",
                actionBadge = "STATUS CHECK 🔍"
            )
        }

        val forceVisualNow = session.forceVisualAuditNextTurn
        session.forceVisualAuditNextTurn = false
        val attachVisionScreenshot = forceVisualNow || snapshot.needsVisionScreenshot(
            lastStepFailed = !session.lastStepConfirmedSuccess,
            identicalScreenCount = session.identicalScreenCount,
            stepNum = session.stepNum
        )
        val fullPageSliceScreenshots: List<Pair<String, Bitmap>> = if (attachVisionScreenshot) {
            val rawBmp = liveA11y.captureScreenBitmap(
                maxDimPx = 1440,
                hideHudDuringCapture = true,
                waitForCooldownIfNeeded = true
            )
            val annotated = liveA11y.createAnnotatedElementsBitmap(
                rawScreenshot = rawBmp,
                snapshot = snapshot,
                sliceBannerText = if (forceVisualNow) "STATUS & VERIFICATION AUDIT" else "LIVE VIEWPORT"
            ) ?: rawBmp
            if (annotated !== rawBmp) {
                runCatching { rawBmp?.recycle() }
            }
            if (annotated != null) listOf("LIVE VIEWPORT" to annotated) else emptyList()
        } else {
            emptyList()
        }

        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) {
            fullPageSliceScreenshots.forEach { (_, bmp) -> runCatching { bmp.recycle() } }
            return false
        }

        val baseLoopWarning = buildActiveLoopWarning(session, snapshot.packageName)
        val activeLoopWarning = if (allPlannedStepsExhausted) {
            buildString {
                if (baseLoopWarning.isNotBlank()) append(baseLoopWarning).append('\n')
                append(buildExhaustedChecklistStatusCheckPrompt(session, snapshot))
            }
        } else {
            baseLoopWarning
        }
        val elapsedMins = ((System.currentTimeMillis() - session.taskStartTimeMs) / 60_000L).coerceAtLeast(0L)
        val elapsedBadgeSuffix = if (elapsedMins > 0) " • ${elapsedMins}m" else ""
        val (curStep, totalSteps) = currentStepProgress(session)
        val modeLabel = if (forceVisualNow) "Audit" else if (attachVisionScreenshot) "Vision" else "Turbo"

        AgentRuntimeState.update {
            it.copy(
                currentStep = curStep,
                maxSteps = totalSteps,
                liveStatusLine = "Step $curStep/$totalSteps ($modeLabel): ${snapshot.packageName.substringAfterLast('.')}...",
                activeActionBadge = "STEP $curStep/$totalSteps"
            )
        }
        updateLiveNotificationAndHud(
            title = "TapMind • Step $curStep/$totalSteps$elapsedBadgeSuffix",
            body = "Step $curStep/$totalSteps ($modeLabel • ${snapshot.elements.size} elements)...",
            badge = "STEP $curStep/$totalSteps",
            isPaused = false,
            isRunning = true,
            progressCurrent = curStep,
            progressTotal = totalSteps
        )

        val isOnOwnOrLauncherScreen = snapshot.isOwnTapMindAppScreen ||
            snapshot.packageName.contains("launcher", ignoreCase = true) ||
            snapshot.packageName.isBlank()
        val liveAppsSummary = if (session.stepNum <= 1 || isOnOwnOrLauncherScreen || !session.lastStepConfirmedSuccess) {
            AppLauncherHelper.getInstalledAppsSummary(applicationContext)
        } else {
            ""
        }
        val livePhoneNotifAndOtps = liveA11y.getLivePhoneDataAndOtpSummary()
        val savedUserFieldsSummary = AgentRuntimeState.getSavedUserFieldsFormatted()

        val fgPkgKey = snapshot.packageName.trim().lowercase()
        if (fgPkgKey.isNotBlank() &&
            !snapshot.isOwnTapMindAppScreen &&
            fgPkgKey != applicationContext.packageName.lowercase() &&
            !fgPkgKey.contains("launcher") &&
            !fgPkgKey.contains("systemui") &&
            !session.requestedDeepAppXRayMap.containsKey(fgPkgKey)
        ) {
            val autoFgXRay = AppLauncherHelper.getDeepAppXRayInfo(applicationContext, listOf(snapshot.packageName))
            if (autoFgXRay.isNotBlank()) {
                session.requestedDeepAppXRayMap[fgPkgKey] = autoFgXRay
            }
        }

        val combinedDeepAppXRay = session.requestedDeepAppXRayMap[fgPkgKey].orEmpty()
        val formattedElementsWithDiff = snapshot.toFormattedPrompt(session.previousElementLabels)
        session.previousElementLabels = snapshot.elements.map { it.label.lowercase().trim() }.toSet()

        val activePipe = session.livePipe
        val rawDecision = try {
            if (activePipe != null) {
                var liveTurn: LiveTurnDecision? = null
                var lastPipeErr: Throwable? = null
                for (attempt in 1..3) {
                    if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false
                    try {
                        session.awaitingAiTurnResponse = true
                        liveTurn = activePipe.sendStepOutcomeAndAwaitNextAction(
                            goal = session.activeUserCommand,
                            stepNumber = session.stepNum,
                            lastActionOutcome = session.lastStepVerificationSummary.ifBlank {
                                session.actionHistory.lastOrNull().orEmpty()
                            },
                            lastStepSucceeded = session.lastStepConfirmedSuccess,
                            currentPackage = snapshot.packageName,
                            screenUiCompact = formattedElementsWithDiff,
                            checklistProgress = formatChecklistProgressSummary(session),
                            failedElementsBlacklist = session.failedElementsBlacklist,
                            loopWarning = activeLoopWarning,
                            liveOtpsAndNotifs = livePhoneNotifAndOtps,
                            installedAppsSummaryIfNeeded = liveAppsSummary,
                            screenshotBitmap = fullPageSliceScreenshots.firstOrNull()?.second
                        )
                        break
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        lastPipeErr = t
                        Log.w(TAG, "${activePipe.pipeLabel} attempt $attempt failed on Step ${session.stepNum}: ${t.message}")
                        if (attempt < 3) {
                            delay(500L * attempt)
                            runCatching { activePipe.connect() }
                        }
                    } finally {
                        session.awaitingAiTurnResponse = false
                    }
                }
                val resolvedTurn = liveTurn ?: throw (lastPipeErr ?: IllegalStateException("${activePipe.pipeLabel} lost connection"))
                if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false
                if (resolvedTurn.successCriteria.isNotBlank()) {
                    session.expectedEndScreen = resolvedTurn.successCriteria
                }
                AgentRuntimeState.update {
                    it.copy(
                        activeModel = resolvedTurn.modelUsed,
                        liveStatusLine = "⚡ ${activePipe.pipeLabel} (${resolvedTurn.roundTripMs}ms): ${resolvedTurn.decision.thought}",
                        activeActionBadge = "LIVE ⚡ ${resolvedTurn.roundTripMs}ms"
                    )
                }
                resolvedTurn.decision
            } else {
                decideNextActionWithResilientRetry(
                    goal = session.activeUserCommand,
                    planSteps = session.milestones,
                    currentStepNumber = session.stepNum,
                    currentPackage = snapshot.packageName,
                    screenElementsFormatted = formattedElementsWithDiff,
                    persistedMemoryContext = "",
                    alreadySearchedQuery = session.activeSearchQueryInSession,
                    failedElementsBlacklist = session.failedElementsBlacklist,
                    actionHistory = session.actionHistory,
                    loopWarningAlert = activeLoopWarning,
                    isPlayStoreInstalled = session.isPlayStoreOnPhone,
                    unavailableAppsBlacklist = session.unavailableAppsBlacklist,
                    lastStepVerificationSummary = session.lastStepVerificationSummary,
                    lastStepConfirmedSuccess = session.lastStepConfirmedSuccess,
                    fullPageSliceScreenshots = fullPageSliceScreenshots,
                    milestones = session.milestones,
                    completedMilestones = session.completedMilestones,
                    plannedSearchKeywords = session.plannedSearchKeywords,
                    expectedEndScreen = session.expectedEndScreen,
                    installedAppsSummary = liveAppsSummary,
                    requestedDeepAppXRay = combinedDeepAppXRay,
                    liveNotificationsAndOtpSummary = livePhoneNotifAndOtps,
                    savedUserFieldsSummary = savedUserFieldsSummary,
                    workingMemoryNotes = session.workingMemoryNotes,
                    alreadySpokenHindiHistory = session.alreadySpokenHindiHistory
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (liveErr: Throwable) {
            if (activePipe != null) {
                // NEVER shut down or pause mid-task on a live WebSocket drop!
                // Reconnect fresh OR seamlessly fall back to standard resilient AI execution for the rest of the task.
                Log.w(TAG, "${activePipe.pipeLabel} error on Step ${session.stepNum} (${liveErr.message}); auto-recovering via standard AI execution so task does NOT stop!")
                session.liveVideoStreamJob?.cancel()
                if (activePipe === persistentTaskPipe) {
                    // Re-establish persistent Task Tunnel in background so user never loses their connected session
                    serviceScope.launch(Dispatchers.IO) {
                        runCatching {
                            if (activePipe is com.example.ai.GeminiLiveWebSocketEngine) {
                                activePipe.disconnect()
                            } else {
                                activePipe.close()
                            }
                            delay(800L)
                            if (AgentRuntimeState.state.value.isTaskLiveWsConnected && persistentTaskPipe === activePipe) {
                                activePipe.connect()
                            }
                        }
                    }
                } else {
                    runCatching { activePipe.close() }
                }
                session.livePipe = null
                session.livePipeBrokenFallenBackToStandard = true
                chatRepository.addSystemMessage(
                    text = "🔄 ${activePipe.pipeLabel} कनेक्शन कट गया था — टास्क बंद किए बिना स्टैंडर्ड AI पाइपलाइन से जारी है!",
                    badge = "AUTO-RECOVER 🔄"
                )
                return try {
                    val recoveredDecision = decideNextActionWithResilientRetry(
                        goal = session.activeUserCommand,
                        planSteps = session.milestones,
                        currentStepNumber = session.stepNum,
                        currentPackage = snapshot.packageName,
                        screenElementsFormatted = formattedElementsWithDiff,
                        persistedMemoryContext = "",
                        alreadySearchedQuery = session.activeSearchQueryInSession,
                        failedElementsBlacklist = session.failedElementsBlacklist,
                        actionHistory = session.actionHistory,
                        loopWarningAlert = activeLoopWarning,
                        isPlayStoreInstalled = session.isPlayStoreOnPhone,
                        unavailableAppsBlacklist = session.unavailableAppsBlacklist,
                        lastStepVerificationSummary = session.lastStepVerificationSummary,
                        lastStepConfirmedSuccess = session.lastStepConfirmedSuccess,
                        fullPageSliceScreenshots = fullPageSliceScreenshots,
                        milestones = session.milestones,
                        completedMilestones = session.completedMilestones,
                        plannedSearchKeywords = session.plannedSearchKeywords,
                        expectedEndScreen = session.expectedEndScreen,
                        installedAppsSummary = liveAppsSummary,
                        requestedDeepAppXRay = combinedDeepAppXRay,
                        liveNotificationsAndOtpSummary = livePhoneNotifAndOtps,
                        savedUserFieldsSummary = savedUserFieldsSummary,
                        workingMemoryNotes = session.workingMemoryNotes,
                        alreadySpokenHindiHistory = session.alreadySpokenHindiHistory
                    )
                    if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) {
                        false
                    } else {
                        val guarded = guardLivePipeDecision(session, snapshot, recoveredDecision)
                        if (guarded == null) {
                            session.stepNum++
                            false
                        } else {
                            recordAndExecuteGuardedDecision(session, liveA11y, snapshot, currentSignature, guarded)
                        }
                    }
                } catch (ce2: CancellationException) {
                    throw ce2
                } catch (recoverErr: Throwable) {
                    Log.w(TAG, "Recovered AI call threw (${recoverErr.message}); waiting briefly and retrying next loop iteration")
                    delay(1200L)
                    session.stepNum++
                    false
                }
            }
            throw liveErr
        } finally {
            fullPageSliceScreenshots.forEach { (_, bmp) ->
                runCatching { bmp.recycle() }
            }
        }

        // CRITICAL PAUSE/STOP GUARD: If user pressed Pause or Close while AI was thinking, abort immediately!
        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) {
            return false
        }

        val decision = if (activePipe != null) {
            guardLivePipeDecision(session, snapshot, rawDecision) ?: return false
        } else {
            rawDecision
        }

        if (decision.action == AgentActionType.BACK) {
            session.errorOrStuckStrikeCount++
            if (!session.lastClickedElementLabel.isNullOrBlank()) {
                session.failedElementsBlacklist.add("'${session.lastClickedElementLabel}' in ${session.lastClickedPackage}")
            }
            if (session.lastClickedElementId != null) {
                session.failedElementsBlacklist.add("#${session.lastClickedElementId} in ${session.lastClickedPackage}")
            }
        }

        return recordAndExecuteGuardedDecision(session, liveA11y, snapshot, currentSignature, decision)
    }

    /**
     * System-level loading barrier before taking the screenshot for AI:
     * If Chrome, a web link, or an app is currently loading (`isScreenStillLoading`),
     * automatically waits up to 6.5s (`awaitChromeOrAppLoadSettled`, abortable immediately on Pause/Close)
     * until 2 consecutive settled non-loading frames render so AI never hallucinates on a half-loaded screen!
     */
    private suspend fun prepareSnapshotAndRunProactiveFixes(
        liveA11y: TapMindAccessibilityService
    ): ScreenUiSnapshot? {
        if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return null
        val timeSinceUserTouch = System.currentTimeMillis() - liveA11y.lastUserInteractionTimestamp
        if (timeSinceUserTouch in 0..450L) {
            updateLiveNotificationAndHud(
                title = "TapMind • User Touch Active",
                body = "आप स्क्रीन टच कर रहे हैं — TapMind साथ चल रहा है...",
                badge = "USER TOUCH",
                isPaused = false,
                isRunning = true
            )
            delay(120L)
        }
        val initialSnap = liveA11y.captureScreenSnapshot()
        if (!initialSnap.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(initialSnap)) {
            AgentRuntimeState.update {
                it.copy(
                    liveStatusLine = "⏳ पेज/ऐप पूरा लोड होने का इंतज़ार कर रहा हूँ...",
                    activeActionBadge = "LOADING WAIT ⏳"
                )
            }
            updateLiveNotificationAndHud(
                title = "TapMind • Waiting for Proper Load ⏳",
                body = "स्क्रीन पूरा लोड होने का इंतज़ार कर रहा हूँ ताकि सही रिजल्ट दिखे...",
                badge = "LOADING ⏳",
                isPaused = false,
                isRunning = true
            )
            return liveA11y.awaitChromeOrAppLoadSettled(
                maxWaitMs = 6500L,
                shouldAbort = { AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING }
            )
        }
        return initialSnap
    }

    private fun buildActiveLoopWarning(session: AgentLoopSessionState, packageName: String): String {
        return buildString {
            if (hasScrollLoopOrOscillation(session.recentScrollDirections, session.consecutiveScrollCount) ||
                session.consecutiveScrollCount >= 2
            ) {
                append("CRITICAL SCROLL LOOP WARNING (${session.consecutiveScrollCount} consecutive scrolls: ${session.recentScrollDirections.takeLast(4).joinToString("->")} in $packageName): ")
                append("STOP SCROLLING IMMEDIATELY! Do NOT scroll UP/DOWN again! ")
                append("Inspect the visible #elementId numbers AND color boxes on the 1440px screenshot right now and CLICK `#id` (even under TEXT items) or use `TAP_XY(x,y)` directly, or press BACK / type search!")
            }
            if (session.sameTargetClickRepeatCount >= 2 || session.identicalScreenCount >= 2) {
                if (isNotEmpty()) append('\n')
                append("You already tried '${session.lastClickedElementLabel ?: "element #${session.lastClickedElementId}"}' in $packageName multiple times and the screen did NOT advance! ")
                append("Try a different element, TAP_XY on the visual icon, or OPEN_ACTIVITY.")
            } else if (session.identicalScreenCount == 1 && session.consecutiveScrollCount == 0) {
                append("Note: Screen looked similar after last action. Verify whether it is still loading (use wait_and_watch) or needs a different control.")
            }
        }
    }

    private suspend fun recordAndExecuteGuardedDecision(
        session: AgentLoopSessionState,
        liveA11y: TapMindAccessibilityService,
        snapshot: ScreenUiSnapshot,
        currentSignature: String,
        decision: AgentActionDecision
    ): Boolean {
        val stepNum = session.stepNum
        val activeUserCommand = session.activeUserCommand

        // 1. Save any newly extracted memory note (OTP, number, result, fact) into AI Working Memory
        if (!decision.extractedMemoryNote.isNullOrBlank() &&
            !session.workingMemoryNotes.contains(decision.extractedMemoryNote)
        ) {
            session.workingMemoryNotes.add(decision.extractedMemoryNote)
        }

        // 2. Fetch On-Demand Deep App X-Ray if the AI requested specific app(s) on this step
        val newlyRequestedApps = buildList {
            addAll(decision.requestDeepAppInfo)
            if (decision.action == AgentActionType.INSPECT_APP && !decision.appNameOrPackage.isNullOrBlank()) {
                add(decision.appNameOrPackage)
            }
        }.filter { it.isNotBlank() && !session.requestedDeepAppXRayMap.containsKey(it.lowercase()) }.distinct()

        if (newlyRequestedApps.isNotEmpty()) {
            val xRay = AppLauncherHelper.getDeepAppXRayInfo(applicationContext, newlyRequestedApps)
            if (xRay.isNotBlank()) {
                newlyRequestedApps.forEach { app ->
                    session.requestedDeepAppXRayMap[app.lowercase()] = xRay
                }
                session.workingMemoryNotes.add("Deep X-Ray loaded for ${newlyRequestedApps.joinToString()}")
            }
        }

        // 3. STRICT SEQUENTIAL STEP VERIFICATION LOCK (NEVER JUMP AHEAD OR FALSELY TICK AN UNVERIFIED STEP!):
        val stepVerificationOutcome = verifyAndAdvanceSequentialMilestone(
            milestones = session.milestones,
            completedMilestones = session.completedMilestones,
            stepNum = stepNum,
            lastStepConfirmedSuccess = session.lastStepConfirmedSuccess,
            decision = decision
        )
        if (stepVerificationOutcome.blockedReason.isNotBlank()) {
            session.lastStepVerificationSummary = stepVerificationOutcome.blockedReason
            session.forceVisualAuditNextTurn = true
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "🛡️ Verification Lock: ${stepVerificationOutcome.blockedReasonHindi}",
                actionBadge = "VERIFY LOCK 🛡️"
            )
            // If AI tried to jump past an unverified active step while the previous action had NOT even succeeded,
            // block executing the out-of-order action so AI verifies/completes the current active step first!
            if (stepVerificationOutcome.wasOutOfOrderJump && !session.lastStepConfirmedSuccess && decision.action != AgentActionType.DONE) {
                session.actionHistory.add("Step $stepNum [STEP_JUMP_BLOCKED]: Must verify #${stepVerificationOutcome.activeIdxBefore} first")
                session.stepNum++
                return false
            }
        }

        // Apply any mid-task AI plan edits (ADD continuation steps, REMOVE genuinely unnecessary later steps, or REPLACE remaining)
        val allowRemovingActive = session.lastStepConfirmedSuccess &&
            decision.lastStepVerified == true &&
            decision.planChangeReason.isNotBlank()
        if (decision.addMilestones.isNotEmpty() ||
            decision.removeMilestoneIndices.isNotEmpty() ||
            !decision.updatedRemainingSteps.isNullOrEmpty()
        ) {
            applyDynamicPlanEdits(
                session = session,
                addMilestones = decision.addMilestones,
                removeMilestoneIndices = decision.removeMilestoneIndices,
                updatedRemainingSteps = decision.updatedRemainingSteps,
                planChangeReason = decision.planChangeReason,
                allowRemovingCurrentActive = allowRemovingActive
            )
        }

        // If all planned milestones were already [✓] (exhausted!) and AI is still taking real non-DONE steps
        // without explicitly providing addMilestones/updatedRemainingSteps, auto-append the active continuation step
        // so the checklist continues smoothly from current state until the task genuinely completes!
        if (decision.action != AgentActionType.DONE &&
            decision.action != AgentActionType.PAUSE_FOR_USER &&
            decision.action != AgentActionType.ASK_USER &&
            session.milestones.isNotEmpty() &&
            session.milestones.indices.all { it in session.completedMilestones }
        ) {
            val autoContinuationLabel = decision.createdSingleStep
                .ifBlank { decision.thought }
                .trim()
                .take(96)
                .ifBlank { "Continue toward: ${session.activeUserCommand.take(60)}" }
            session.milestones.add(autoContinuationLabel)
            session.checklistExhaustedAuditDoneAtCount = -1
            chatRepository.addSystemMessage(
                text = "➕ Continuation Step Added (#${session.milestones.lastIndex}): $autoContinuationLabel",
                badge = "NEW STEP ➕"
            )
        }

        val badge = decision.toActionBadge()
        val checklistPreview = formatChecklistProgressSummary(session)
        val displayThought = buildString {
            val verifyText = decision.verificationNote.ifBlank { decision.screenAnalysis }
            if (verifyText.isNotBlank()) {
                val verifyBadge = when (decision.lastStepVerified) {
                    true -> "✅ Step Verified"
                    false -> "⚠️ Prev Step Issue Detected"
                    null -> "🔍 Live Check"
                }
                append("$verifyBadge: $verifyText\n")
            }
            val singleStepLine = decision.createdSingleStep.ifBlank { decision.thought }
            append("🎯 Action: $singleStepLine")
            if (decision.chainedActions.size > 1) {
                append("\n🤖 Multi-Step Chain (${decision.chainedActions.size} steps): ")
                append(
                    decision.chainedActions.mapIndexed { idx, sub ->
                        val name = sub.subAgentName.ifBlank { "Step-${idx + 1}" }
                        val target = sub.targetLabel ?: sub.targetViewIdName ?: sub.appNameOrPackage ?: sub.text ?: sub.elementId?.let { "#$it" } ?: ""
                        "$name[${sub.action}($target)]"
                    }.joinToString(" → ")
                )
            }
            if (!decision.extractedMemoryNote.isNullOrBlank()) {
                append("\n🧠 Saved to Memory: ${decision.extractedMemoryNote}")
            }
            if (checklistPreview.isNotBlank()) {
                append("\n📋 Live Checklist:\n$checklistPreview")
            }
            if (decision.spokenHindi.isNotBlank()) {
                append("\n🔊 ${decision.spokenHindi}")
            }
        }

        chatRepository.addStepMessage(
            stepNumber = stepNum,
            thought = displayThought,
            actionBadge = badge
        )

        val (execCurStep, execTotalSteps) = currentStepProgress(session)
        AgentRuntimeState.update {
            it.copy(
                currentStep = execCurStep,
                maxSteps = execTotalSteps,
                activeModel = decision.modelUsed.ifBlank { it.activeModel },
                liveStatusLine = "Step $execCurStep/$execTotalSteps • ${decision.spokenHindi.ifBlank { decision.thought }}",
                activeActionBadge = "STEP $execCurStep/$execTotalSteps"
            )
        }
        updateLiveNotificationAndHud(
            title = "TapMind • Step $execCurStep/$execTotalSteps ($badge)",
            body = decision.spokenHindi.ifBlank { decision.thought },
            badge = "STEP $execCurStep/$execTotalSteps",
            isPaused = false,
            isRunning = true,
            progressCurrent = execCurStep,
            progressTotal = execTotalSteps
        )

        // Track spoken Hindi so AI never repeats the same sentence again
        if (decision.spokenHindi.isNotBlank()) {
            session.alreadySpokenHindiHistory.add(decision.spokenHindi)
        }

        if (decision.action == AgentActionType.DONE) {
            // Brief settle check only if screen is visibly mid-load (never traps AI in rejection loops!)
            var freshCheckSnap = liveA11y.captureScreenSnapshot()
            if (!freshCheckSnap.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(freshCheckSnap)) {
                freshCheckSnap = liveA11y.awaitChromeOrAppLoadSettled(
                    maxWaitMs = 3500L,
                    shouldAbort = { AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING }
                )
                if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) return false
            }

            // Only guard against an accidental Turn-1 finish before leaving TapMind for an actual app-control command
            val goalAsksHome = session.activeUserCommand.contains("home", ignoreCase = true) ||
                session.activeUserCommand.contains("close", ignoreCase = true)
            if (session.stepNum <= 1 &&
                freshCheckSnap.isOwnTapMindAppScreen &&
                !goalAsksHome &&
                !com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal(session.activeUserCommand) &&
                session.finalVerificationAuditCount == 0
            ) {
                session.finalVerificationAuditCount++
                session.lastStepVerificationSummary =
                    "You are still on TapMind's own screen on Step 1 before performing any action for '${session.activeUserCommand}'. Execute the requested task first, then call `finish_task` once complete."
                session.stepNum++
                return false
            }

            // Mark all planned milestones complete and immediately pause + notify user!
            session.milestones.indices.forEach { session.completedMilestones.add(it) }
            completeTaskWithSummary(session, freshCheckSnap, decision)
            return true
        }

        // Trust AI's pause decision freely without hardcoded override loops
        if (decision.action == AgentActionType.PAUSE_FOR_USER) {
            val pauseReason = decision.pauseReasonHindi?.takeIf { it.isNotBlank() }
                ?: decision.spokenHindi.ifBlank { decision.thought.ifBlank { "AI ने आपके इनपुट या चेक के लिए टास्क पॉज़ किया है — तैयार होने पर ▶ दबाएँ।" } }
            pauseExecution(
                reason = pauseReason,
                speakAloud = true,
                customSuggestions = decision.suggestedNextTasks
            )
            session.actionHistory.add("Step $stepNum [PAUSE_FOR_USER]: Paused by AI ($pauseReason)")
            session.stepNum++
            return false
        }

        if (decision.action == AgentActionType.ASK_USER) {
            val questionHindi = decision.spokenHindi.ifBlank { decision.thought.ifBlank { "दोस्त, आगे बढ़ने के लिए कृपया नोटिफिकेशन बार से एक सुझाव चुनें या जवाब दें।" } }
            pauseExecution(
                reason = "🎙️ $questionHindi",
                speakAloud = true,
                customSuggestions = decision.suggestedNextTasks
            )
            session.actionHistory.add("Step $stepNum [ASK_USER_PAUSED]: Asked user ($questionHindi)")
            session.stepNum++
            return false
        }

        if (decision.action == AgentActionType.SCROLL &&
            decision.chainedActions.none { it.action != AgentActionType.SCROLL } &&
            hasScrollLoopOrOscillation(session.recentScrollDirections, session.consecutiveScrollCount) &&
            session.blockedScrollLoopOnScreenCount < 3
        ) {
            session.blockedScrollLoopOnScreenCount++
            session.forceVisualAuditNextTurn = true
            session.lastStepConfirmedSuccess = false
            session.lastStepVerificationSummary =
                "🛡️ SCROLL LOOP BREAKER ACTIVE (#${session.blockedScrollLoopOnScreenCount}): Your last ${session.consecutiveScrollCount} actions were ALL scrolls (${session.recentScrollDirections.takeLast(4).joinToString(" -> ")}) without clicking anything! " +
                "SCROLL is BLOCKED on this turn. Look carefully at this 1440px HD annotated screenshot and LIVE_SCREEN_UI: tap the visible button (`CLICK` with `#elementId` even under TEXT, or `TAP_XY(x,y)`), use `TYPE` to search, or press `BACK`/`OPEN_APP`!"
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "🛡️ Scroll Loop Breaker: AI बार-बार सिर्फ स्क्रॉल कर रहा था (${session.recentScrollDirections.takeLast(4).joinToString(" → ")}) — स्क्रॉल रोककर AI को स्क्रीन पर दिख रहा बटन क्लिक करने का निर्देश दिया गया।",
                actionBadge = "SCROLL LOOP BROKEN 🛡️"
            )
            session.actionHistory.add("Step $stepNum [SCROLL_LOOP_BLOCKED]: Forced AI to click/act instead of scrolling (${session.recentScrollDirections.takeLast(4).joinToString("->")})")
            session.stepNum++
            return false
        }

        if (decision.spokenHindi.isNotBlank()) {
            voiceController.speakDevanagariNonBlocking(decision.spokenHindi)
        }

        var forcePhysicalTouchOnThisClick = false
        if (decision.action == AgentActionType.CLICK && decision.elementId != null) {
            val clickedEl = snapshot.elements.firstOrNull { it.id == decision.elementId }
            val newLabel = clickedEl?.label
            val isSameElement = (
                (!newLabel.isNullOrBlank() && newLabel.equals(session.lastClickedElementLabel, ignoreCase = true)) ||
                    decision.elementId == session.lastClickedElementId
                ) && snapshot.packageName == session.lastClickedPackage

            if (isSameElement) {
                session.sameTargetClickRepeatCount++
                forcePhysicalTouchOnThisClick = true
            } else {
                session.sameTargetClickRepeatCount = 1
            }
            session.lastClickedElementLabel = newLabel
            session.lastClickedElementId = decision.elementId
            session.lastClickedPackage = snapshot.packageName
        } else if (decision.action != AgentActionType.WAIT) {
            session.sameTargetClickRepeatCount = 0
        }

        val outcome = executeDecisionOrBatchOnDevice(
            session = session,
            a11y = liveA11y,
            decision = decision,
            forcePhysicalTouch = forcePhysicalTouchOnThisClick
        )
        if (outcome.startsWith("Failed", ignoreCase = true) ||
            outcome.contains("failed", ignoreCase = true) ||
            outcome.contains("Could not", ignoreCase = true)
        ) {
            session.errorOrStuckStrikeCount++
            if (!session.lastClickedElementLabel.isNullOrBlank()) {
                session.failedElementsBlacklist.add("'${session.lastClickedElementLabel}' in ${session.lastClickedPackage}")
            }
            if (session.lastClickedElementId != null) {
                session.failedElementsBlacklist.add("#${session.lastClickedElementId} in ${session.lastClickedPackage}")
            }
            if (decision.action == AgentActionType.OPEN_APP) {
                val failedApp = (decision.appNameOrPackage ?: decision.text ?: "").trim()
                if (failedApp.isNotBlank()) {
                    session.unavailableAppsBlacklist.add(failedApp)
                }
            }
        }

        val stepSummaryLine = "Step $stepNum [$badge]: ${decision.thought} -> $outcome"
        session.actionHistory.add(stepSummaryLine)

        chatRepository.recordStepProgress(
            goal = activeUserCommand,
            stepNumber = stepNum,
            packageName = snapshot.packageName,
            actionType = badge,
            targetDescription = decision.thought,
            outcome = outcome,
            screenSummary = snapshot.elements.joinToString { it.label },
            lastSearchQuery = session.activeSearchQueryInSession,
            isCompleted = false
        )

        awaitStepCompletionVoiceAndVerify(
            session = session,
            liveA11y = liveA11y,
            beforeSnapshot = snapshot,
            beforeSignature = currentSignature,
            decision = decision,
            executionOutcome = outcome
        )

        session.stepNum++
        return false
    }

    /**
     * Main AI Direct Multi-Step Chaining (NO separate Sub-Agents):
     * - Executes either a single action OR Main AI's own ordered chain of forward actions (`decision.chainedActions`),
     *   such as OPEN_APP Chrome -> TYPE search query in `url_bar` in a single turn!
     * - If Main AI placed Step 1 in top-level `decision.action` and put follow-up steps in `chainedActions`,
     *   Step 1 is automatically prepended so every step runs cleanly in sequence without skipping.
     * - ZERO-GUESS TARGET LOCK & 100% SAFE FALLBACK:
     *   Before each chained step on a new screen, verifies `targetViewIdName`, `targetLabel`, or `elementId`
     *   on the live screen. If an unexpected popup/screen appears, stops chaining safely and hands straight back to Main AI!
     */
    private suspend fun executeDecisionOrBatchOnDevice(
        session: AgentLoopSessionState,
        a11y: TapMindAccessibilityService,
        decision: AgentActionDecision,
        forcePhysicalTouch: Boolean
    ): String {
        val rawBatch = decision.chainedActions
        if (rawBatch.isEmpty()) {
            val verifiedSingle = resolveSingleActionTargetForZeroWrongTouch(a11y, decision)
                ?: return "Target '${decision.targetLabel ?: decision.targetViewIdName ?: "#${decision.elementId}"}' shifted or disappeared before tap — re-observing fresh screen without wrong click"
            val singleOutcome = executeDecisionOnDevice(session, a11y, verifiedSingle, forcePhysicalTouch)
            updateSessionTrackersAfterAction(session, verifiedSingle.action, verifiedSingle.text, verifiedSingle.direction)
            return singleOutcome
        }

        val firstChained = rawBatch.first()
        val firstDuplicatesPrimary = firstChained.action == decision.action &&
            (firstChained.elementId == decision.elementId || firstChained.elementId == null) &&
            (firstChained.appNameOrPackage.equals(decision.appNameOrPackage, ignoreCase = true) || firstChained.appNameOrPackage.isNullOrBlank()) &&
            (firstChained.text.equals(decision.text, ignoreCase = true) || firstChained.text.isNullOrBlank())

        val batch = if (firstDuplicatesPrimary) {
            rawBatch
        } else {
            listOf(
                ChainedSubAction(
                    action = decision.action,
                    elementId = decision.elementId,
                    targetLabel = decision.targetLabel,
                    targetViewIdName = decision.targetViewIdName,
                    subAgentName = "Step-1",
                    text = decision.text,
                    appNameOrPackage = decision.appNameOrPackage,
                    activityName = decision.activityName,
                    intentAction = decision.intentAction,
                    url = decision.url,
                    direction = decision.direction,
                    scrollSteps = decision.scrollSteps,
                    scrollPixels = decision.scrollPixels,
                    x = decision.x,
                    y = decision.y,
                    pressEnter = decision.pressEnter,
                    waitSeconds = decision.waitSeconds,
                    waitUntilText = decision.waitUntilText
                )
            ) + rawBatch
        }

        if (batch.size <= 1) {
            val single = batch.first()
            val mergedSingle = decision.copy(
                action = single.action,
                elementId = single.elementId ?: decision.elementId,
                targetLabel = single.targetLabel ?: decision.targetLabel,
                targetViewIdName = single.targetViewIdName ?: decision.targetViewIdName,
                text = single.text ?: decision.text,
                appNameOrPackage = single.appNameOrPackage ?: decision.appNameOrPackage,
                activityName = single.activityName ?: decision.activityName,
                url = single.url ?: decision.url,
                direction = single.direction ?: decision.direction,
                scrollSteps = single.scrollSteps,
                x = single.x ?: decision.x,
                y = single.y ?: decision.y,
                pressEnter = single.pressEnter,
                waitSeconds = single.waitSeconds ?: decision.waitSeconds,
                waitUntilText = single.waitUntilText ?: decision.waitUntilText
            )
            val verifiedSingle = resolveSingleActionTargetForZeroWrongTouch(a11y, mergedSingle)
                ?: return "Target '${mergedSingle.targetLabel ?: mergedSingle.targetViewIdName ?: "#${mergedSingle.elementId}"}' shifted or disappeared before tap — re-observing fresh screen without wrong click"
            val singleOutcome = executeDecisionOnDevice(session, a11y, verifiedSingle, forcePhysicalTouch)
            updateSessionTrackersAfterAction(session, verifiedSingle.action, verifiedSingle.text, verifiedSingle.direction)
            return singleOutcome
        }

        // Background OTP & App X-Ray helper while Main AI executes its chained steps
        val backgroundHelperJob = serviceScope.launch(Dispatchers.IO) {
            runCatching {
                val pipelineApps = batch.mapNotNull { it.appNameOrPackage?.trim() }
                    .filter { it.isNotBlank() && !session.requestedDeepAppXRayMap.containsKey(it.lowercase()) }
                    .distinct()
                if (pipelineApps.isNotEmpty()) {
                    val prewarmedXRay = AppLauncherHelper.getDeepAppXRayInfo(applicationContext, pipelineApps)
                    if (prewarmedXRay.isNotBlank()) {
                        pipelineApps.forEach { app ->
                            session.requestedDeepAppXRayMap[app.lowercase()] = prewarmedXRay
                        }
                    }
                }

                while (isActive) {
                    val liveNotifSummary = a11y.getLivePhoneDataAndOtpSummary()
                    val freshOtps = TapMindAccessibilityService.extractOtpCodesFromText(liveNotifSummary)
                    for (otp in freshOtps) {
                        val note = "Captured live OTP during step chain: $otp"
                        if (!session.workingMemoryNotes.contains(note)) {
                            session.workingMemoryNotes.add(note)
                        }
                    }
                    delay(220L)
                }
            }
        }

        val outcomes = mutableListOf<String>()
        val initialBatchPkg = a11y.getCurrentForegroundPackage()
        var navigatedToNewScreenInBatch = false
        try {
            for ((idx, sub) in batch.withIndex()) {
                if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) {
                    outcomes.add("[Paused/Stopped by user before Step-${idx + 1}]")
                    break
                }
                val stepLabel = "Step-${idx + 1}"
                val targetDesc = sub.targetLabel ?: sub.targetViewIdName ?: sub.appNameOrPackage ?: sub.text ?: sub.elementId?.let { "#$it" } ?: ""

                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "⚡ Turbo Batch [${idx + 1}/${batch.size}]: ${sub.action} $targetDesc",
                        activeActionBadge = "BATCH ${idx + 1}/${batch.size} ⚡"
                    )
                }
                updateLiveNotificationAndHud(
                    title = "TapMind • Turbo Batch [${idx + 1}/${batch.size}]",
                    body = "${sub.action} $targetDesc",
                    badge = "BATCH ${idx + 1}/${batch.size} ⚡",
                    isPaused = false,
                    isRunning = true
                )

                if (sub.spokenHindiNote.isNotBlank() &&
                    session.alreadySpokenHindiHistory.none { it.equals(sub.spokenHindiNote, ignoreCase = true) }
                ) {
                    session.alreadySpokenHindiHistory.add(sub.spokenHindiNote)
                    voiceController.speakDevanagariNonBlocking(sub.spokenHindiNote)
                }

                // Safety Guard: If an unexpected Android permission popup appeared mid-batch, pause batch immediately
                // so the AI sees and handles the permission dialog cleanly on the very next cycle!
                val currentLivePkgBeforeSub = a11y.getCurrentForegroundPackage()
                if (idx > 0 &&
                    currentLivePkgBeforeSub.contains("permissioncontroller", ignoreCase = true) &&
                    !initialBatchPkg.contains("permissioncontroller", ignoreCase = true) &&
                    !(sub.targetLabel.orEmpty().contains("allow", ignoreCase = true) ||
                        sub.targetLabel.orEmpty().contains("while using", ignoreCase = true))
                ) {
                    outcomes.add("[$stepLabel: Unexpected permission dialog detected — handing to AI]")
                    break
                }

                var resolvedElementId: Int? = sub.elementId
                val needsLiveTargetResolution = (
                    sub.action == AgentActionType.CLICK ||
                        sub.action == AgentActionType.LONG_CLICK ||
                        sub.action == AgentActionType.TYPE
                    ) && (idx > 0 || !sub.targetLabel.isNullOrBlank() || !sub.targetViewIdName.isNullOrBlank())

                if (needsLiveTargetResolution) {
                    val snapCheck = a11y.captureScreenSnapshot()
                    if (!snapCheck.isOwnTapMindAppScreen && a11y.isScreenStillLoading(snapCheck)) {
                        a11y.awaitChromeOrAppLoadSettled(maxWaitMs = 2000L)
                    }

                    val matchedNode = a11y.findOrScrollToSubAgentTarget(
                        targetElementId = sub.elementId,
                        targetViewIdName = sub.targetViewIdName,
                        targetLabel = sub.targetLabel,
                        expectedScreenMarker = sub.expectedScreenMarker,
                        requireEditable = (sub.action == AgentActionType.TYPE),
                        allowSameScreenIdMatch = (idx == 0 || !navigatedToNewScreenInBatch)
                    )

                    if (matchedNode != null) {
                        resolvedElementId = matchedNode.id
                    } else if (idx > 0 || !sub.targetLabel.isNullOrBlank() || !sub.targetViewIdName.isNullOrBlank()) {
                        val fallbackMsg = "Safe Fallback [$stepLabel]: Target '${sub.targetLabel ?: sub.targetViewIdName ?: "#${sub.elementId}"}' not on screen — handing to AI"
                        outcomes.add("[$stepLabel: $fallbackMsg]")
                        break
                    }
                }

                val pkgBeforeAction = a11y.getCurrentForegroundPackage()
                val subDecision = AgentActionDecision(
                    thought = "Turbo $stepLabel [${idx + 1}/${batch.size}] ${sub.action}",
                    action = sub.action,
                    elementId = resolvedElementId,
                    targetLabel = sub.targetLabel,
                    targetViewIdName = sub.targetViewIdName,
                    text = sub.text,
                    appNameOrPackage = sub.appNameOrPackage,
                    activityName = sub.activityName,
                    intentAction = sub.intentAction,
                    url = sub.url,
                    direction = sub.direction,
                    scrollSteps = 1,
                    scrollPixels = sub.scrollPixels,
                    x = sub.x,
                    y = sub.y,
                    pressEnter = sub.pressEnter,
                    waitSeconds = sub.waitSeconds,
                    waitUntilText = sub.waitUntilText
                )
                val subOutcome = executeDecisionOnDevice(
                    session = session,
                    a11y = a11y,
                    decision = subDecision,
                    forcePhysicalTouch = true
                )
                outcomes.add("[$stepLabel: $subOutcome]")
                updateSessionTrackersAfterAction(session, sub.action, sub.text, sub.direction)

                val subFailed = subOutcome.startsWith("Failed", ignoreCase = true) ||
                    subOutcome.contains("Could not", ignoreCase = true)
                if (subFailed) {
                    break
                }

                // Zero-Skip Rule: After ANY SCROLL, always stop the batch immediately so AI receives
                // the fresh screenshot & UI of the newly revealed viewport before clicking or scrolling again!
                if (sub.action == AgentActionType.SCROLL) {
                    navigatedToNewScreenInBatch = true
                    break
                }

                // After WAIT >= 2s, allow continuing ONLY if the next action has a live label/viewId
                if (sub.action == AgentActionType.WAIT && (sub.waitSeconds ?: 0) >= 2) {
                    navigatedToNewScreenInBatch = true
                    val nextSub = batch.getOrNull(idx + 1)
                    val nextNeedsElementIdOnly = nextSub != null &&
                        (nextSub.action == AgentActionType.CLICK ||
                            nextSub.action == AgentActionType.LONG_CLICK ||
                            nextSub.action == AgentActionType.TYPE) &&
                        nextSub.targetLabel.isNullOrBlank() &&
                        nextSub.targetViewIdName.isNullOrBlank()
                    if (nextNeedsElementIdOnly) {
                        break
                    }
                }

                if (idx < batch.lastIndex) {
                    if (sub.action == AgentActionType.OPEN_APP ||
                        sub.action == AgentActionType.OPEN_ACTIVITY ||
                        sub.action == AgentActionType.OPEN_URL
                    ) {
                        navigatedToNewScreenInBatch = true
                        awaitScreenSettledAfterLaunch(
                            liveA11y = a11y,
                            previousPackage = pkgBeforeAction
                        )
                    } else {
                        a11y.awaitUiEventOrChangeFast(85L)
                        val pkgAfterAction = a11y.getCurrentForegroundPackage()
                        if (pkgAfterAction != pkgBeforeAction) {
                            navigatedToNewScreenInBatch = true
                        }
                    }
                    a11y.captureScreenSnapshot()
                }
            }
        } finally {
            backgroundHelperJob.cancel()
        }
        return outcomes.joinToString(" → ")
    }

    private fun updateSessionTrackersAfterAction(
        session: AgentLoopSessionState,
        action: AgentActionType,
        typedText: String?,
        scrollDir: String?
    ) {
        if (action == AgentActionType.SCROLL) {
            val normalizedDir = if (scrollDir.equals("UP", ignoreCase = true)) "UP" else "DOWN"
            session.consecutiveScrollCount++
            session.recentScrollDirections.add(normalizedDir)
            if (session.recentScrollDirections.size > 8) {
                session.recentScrollDirections.removeAt(0)
            }
            if (normalizedDir == "UP") {
                session.consecutiveUpScrolls++
                session.consecutiveDownScrolls = 0
            } else {
                session.consecutiveDownScrolls++
                session.consecutiveUpScrolls = 0
            }
        } else if (action != AgentActionType.WAIT) {
            if (action == AgentActionType.TYPE && !typedText.isNullOrBlank()) {
                session.activeSearchQueryInSession = typedText
            }
            session.consecutiveDownScrolls = 0
            session.consecutiveUpScrolls = 0
            session.consecutiveScrollCount = 0
            session.recentScrollDirections.clear()
            session.blockedScrollLoopOnScreenCount = 0
        }
    }

    private fun computeUiSignature(snapshot: ScreenUiSnapshot): String {
        return "${snapshot.packageName}:${
            snapshot.elements.take(120).joinToString("|") { el ->
                val stateFlags = buildString {
                    if (el.isCheckable) append(if (el.isChecked) ":1" else ":0")
                    if (el.isSelected) append(":S")
                    if (el.isFocused) append(":F")
                }
                "${el.label.trim().take(48)}$stateFlags"
            }
        }"
    }

    private suspend fun awaitScreenSettledAfterLaunch(
        liveA11y: TapMindAccessibilityService,
        previousPackage: String
    ) {
        var lastSig = ""
        var stableFrames = 0
        var transitioned = false
        var pollCount = 0

        while (serviceScope.isActive && AgentRuntimeState.state.value.status == AgentRunStatus.RUNNING) {
            liveA11y.awaitUiEventOrChangeFast(75L)
            pollCount++
            val snap = liveA11y.captureScreenSnapshot()
            val leftPrevious = snap.packageName.isNotBlank() &&
                snap.packageName != applicationContext.packageName &&
                !snap.isOwnTapMindAppScreen &&
                (snap.packageName != previousPackage || snap.elements.isNotEmpty())
            val stillLoading = liveA11y.isScreenStillLoading(snap)

            if (leftPrevious) {
                transitioned = true
            }
            val sig = computeUiSignature(snap)
            if (transitioned && !stillLoading && snap.elements.isNotEmpty()) {
                if (sig == lastSig || pollCount >= 2) {
                    break
                }
                lastSig = sig
            } else {
                lastSig = sig
            }

            if (!stillLoading && pollCount >= 4 && snap.elements.isNotEmpty()) {
                break
            }
            if (pollCount >= 12) {
                break
            }
        }
    }

    /**
     * Checks whether the AI's claimed `verificationEvidence` actually matches visible UI elements on the LIVE screen
     * (beyond generic filler words or the app's own package name) so AI cannot hallucinate fake completions!
     */
    private fun verifyEvidenceAgainstLiveScreen(
        evidenceText: String,
        snapshot: ScreenUiSnapshot
    ): Boolean = verifyEvidenceAgainstLiveScreenStrict(evidenceText, snapshot)

    private fun isGenuineHumanBlockerOnScreen(
        snapshot: ScreenUiSnapshot,
        reasonText: String
    ): Boolean {
        val combined = buildString {
            append(reasonText.lowercase()).append(' ')
            append(snapshot.packageName.lowercase()).append(' ')
            snapshot.elements.take(60).forEach { el ->
                append(el.label.lowercase()).append(' ')
            }
        }
        val blockerKeywords = listOf(
            "captcha", "recaptcha", "i'm not a robot", "puzzle", "verify you are human",
            "biometric", "fingerprint", "face unlock", "face id", "pattern", "device pin",
            "upi pin", "enter upi", "mpin", "cvv", "atm pin", "security key", "passkey",
            "कैप्चा", "फिंगरप्रिंट", "बायोमेट्रिक", "यूपीआई पिन"
        )
        return blockerKeywords.any { combined.contains(it) }
    }

    private suspend fun awaitStepCompletionVoiceAndVerify(
        session: AgentLoopSessionState,
        liveA11y: TapMindAccessibilityService,
        beforeSnapshot: ScreenUiSnapshot,
        beforeSignature: String,
        decision: AgentActionDecision,
        executionOutcome: String
    ) {
        val stepNum = session.stepNum
        val outcomeLower = executionOutcome.lowercase()
        val executionReportedFailure = outcomeLower.startsWith("failed") ||
            outcomeLower.contains("failed") ||
            outcomeLower.contains("could not") ||
            outcomeLower.contains("shifted or disappeared")

        val isHeavyNavAction = decision.action == AgentActionType.OPEN_APP ||
            decision.action == AgentActionType.OPEN_ACTIVITY ||
            decision.action == AgentActionType.OPEN_URL ||
            (decision.action == AgentActionType.TYPE && decision.pressEnter)
        val maxSettleWaitMs = when {
            decision.action == AgentActionType.WAIT -> 350L
            isHeavyNavAction -> 5800L
            decision.action == AgentActionType.CLICK || decision.action == AgentActionType.TAP_XY || decision.action == AgentActionType.BACK -> 4200L
            else -> 2200L
        }

        var afterSnapshot = liveA11y.captureScreenSnapshot()
        if (!executionReportedFailure && decision.action != AgentActionType.WAIT) {
            val waitStart = System.currentTimeMillis()
            var lastSeenSig = computeUiSignature(afterSnapshot)
            var stableNonLoadingFrames = 0
            var observedChange = false

            while (serviceScope.isActive &&
                AgentRuntimeState.state.value.status == AgentRunStatus.RUNNING &&
                (System.currentTimeMillis() - waitStart) < maxSettleWaitMs
            ) {
                val currentSig = computeUiSignature(afterSnapshot)
                val stillLoading = !afterSnapshot.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(afterSnapshot)
                val changedFromBefore = afterSnapshot.packageName != beforeSnapshot.packageName ||
                    currentSig != beforeSignature

                if (changedFromBefore) {
                    observedChange = true
                    if (!stillLoading && currentSig == lastSeenSig) {
                        stableNonLoadingFrames++
                        if (stableNonLoadingFrames >= 2) {
                            // Properly loaded AND stabilized for 2 consecutive frames!
                            break
                        }
                    } else {
                        stableNonLoadingFrames = 0
                    }
                } else if (!stillLoading && !isHeavyNavAction && (System.currentTimeMillis() - waitStart) >= 750L) {
                    // Non-navigation action showed no change after 750ms -> don't stall needlessly
                    break
                } else if (!stillLoading && isHeavyNavAction && (System.currentTimeMillis() - waitStart) >= 1800L) {
                    break
                }

                lastSeenSig = currentSig
                liveA11y.awaitUiEventOrChangeFast(180L)
                if (AgentRuntimeState.state.value.status != AgentRunStatus.RUNNING) break
                afterSnapshot = liveA11y.captureScreenSnapshot()
            }
        }
        session.firstStepLoadWaitDone = true

        afterSnapshot = liveA11y.captureScreenSnapshot()
        val afterSignature = computeUiSignature(afterSnapshot)
        val afterStillLoading = !afterSnapshot.isOwnTapMindAppScreen && liveA11y.isScreenStillLoading(afterSnapshot)

        val beforeLabelSet = beforeSnapshot.elements.map { it.label.trim() }.filter { it.isNotBlank() }.toSet()
        val afterLabels = afterSnapshot.elements.map { it.label.trim() }.filter { it.isNotBlank() }
        val newlyAppearedLabels = afterLabels.filter { it !in beforeLabelSet }.distinct().take(7)

        // For TYPE actions, mechanically verify whether the typed text (or prefix) is actually visible in the resulting UI!
        val typedTextToVerify = decision.text?.trim().orEmpty()
        val typedTextVisibleOnScreen = if (decision.action == AgentActionType.TYPE && typedTextToVerify.isNotBlank()) {
            val probe = typedTextToVerify.take(12).lowercase()
            afterLabels.any { it.lowercase().contains(probe) } ||
                afterSnapshot.packageName != beforeSnapshot.packageName ||
                (decision.pressEnter && afterSignature != beforeSignature)
        } else {
            true
        }

        val isConfirmed = when {
            executionReportedFailure -> false
            decision.action == AgentActionType.PEEK_NOTIFICATIONS ||
                decision.action == AgentActionType.INSPECT_APP ||
                decision.action == AgentActionType.WAIT -> true
            decision.action == AgentActionType.OPEN_APP ||
                decision.action == AgentActionType.OPEN_ACTIVITY ||
                decision.action == AgentActionType.OPEN_URL -> {
                afterSnapshot.packageName != applicationContext.packageName &&
                    !afterSnapshot.isOwnTapMindAppScreen &&
                    (afterSnapshot.packageName != beforeSnapshot.packageName || afterSignature != beforeSignature)
            }
            decision.action == AgentActionType.CLICK || decision.action == AgentActionType.TAP_XY || decision.action == AgentActionType.LONG_CLICK -> {
                val clickedNodeBefore = decision.elementId?.let { id ->
                    beforeSnapshot.elements.firstOrNull { it.id == id }
                }
                val sameUnchangedButtonStillThere = clickedNodeBefore != null &&
                    afterSnapshot.packageName == beforeSnapshot.packageName &&
                    afterSnapshot.elements.any { el ->
                        el.label.equals(clickedNodeBefore.label, ignoreCase = true) &&
                            kotlin.math.abs(el.centerX - clickedNodeBefore.centerX) < 28 &&
                            kotlin.math.abs(el.centerY - clickedNodeBefore.centerY) < 28
                    }
                afterSnapshot.packageName != beforeSnapshot.packageName ||
                    afterSignature != beforeSignature ||
                    !sameUnchangedButtonStillThere
            }
            decision.action == AgentActionType.TYPE -> {
                typedTextVisibleOnScreen && (afterSignature != beforeSignature || afterSnapshot.packageName != beforeSnapshot.packageName)
            }
            decision.action == AgentActionType.SCROLL ||
                decision.action == AgentActionType.BACK -> {
                afterSignature != beforeSignature || afterSnapshot.packageName != beforeSnapshot.packageName
            }
            else -> true
        }

        // Build factual Ground-Truth Mechanical Diff report for AI's next-step verification!
        val pkgDiff = if (beforeSnapshot.packageName != afterSnapshot.packageName) {
            "App changed: ${beforeSnapshot.packageName.substringAfterLast('.')} -> ${afterSnapshot.packageName.substringAfterLast('.')}"
        } else {
            "Same app: ${afterSnapshot.packageName.substringAfterLast('.')}"
        }
        val newUiDiff = if (newlyAppearedLabels.isNotEmpty()) {
            " | New UI: [${newlyAppearedLabels.joinToString(", ") { it.take(26) }}]"
        } else {
            " | New UI: none"
        }
        val loadingWarning = if (afterStillLoading) " | ⏳ STILL LOADING — consider wait_and_watch!" else ""
        val typeWarning = if (decision.action == AgentActionType.TYPE && !typedTextVisibleOnScreen) {
            " | ⚠️ TYPED TEXT '${typedTextToVerify.take(20)}' NOT VISIBLE IN FIELD!"
        } else {
            ""
        }

        session.lastStepConfirmedSuccess = isConfirmed
        if (isConfirmed) {
            session.errorOrStuckStrikeCount = 0
            session.lastStepVerificationSummary =
                "Step $stepNum [${decision.action}] MECH_CHANGED ✓ ($pkgDiff$newUiDiff$loadingWarning$typeWarning | Raw: $executionOutcome). Verify on LIVE_SCREEN_UI if this matches expected milestone before proceeding!"
            session.actionHistory.add("Verify Step $stepNum: CHANGED ✓ ($pkgDiff)")
        } else {
            session.errorOrStuckStrikeCount++
            if (executionReportedFailure || session.sameTargetClickRepeatCount >= 2) {
                if (!session.lastClickedElementLabel.isNullOrBlank()) {
                    session.failedElementsBlacklist.add("'${session.lastClickedElementLabel}' in ${session.lastClickedPackage}")
                }
                if (session.lastClickedElementId != null) {
                    session.failedElementsBlacklist.add("#${session.lastClickedElementId} in ${session.lastClickedPackage}")
                }
            }
            session.lastStepVerificationSummary =
                "Step $stepNum [${decision.action}] NO EFFECT / UNCONFIRMED ✗ ($pkgDiff$newUiDiff$loadingWarning$typeWarning | Raw: $executionOutcome). Verify on LIVE_SCREEN_UI whether it needs wait_and_watch or a different control!"
            session.actionHistory.add("Verify Step $stepNum: UNCONFIRMED ✗ -> Re-verify")
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "⚠️ Verification Check: स्टेप $stepNum (${decision.action}) का स्क्रीन पर असर कन्फर्म नहीं हुआ — AI दुबारा चेक करके सही कदम उठाएगा।",
                actionBadge = "RETRY CHECK ↻"
            )
        }
    }

    private suspend fun completeTaskWithSummary(
        session: AgentLoopSessionState,
        snapshot: ScreenUiSnapshot,
        decision: AgentActionDecision
    ) {
        val defaultCompleteSuggestions = SuperAvonAiClient.buildDefaultNextTaskSuggestions(
            goal = session.activeUserCommand,
            currentPackage = snapshot.packageName,
            remainingMilestones = emptyList(),
            searchKeywords = session.plannedSearchKeywords
        )
        val nextSuggestions = (decision.suggestedNextTasks.filter { it.isNotBlank() } + defaultCompleteSuggestions)
            .distinct()
            .take(3)
        val doneHindi = buildCompletionAnnouncementHindi(
            rawSpokenHindi = decision.spokenHindi,
            thought = decision.thought,
            activeGoal = session.activeUserCommand
        )
        val finalChecklist = formatChecklistProgressSummary(session)
        val (_, totalDoneSteps) = currentStepProgress(session)

        // 1. AUTO-PAUSE IMMEDIATELY ON VERIFIED COMPLETION (never leaves agent running or silent!)
        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.PAUSED,
                isTaskCompletedPaused = true,
                liveStatusLine = "✅ पूरा होकर ऑटो-पॉज़ ⏸️ • $doneHindi",
                activeActionBadge = "DONE • PAUSED ⏸️",
                isListeningVoice = false,
                pendingUpfrontInputs = null
            )
        }

        // 2. Show Auto-Paused + Completed state on HUD and Live Notification with next task suggestions
        updateLiveNotificationAndHud(
            title = "✅ TapMind • Task Complete (Paused ⏸️)",
            body = doneHindi,
            badge = "DONE • PAUSED ⏸️",
            isPaused = true,
            isRunning = false,
            isListeningMic = false,
            suggestedNextTasks = nextSuggestions,
            showHud = true
        )

        // 2b. Fire a dedicated high-priority OS alert notification so Android pops up a visible "Task Completed!" banner
        postTaskCompletedAlertNotification(
            goal = session.activeUserCommand,
            summaryHindi = doneHindi
        )

        val summaryText = buildString {
            append("✅ Task Complete & Auto-Paused ⏸️ (Step $totalDoneSteps/$totalDoneSteps)\n🔊 $doneHindi")
            if (finalChecklist.isNotBlank()) {
                append("\n📋 Completed Checklist:\n$finalChecklist")
            }
            if (session.workingMemoryNotes.isNotEmpty()) {
                append("\n🧠 Key Findings: ${session.workingMemoryNotes.joinToString(" | ")}")
            }
        }

        chatRepository.addSystemMessage(
            text = summaryText,
            badge = "DONE • PAUSED ⏸️",
            suggestedTasks = nextSuggestions
        )

        chatRepository.markActiveSessionTaskCompleted()
        chatRepository.resetTaskExecutionMemory()

        // Keep persistent Task Mode Gemini Live WebSocket OPEN across finished tasks until explicit Disconnect!
        session.liveVideoStreamJob?.cancel()
        closePipeIfEphemeral(session.livePipe)
        activeLoopSession = null
        releaseLongTaskWakeLock()

        // 3. ALWAYS SPEAK COMPLETION ANNOUNCEMENT ALOUD (strictly on Bluetooth Band) & WAIT BEFORE RESUMING WAKE WORD!
        voiceController.speakDevanagariAndWait(doneHindi, flushQueue = true)

        if (AgentRuntimeState.state.value.activationMode == BandActivationMode.WAKE_WORD) {
            voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 900L)
        }
    }

    private suspend fun decideNextActionWithResilientRetry(
        goal: String,
        planSteps: List<String>,
        currentStepNumber: Int,
        currentPackage: String,
        screenElementsFormatted: String,
        persistedMemoryContext: String,
        alreadySearchedQuery: String,
        failedElementsBlacklist: Set<String>,
        actionHistory: List<String>,
        loopWarningAlert: String = "",
        isPlayStoreInstalled: Boolean = true,
        unavailableAppsBlacklist: Set<String> = emptySet(),
        lastStepVerificationSummary: String = "",
        lastStepConfirmedSuccess: Boolean = true,
        fullPageSliceScreenshots: List<Pair<String, Bitmap>> = emptyList(),
        milestones: List<String> = emptyList(),
        completedMilestones: Set<Int> = emptySet(),
        plannedSearchKeywords: String = "",
        expectedEndScreen: String = "",
        installedAppsSummary: String = "",
        requestedDeepAppXRay: String = "",
        liveNotificationsAndOtpSummary: String = "",
        savedUserFieldsSummary: String = "",
        workingMemoryNotes: List<String> = emptyList(),
        alreadySpokenHindiHistory: List<String> = emptyList()
    ): AgentActionDecision {
        var attempt = 1
        val maxAttempts = 4
        while (attempt <= maxAttempts) {
            try {
                return SuperAvonAiClient.decideNextAction(
                    goal = goal,
                    planSteps = planSteps,
                    currentStepNumber = currentStepNumber,
                    currentPackage = currentPackage,
                    screenElementsFormatted = screenElementsFormatted,
                    persistedMemoryContext = persistedMemoryContext,
                    alreadySearchedQuery = alreadySearchedQuery,
                    failedElementsBlacklist = failedElementsBlacklist,
                    actionHistory = actionHistory,
                    loopWarningAlert = loopWarningAlert,
                    isPlayStoreInstalled = isPlayStoreInstalled,
                    unavailableAppsBlacklist = unavailableAppsBlacklist,
                    lastStepVerificationSummary = lastStepVerificationSummary,
                    lastStepConfirmedSuccess = lastStepConfirmedSuccess,
                    fullPageSliceScreenshots = fullPageSliceScreenshots,
                    milestones = milestones,
                    completedMilestones = completedMilestones,
                    plannedSearchKeywords = plannedSearchKeywords,
                    expectedEndScreen = expectedEndScreen,
                    installedAppsSummary = installedAppsSummary,
                    requestedDeepAppXRay = requestedDeepAppXRay,
                    liveNotificationsAndOtpSummary = liveNotificationsAndOtpSummary,
                    savedUserFieldsSummary = savedUserFieldsSummary,
                    workingMemoryNotes = workingMemoryNotes,
                    alreadySpokenHindiHistory = alreadySpokenHindiHistory
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (t is OutOfMemoryError) {
                    System.gc()
                }
                Log.w(TAG, "Transient AI call glitch on step $currentStepNumber (attempt $attempt/$maxAttempts): ${t.message}")
                if (attempt == maxAttempts) {
                    return AgentActionDecision(
                        screenAnalysis = "नेटवर्क कनेक्शन री-कनेक्ट हो रहा है, टास्क जारी रख रहा हूँ।",
                        createdSingleStep = "स्क्रीन को दोबारा एनालाइज कर रहा हूँ",
                        thought = "Transient network hiccup — auto-recovering",
                        spokenHindi = "",
                        action = AgentActionType.WAIT,
                        modelUsed = "auto-recovery"
                    )
                }
                delay(1200L * attempt)
                attempt++
            }
        }
        return AgentActionDecision(
            screenAnalysis = "स्क्रीन री-चेक कर रहा हूँ",
            createdSingleStep = "टास्क लगातार जारी है",
            thought = "Continuing task",
            spokenHindi = "",
            action = AgentActionType.WAIT
        )
    }

    private suspend fun askUserPermissionForRiskyStep(
        liveA11y: TapMindAccessibilityService,
        warningSummary: String,
        spokenQuestionHindi: String,
        stepNum: Int,
        actionHistory: MutableList<String>,
        scrollOnDecline: Boolean = true
    ): Boolean {
        val choiceDeferred = CompletableDeferred<Boolean>()

        chatRepository.addSystemMessage(
            text = "🛡️ Permission Requested:\n$warningSummary\n🔊 $spokenQuestionHindi",
            badge = "PERMISSION? 🛡️",
            suggestedTasks = listOf(
                "हाँ, परमिशन है",
                "नहीं, इसे छोड़ दो"
            )
        )

        updateLiveNotificationAndHud(
            title = "TapMind • परमिशन चाहिए",
            body = spokenQuestionHindi,
            badge = "ALLOW? 🛡️",
            isPaused = false,
            isRunning = true,
            alternativeLabel = "✓ हाँ, परमिशन है",
            onAcceptAlternative = {
                if (!choiceDeferred.isCompleted) choiceDeferred.complete(true)
            },
            onRefuseAndRetrySame = {
                if (!choiceDeferred.isCompleted) choiceDeferred.complete(false)
            }
        )

        voiceController.speakDevanagariAndWait(spokenQuestionHindi)

        if (!choiceDeferred.isCompleted && PermissionUtils.isMicrophonePermissionGranted(applicationContext)) {
            val spokenReply = voiceController.listenForUserVoiceReply(timeoutMs = 9500L)
            if (!spokenReply.isNullOrBlank() && !choiceDeferred.isCompleted) {
                chatRepository.addUserMessage("🎙️ $spokenReply")
                val eval = SuperAvonAiClient.interpretUserVoiceReplyWithAi(
                    questionAsked = spokenQuestionHindi,
                    userSpokenReply = spokenReply,
                    currentTaskGoal = warningSummary
                )
                when (eval.intent) {
                    UserVoiceReplyIntent.CLOSE_AGENT -> {
                        if (SuperAvonAiClient.isExplicitSelfCloseTapMindCommand(spokenReply)) {
                            val closeHindi = eval.spokenHindiResponse.ifBlank { "ठीक है, मैं बंद हो रहा हूँ।" }
                            voiceController.speakDevanagariAndWait(closeHindi)
                            executeEmergencyHardKill()
                            return false
                        } else {
                            // Do NOT close TapMind on ambiguous speech during permission check — just decline this risky step safely
                            return false
                        }
                    }
                    UserVoiceReplyIntent.PAUSE_AGENT -> {
                        val pauseHindi = eval.spokenHindiResponse.ifBlank { "आपके कहने पर पॉज़ हो गया हूँ।" }
                        pauseExecution(
                            reason = pauseHindi,
                            speakAloud = true
                        )
                        return false
                    }
                    UserVoiceReplyIntent.DECLINE_STEP -> {
                        choiceDeferred.complete(false)
                    }
                    UserVoiceReplyIntent.APPROVE,
                    UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION -> {
                        choiceDeferred.complete(true)
                    }
                }
            }
        }

        val approved = if (choiceDeferred.isCompleted) {
            choiceDeferred.await()
        } else {
            false
        }

        return if (approved) {
            val okHindi = "ठीक है, आपकी परमिशन मिल गई है।"
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "User granted permission: $warningSummary\n🔊 $okHindi",
                actionBadge = "PERMITTED ✓"
            )
            voiceController.speakDevanagariNonBlocking(okHindi)
            true
        } else {
            val skipHindi = "ठीक है, मैं इस स्टेप को छोड़ रहा हूँ।"
            chatRepository.addStepMessage(
                stepNumber = stepNum,
                thought = "Skipped permission-gated step ($warningSummary)\n🔊 $skipHindi",
                actionBadge = "SKIPPED ↻"
            )
            voiceController.speakDevanagariNonBlocking(skipHindi)
            if (scrollOnDecline) {
                liveA11y.performScrollGesture("DOWN")
            }
            actionHistory.add("Step $stepNum [PERMISSION_DECLINED]: Skipped '$warningSummary'")
            false
        }
    }

    private suspend fun executeDecisionOnDevice(
        session: AgentLoopSessionState,
        a11y: TapMindAccessibilityService,
        decision: AgentActionDecision,
        forcePhysicalTouch: Boolean = false
    ): String {
        return when (decision.action) {
            AgentActionType.OPEN_APP -> {
                val targetApp = (decision.appNameOrPackage ?: decision.text ?: "").trim()
                if (targetApp.isBlank()) {
                    "Failed: No appName provided for OPEN_APP"
                } else {
                    val currentPkg = a11y.getCurrentForegroundPackage()
                    if (AppLauncherHelper.isTargetAppAlreadyOpen(currentPkg, targetApp)) {
                        "Already inside $targetApp (skipped restart)"
                    } else {
                        val ok = AppLauncherHelper.launchAppByNameOrPackage(applicationContext, targetApp)
                        delay(80L)
                        if (ok) {
                            "Launched $targetApp"
                        } else {
                            "Could not find installed app '$targetApp'"
                        }
                    }
                }
            }
            AgentActionType.OPEN_ACTIVITY -> {
                val outcome = AppLauncherHelper.launchDirectActivityOrIntent(
                    context = applicationContext,
                    appNameOrPackage = decision.appNameOrPackage,
                    activityName = decision.activityName,
                    intentAction = decision.intentAction,
                    queryOrText = decision.text,
                    dataUri = decision.url
                )
                delay(80L)
                outcome
            }
            AgentActionType.OPEN_URL -> {
                val urlOrQuery = decision.url ?: decision.text ?: ""
                val ok = AppLauncherHelper.openUrlOrSearchInBrowser(
                    context = applicationContext,
                    rawUrlOrQuery = urlOrQuery,
                    preferChrome = true,
                    preferYouTube = false
                )
                if (ok) "Opened URL/Search '$urlOrQuery'" else "Failed to open URL '$urlOrQuery'"
            }
            AgentActionType.CLICK -> {
                val id = decision.elementId
                if (id != null) {
                    val ok = a11y.clickElementExact(id, forcePhysicalTouch = true)
                    if (ok) {
                        "Physical-touch clicked element #$id"
                    } else if (decision.x != null && decision.y != null) {
                        val (px, py) = resolveScreenTapPixels(decision.x, decision.y)
                        val tapOk = a11y.dispatchTapGesture(px, py)
                        if (tapOk) {
                            "Fallback physical tap @(${px.toInt()}, ${py.toInt()}) after #$id miss"
                        } else {
                            "Failed element #$id click and coordinate tap"
                        }
                    } else {
                        "Failed element #$id click"
                    }
                } else if (decision.x != null && decision.y != null) {
                    val (px, py) = resolveScreenTapPixels(decision.x, decision.y)
                    val ok = a11y.dispatchTapGesture(px, py)
                    if (ok) "Tapped @(${px.toInt()}, ${py.toInt()})" else "Failed tap gesture"
                } else {
                    "Failed: No elementId provided for CLICK"
                }
            }
            AgentActionType.LONG_CLICK -> {
                val id = decision.elementId
                if (id != null) {
                    val ok = a11y.longClickElementExact(id)
                    if (ok) "Long-clicked element #$id" else "Failed long-click on #$id"
                } else {
                    "Failed: No elementId provided for LONG_CLICK"
                }
            }
            AgentActionType.TYPE -> {
                val query = decision.text.orEmpty()
                val ok = a11y.typeTextExact(
                    elementId = decision.elementId,
                    textToType = query,
                    pressEnter = decision.pressEnter
                )
                if (ok) "Typed '$query' (enter=${decision.pressEnter})" else "Failed to type '$query'"
            }
            AgentActionType.SCROLL -> {
                val dir = decision.direction ?: "DOWN"
                val ok = a11y.performScrollGesture(
                    direction = dir,
                    scrollSteps = 1,
                    scrollPixels = decision.scrollPixels
                )
                if (ok) {
                    "Scrolled $dir (1 overlapping viewport — inspecting new screen)"
                } else {
                    "Failed scroll $dir"
                }
            }
            AgentActionType.TAP_XY -> {
                val (px, py) = resolveScreenTapPixels(decision.x, decision.y)
                val ok = a11y.dispatchTapGesture(px, py)
                if (ok) "Tapped @(${px.toInt()}, ${py.toInt()})" else "Failed tap @(${px.toInt()}, ${py.toInt()})"
            }
            AgentActionType.PEEK_NOTIFICATIONS -> {
                val extracted = a11y.peekNotificationShadeAndExtractData()
                if (extracted.isNotBlank()) {
                    session.workingMemoryNotes.add("Notification/OTP Data: $extracted")
                }
                "Peeked notifications: $extracted"
            }
            AgentActionType.INSPECT_APP -> {
                val targetApp = (decision.appNameOrPackage ?: decision.text ?: "").trim()
                if (targetApp.isNotBlank()) {
                    val xRay = AppLauncherHelper.getDeepAppXRayInfo(applicationContext, listOf(targetApp))
                    session.requestedDeepAppXRayMap[targetApp.lowercase()] = xRay
                    session.workingMemoryNotes.add("Inspected App X-Ray for '$targetApp'")
                    "Loaded Deep App X-Ray for '$targetApp'"
                } else {
                    "Failed: No appName provided for INSPECT_APP"
                }
            }
            AgentActionType.BACK -> {
                a11y.performNavigateBack()
                "Pressed Back"
            }
            AgentActionType.HOME -> {
                a11y.performNavigateHome()
                "Pressed Home"
            }
            AgentActionType.WAIT -> {
                val requestedSecs = decision.waitSeconds ?: 0
                if (requestedSecs > 0) {
                    executeDynamicSmartWait(
                        session = session,
                        a11y = a11y,
                        waitSeconds = requestedSecs.coerceIn(1, 600),
                        waitUntilText = decision.waitUntilText,
                        reasonHindi = decision.spokenHindi.ifBlank { decision.thought }
                    )
                } else {
                    a11y.awaitUiEventOrChangeFast(500L)
                    "Waited briefly for UI"
                }
            }
            AgentActionType.ASK_USER,
            AgentActionType.PAUSE_FOR_USER,
            AgentActionType.PROPOSE_ERROR_SOLUTION,
            AgentActionType.ASK_RISKY_STEP_PERMISSION,
            AgentActionType.DONE -> "Handled"
        }
    }

    /**
     * Zero-Wrong-Touch Live Target Guard for single actions:
     * Before executing CLICK / LONG_CLICK / TYPE, verifies that `#elementId` on the LIVE screen
     * STILL matches `targetLabel` or `targetViewIdName`. If the UI shifted due to an ad or animation,
     * locks onto the real button's updated `#id` or returns `null` (so AI never taps the wrong button!).
     */
    private suspend fun resolveSingleActionTargetForZeroWrongTouch(
        a11y: TapMindAccessibilityService,
        decision: AgentActionDecision
    ): AgentActionDecision? {
        val isElementAction = decision.action == AgentActionType.CLICK ||
            decision.action == AgentActionType.LONG_CLICK ||
            decision.action == AgentActionType.TYPE
        if (!isElementAction) return decision
        if (decision.targetLabel.isNullOrBlank() && decision.targetViewIdName.isNullOrBlank()) {
            return decision
        }
        val matchedNode = a11y.findOrScrollToSubAgentTarget(
            targetElementId = decision.elementId,
            targetViewIdName = decision.targetViewIdName,
            targetLabel = decision.targetLabel,
            expectedScreenMarker = null,
            requireEditable = (decision.action == AgentActionType.TYPE),
            allowSameScreenIdMatch = true
        )
        return when {
            matchedNode != null -> decision.copy(elementId = matchedNode.id)
            decision.action == AgentActionType.CLICK && decision.x != null && decision.y != null -> {
                decision.copy(action = AgentActionType.TAP_XY)
            }
            else -> null
        }
    }

    /**
     * Scales normalized `0..1000` coordinates from AI Vision/Tool calls cleanly to physical display pixels,
     * while preserving raw pixel values if an integer exceeds 1000.
     */
    private fun resolveScreenTapPixels(rawX: Int?, rawY: Int?): Pair<Float, Float> {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1)
        val h = dm.heightPixels.coerceAtLeast(1)
        val xVal = rawX ?: 500
        val yVal = rawY ?: 500
        val px = if (xVal in 0..1000 && yVal in 0..1000) {
            (xVal / 1000f) * w
        } else {
            xVal.toFloat()
        }
        val py = if (xVal in 0..1000 && yVal in 0..1000) {
            (yVal / 1000f) * h
        } else {
            yVal.toFloat()
        }
        return px.coerceIn(2f, (w - 2).toFloat()) to py.coerceIn(2f, (h - 2).toFloat())
    }

    /**
     * Dynamic AI-Controlled Smart Wait (1 second up to 10 minutes / 600s):
     * - Makes ZERO extra AI calls while waiting (saves tokens, avoids rate limits, keeps Live WebSocket/Groq Pipe open!).
     * - Displays a live 1-second countdown on Top HUD & Notification so the user sees exact remaining wait time.
     * - Passively watches the live accessibility screen locally every 1s: the moment any `waitUntilText`
     *   keyword appears (e.g., "Open", "Installed", "Done"), IMMEDIATELY auto-wakes the AI early!
     * - Respects manual Pause/Stop cleanly at any second without breaking the live pipe.
     */
    private suspend fun executeDynamicSmartWait(
        session: AgentLoopSessionState,
        a11y: TapMindAccessibilityService,
        waitSeconds: Int,
        waitUntilText: String?,
        reasonHindi: String
    ): String {
        val watchTerms = waitUntilText
            .orEmpty()
            .split(",", "|", ";")
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 }

        val startMs = System.currentTimeMillis()
        val totalMs = waitSeconds * 1000L
        var lastShownSec = -1

        while (serviceScope.isActive) {
            val statusNow = AgentRuntimeState.state.value.status
            if (statusNow == AgentRunStatus.IDLE) {
                return "Smart Wait stopped by user"
            }
            if (statusNow == AgentRunStatus.PAUSED) {
                delay(250L)
                continue
            }

            val elapsedMs = System.currentTimeMillis() - startMs
            val remainingSec = ((totalMs - elapsedMs + 999L) / 1000L).toInt().coerceAtLeast(0)
            if (remainingSec != lastShownSec) {
                lastShownSec = remainingSec
                val watchSuffix = if (watchTerms.isNotEmpty()) " • Watching: ${watchTerms.joinToString("/")}" else ""
                val countdownLine = "⏳ ${remainingSec}s • $reasonHindi$watchSuffix"
                val (curStep, totSteps) = currentStepProgress(session)
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = countdownLine,
                        activeActionBadge = "WAIT ${remainingSec}s ⏳"
                    )
                }
                updateLiveNotificationAndHud(
                    title = "TapMind • Smart Wait (${remainingSec}s left)",
                    body = reasonHindi,
                    badge = "WAIT ${remainingSec}s ⏳",
                    isPaused = false,
                    isRunning = true,
                    progressCurrent = curStep,
                    progressTotal = totSteps
                )
            }

            if (elapsedMs >= totalMs) {
                break
            }

            // Instant Auto-Wake on Incoming OTP / Important Notification (0ms delay when OTP arrives in notification bar!)
            val freshNotif = a11y.getNewestNotificationSince(startMs)
            if (freshNotif != null) {
                val hasOtp = freshNotif.extractedOtpCodes.isNotEmpty()
                val notifLower = freshNotif.content.lowercase()
                val notifMatchedWatch = watchTerms.any { term -> notifLower.contains(term) }
                if (hasOtp || notifMatchedWatch) {
                    val actualSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
                    val otpInfo = if (hasOtp) "AUTO-FETCHED OTP=${freshNotif.extractedOtpCodes.joinToString(", ")} " else ""
                    Log.i(TAG, "Smart Wait auto-woke EARLY after ${actualSec}s on incoming notification/OTP: $otpInfo${freshNotif.content.take(100)}")
                    return "Smart Wait auto-woke EARLY after ${actualSec}s on LIVE NOTIFICATION! ${otpInfo}From [${freshNotif.packageName.substringAfterLast('.')}]: ${freshNotif.content}"
                }
            }

            // Passive local screen check (0 AI calls, keeps Live Pipe & memory 100% intact!)
            if (watchTerms.isNotEmpty() && elapsedMs >= 1000L) {
                val liveSnap = a11y.captureScreenSnapshot()
                val screenTextLower = liveSnap.elements.joinToString(" ") { it.label.lowercase() }
                val matchedTerm = watchTerms.firstOrNull { term -> screenTextLower.contains(term) }
                if (matchedTerm != null) {
                    val actualSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
                    Log.i(TAG, "Smart Wait auto-woke EARLY after ${actualSec}s on matched text '$matchedTerm'")
                    return "Smart Wait auto-woke EARLY after ${actualSec}s: '$matchedTerm' appeared on screen! Live pipe stayed active."
                }
            }

            delay(450L.coerceAtMost((totalMs - elapsedMs).coerceAtLeast(150L)))
        }

        val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
        return "Smart Wait completed (${elapsedSec}s/${waitSeconds}s) — Live pipe & full memory stayed active; ready for next step!"
    }

    private fun pauseExecution(
        reason: String,
        speakAloud: Boolean = false,
        customSuggestions: List<String> = emptyList()
    ) {
        val session = activeLoopSession
        val activeGoal = session?.activeUserCommand?.takeIf { it.isNotBlank() }
            ?: AgentRuntimeState.state.value.activeGoal
        val activePkg = TapMindAccessibilityService.instance.value?.getCurrentForegroundPackage().orEmpty()
        val remainingMilestones = session?.let { s ->
            s.milestones.filterIndexed { idx, _ -> idx !in s.completedMilestones }
        }.orEmpty()
        val searchKeywords = session?.plannedSearchKeywords.orEmpty()

        val fallbackTaskSuggestions = SuperAvonAiClient.buildDefaultNextTaskSuggestions(
            goal = activeGoal,
            currentPackage = activePkg,
            remainingMilestones = remainingMilestones,
            searchKeywords = searchKeywords
        )
        val initialPauseSuggestions = (customSuggestions.filter { it.isNotBlank() } + fallbackTaskSuggestions)
            .distinct()
            .take(3)

        AgentRuntimeState.update {
            it.copy(
                status = AgentRunStatus.PAUSED,
                liveStatusLine = reason,
                activeActionBadge = "PAUSED ⏸️"
            )
        }
        val pauseStepSuffix = session?.let {
            val (cur, tot) = currentStepProgress(it)
            " • Step $cur/$tot"
        }.orEmpty()

        // Immediately show Notification & HUD pause bar with instant task suggestions
        updateLiveNotificationAndHud(
            title = "TapMind • Paused$pauseStepSuffix ⏸️ (टास्क सुझाव नीचे देखें)",
            body = reason,
            badge = if (pauseStepSuffix.isNotBlank()) "PAUSED$pauseStepSuffix" else "PAUSED ⏸️",
            isPaused = true,
            isRunning = false,
            suggestedNextTasks = initialPauseSuggestions,
            showHud = true
        )

        serviceScope.launch {
            val dynamicAiSuggestions = if (customSuggestions.isEmpty() && activeGoal.isNotBlank()) {
                com.example.ai.TapMindLiveGoogleSearchEngine.generateDynamicPauseSuggestions(
                    goal = activeGoal,
                    currentPackage = activePkg,
                    remainingMilestones = remainingMilestones,
                    pauseReason = reason
                )
            } else {
                emptyList()
            }
            val finalPauseSuggestions = (customSuggestions.filter { it.isNotBlank() } + dynamicAiSuggestions + fallbackTaskSuggestions)
                .distinct()
                .take(3)

            chatRepository.addSystemMessage(
                text = buildString {
                    append("⏸️ Paused: $reason")
                    if (finalPauseSuggestions.isNotEmpty()) {
                        append("\n💡 इस टास्क से जुड़े AI सुझाव (Notification Bar में भी उपलब्ध): ")
                        append(finalPauseSuggestions.joinToString(" • "))
                    }
                },
                badge = "PAUSED ⏸️",
                suggestedTasks = finalPauseSuggestions
            )
            // Refresh Notification & HUD with the freshly generated AI task-related suggestions if still paused
            if (AgentRuntimeState.state.value.status == AgentRunStatus.PAUSED &&
                dynamicAiSuggestions.isNotEmpty()
            ) {
                updateLiveNotificationAndHud(
                    title = "TapMind • Paused$pauseStepSuffix ⏸️ (टास्क सुझाव नीचे देखें)",
                    body = reason,
                    badge = if (pauseStepSuffix.isNotBlank()) "PAUSED$pauseStepSuffix" else "PAUSED ⏸️",
                    isPaused = true,
                    isRunning = false,
                    suggestedNextTasks = finalPauseSuggestions,
                    showHud = true
                )
            }
            if (speakAloud && reason.isNotBlank()) {
                voiceController.speakDevanagariNonBlocking(reason)
            }
        }
        voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 1200L)
    }

    private fun resumeExecution() {
        val current = AgentRuntimeState.state.value
        if (current.status == AgentRunStatus.PAUSED) {
            // If paused because the previous task completed and auto-paused, Resume starts a fresh voice/command prompt!
            if (current.isTaskCompletedPaused || activeLoopSession == null) {
                AgentRuntimeState.resetToIdle("Ready for next command")
                triggerAssistantWakeupPopupAndListen()
                return
            }
            AgentRuntimeState.update {
                it.copy(
                    status = AgentRunStatus.RUNNING,
                    liveStatusLine = "Resumed execution for: ${it.activeGoal}",
                    activeActionBadge = "RESUMED ▶",
                    isTaskCompletedPaused = false
                )
            }
            serviceScope.launch {
                chatRepository.addSystemMessage("Resumed execution from live checkpoint.", badge = "RESUMED ▶")
            }
            updateLiveNotificationAndHud(
                title = "TapMind • Resumed ▶",
                body = "Continuing task: ${current.activeGoal}",
                badge = "RESUMED ▶",
                isPaused = false,
                isRunning = true
            )
        }
    }

    private fun stopExecution(reason: String) {
        isHardKilledByUser = true
        val prevSession = activeLoopSession
        val prevPipe = prevSession?.livePipe
        prevSession?.liveVideoStreamJob?.cancel()
        pendingUpfrontFieldsDeferred?.cancel()
        pendingUpfrontFieldsDeferred = null
        executionJob?.cancel()
        executionJob = null
        activeLoopSession = null
        lastPostedNotificationKey = ""
        releaseLongTaskWakeLock()
        val stopHindi = "मैंने टास्क बंद कर दिया है।"

        AgentRuntimeState.resetToIdle(reason)
        runCatching {
            TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
        }
        runCatching {
            notificationManager.cancel(NOTIFICATION_ID)
            stopForeground(STOP_FOREGROUND_REMOVE)
        }

        serviceScope.launch(Dispatchers.IO) {
            closePipeIfEphemeral(prevPipe)
            runCatching {
                chatRepository.addSystemMessage(
                    text = "$reason\n🔊 $stopHindi",
                    badge = "STOPPED ✖"
                )
            }
            voiceController.speakDevanagariNonBlocking(stopHindi)
        }
        voiceController.resumeHeyMindWakeWordIfEnabled(delayMs = 1000L)
    }

    private fun promoteToForeground(
        title: String,
        body: String,
        badge: String,
        isPaused: Boolean,
        isRunning: Boolean,
        showHud: Boolean = false,
        includeMicrophone: Boolean = false
    ) {
        lastPostedNotificationKey = ""
        val notification = buildInteractiveNotification(
            title = title,
            body = body,
            isPaused = isPaused,
            isRunning = isRunning
        )
        if (showHud) {
            val a11y = TapMindAccessibilityService.instance.value
            if (a11y != null) {
                serviceFallbackHudOverlay.hide()
                a11y.showTopHudBar(
                    badge = badge,
                    statusText = body,
                    isPaused = isPaused,
                    isListeningMic = false
                )
            } else if (PermissionUtils.isOverlayPermissionGranted(applicationContext)) {
                serviceFallbackHudOverlay.showOrUpdate(
                    badge = badge,
                    statusText = body,
                    isPaused = isPaused,
                    isListeningMic = false
                )
            }
        }
        val micGranted = includeMicrophone && PermissionUtils.isMicrophonePermissionGranted(applicationContext)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                if (micGranted) {
                    runCatching {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        )
                    }.onFailure {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        )
                    }
                } else {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { e ->
            Log.w(TAG, "Foreground promotion fallback to notify: ${e.message}")
            runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
        }
    }

    private fun updateLiveNotificationAndHud(
        title: String,
        body: String,
        badge: String = "LIVE",
        isPaused: Boolean,
        isRunning: Boolean,
        isListeningMic: Boolean = false,
        suggestedNextTasks: List<String> = emptyList(),
        alternativeLabel: String? = null,
        onAcceptAlternative: (() -> Unit)? = null,
        onRefuseAndRetrySame: (() -> Unit)? = null,
        showHud: Boolean = true,
        progressCurrent: Int = 0,
        progressTotal: Int = 0
    ) {
        // Hard guard: if user explicitly tapped ✖ Close / Stop, NEVER let any trailing coroutine resurrect HUD or notification!
        if (isHardKilledByUser) {
            return
        }
        // Guard against stale in-flight coroutines overwriting user's PAUSE or CLOSE!
        val currentRuntimeStatus = AgentRuntimeState.state.value.status
        if (isRunning && !isPaused &&
            (currentRuntimeStatus == AgentRunStatus.PAUSED || currentRuntimeStatus == AgentRunStatus.IDLE)
        ) {
            return
        }

        val renderKey = "$title|$body|$isPaused|$isRunning|$progressCurrent/$progressTotal|${suggestedNextTasks.joinToString(",")}"
        if (renderKey != lastPostedNotificationKey) {
            lastPostedNotificationKey = renderKey
            val notification = buildInteractiveNotification(
                title = title,
                body = body,
                isPaused = isPaused,
                isRunning = isRunning,
                suggestedNextTasks = suggestedNextTasks,
                progressCurrent = progressCurrent,
                progressTotal = progressTotal
            )
            runCatching {
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
        }
        val a11y = TapMindAccessibilityService.instance.value
        if (showHud) {
            if (a11y != null) {
                serviceFallbackHudOverlay.hide()
                a11y.showTopHudBar(
                    badge = badge,
                    statusText = body,
                    isPaused = isPaused,
                    isListeningMic = isListeningMic,
                    suggestedNextTasks = suggestedNextTasks,
                    alternativeProposalLabel = alternativeLabel,
                    onAcceptAlternative = onAcceptAlternative,
                    onRefuseAndRetrySame = onRefuseAndRetrySame
                )
            } else if (PermissionUtils.isOverlayPermissionGranted(applicationContext)) {
                serviceFallbackHudOverlay.showOrUpdate(
                    badge = badge,
                    statusText = body,
                    isPaused = isPaused,
                    isListeningMic = isListeningMic,
                    suggestedNextTasks = suggestedNextTasks,
                    alternativeProposalLabel = alternativeLabel,
                    onAcceptAlternative = onAcceptAlternative,
                    onRefuseAndRetrySame = onRefuseAndRetrySame
                )
            }
        } else {
            a11y?.hideTopHudBar()
            serviceFallbackHudOverlay.hide()
        }
    }

    private fun buildDirectServicePendingIntent(
        reqCode: Int,
        actionName: String,
        extraCommand: String? = null,
        useForegroundService: Boolean = false
    ): PendingIntent {
        val intent = Intent(this, TapMindAgentService::class.java).apply {
            action = actionName
            if (!extraCommand.isNullOrBlank()) {
                putExtra(EXTRA_COMMAND, extraCommand)
            }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (useForegroundService && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, reqCode, intent, flags)
        } else {
            PendingIntent.getService(this, reqCode, intent, flags)
        }
    }

    private fun buildInteractiveNotification(
        title: String,
        body: String,
        isPaused: Boolean,
        isRunning: Boolean,
        suggestedNextTasks: List<String> = emptyList(),
        progressCurrent: Int = 0,
        progressTotal: Int = 0
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val showSuggestionsNow = suggestedNextTasks.isNotEmpty() && (isPaused || !isRunning)

        val remoteInputBuilder = RemoteInput.Builder(KEY_NOTIFICATION_REPLY)
            .setLabel(
                if (showSuggestionsNow) {
                    "सुझाव चुनें या आगे का निर्देश लिखें..."
                } else {
                    getString(R.string.action_reply_hint)
                }
            )
        if (suggestedNextTasks.isNotEmpty()) {
            remoteInputBuilder.setChoices(suggestedNextTasks.take(3).map { it as CharSequence }.toTypedArray())
        }
        val remoteInput = remoteInputBuilder.build()

        // Route ALL OS Notification buttons via NotificationActionReceiver Broadcast PendingIntents
        // so Pause, Resume, Mic, Suggestion, Reply, and ✖ Close work 100% reliably on Android 12-16!
        fun buildNotificationBroadcastPendingIntent(
            reqCode: Int,
            actionName: String,
            extraCommand: String? = null,
            mutableForRemoteInput: Boolean = false
        ): PendingIntent {
            val intent = Intent(this, NotificationActionReceiver::class.java).apply {
                action = actionName
                setPackage(packageName)
                if (!extraCommand.isNullOrBlank()) {
                    putExtra(EXTRA_COMMAND, extraCommand)
                }
            }
            val flags = if (mutableForRemoteInput && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else if (mutableForRemoteInput) {
                PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            }
            return PendingIntent.getBroadcast(this, reqCode, intent, flags)
        }

        val replyPendingIntent = buildNotificationBroadcastPendingIntent(
            reqCode = 101,
            actionName = ACTION_REPLY,
            mutableForRemoteInput = true
        )

        val replyActionLabel = when {
            showSuggestionsNow -> "💡 सुझाव/Reply"
            suggestedNextTasks.isNotEmpty() -> "💬 Reply"
            else -> getString(R.string.action_reply_label)
        }

        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            replyActionLabel,
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(true)
            .build()

        val pausePendingIntent = buildNotificationBroadcastPendingIntent(reqCode = 102, actionName = ACTION_PAUSE)
        val resumePendingIntent = buildNotificationBroadcastPendingIntent(reqCode = 103, actionName = ACTION_RESUME)
        val voiceListenPendingIntent = buildNotificationBroadcastPendingIntent(reqCode = 104, actionName = ACTION_VOICE_LISTEN)
        val closePendingIntent = buildNotificationBroadcastPendingIntent(reqCode = 105, actionName = ACTION_HARD_KILL)

        fun buildSuggestionPendingIntent(reqCode: Int, commandText: String): PendingIntent {
            return buildNotificationBroadcastPendingIntent(
                reqCode = reqCode,
                actionName = ACTION_RUN_SUGGESTION,
                extraCommand = commandText
            )
        }

        val expandedBody = if (showSuggestionsNow) {
            val formattedSuggestions = suggestedNextTasks.take(3)
                .mapIndexed { idx, item -> "${idx + 1}. $item" }
                .joinToString("\n")
            "$body\n💡 सुझाव:\n$formattedSuggestions"
        } else {
            body
        }

        val collapsedBody = if (showSuggestionsNow) {
            "$body • 💡 ${suggestedNextTasks.first()}"
        } else {
            body
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tapmind)
            .setContentTitle(title)
            .setContentText(collapsedBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expandedBody).setBigContentTitle(title))
            .setContentIntent(contentPendingIntent)
            .setOngoing(isRunning || isPaused)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)

        if (isRunning && progressTotal > 0) {
            builder.setProgress(progressTotal, progressCurrent.coerceIn(0, progressTotal), false)
        }

        // Android NotificationCompat displays STRICTLY up to 3 buttons.
        // ALWAYS include "✖ Close" in EVERY state so the user can close TapMind with 1 tap anytime!
        when {
            isPaused -> {
                builder.addAction(
                    android.R.drawable.ic_media_play,
                    "▶ ${getString(R.string.action_resume)}",
                    resumePendingIntent
                )
                builder.addAction(replyAction)
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "✖ Close",
                    closePendingIntent
                )
            }
            isRunning -> {
                builder.addAction(
                    android.R.drawable.ic_media_pause,
                    "⏸ ${getString(R.string.action_pause)}",
                    pausePendingIntent
                )
                builder.addAction(replyAction)
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "✖ Close",
                    closePendingIntent
                )
            }
            suggestedNextTasks.isNotEmpty() -> {
                val firstSug = suggestedNextTasks.first()
                builder.addAction(
                    android.R.drawable.ic_media_next,
                    "▶ ${firstSug.take(16)}",
                    buildSuggestionPendingIntent(200, firstSug)
                )
                builder.addAction(replyAction)
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "✖ Close",
                    closePendingIntent
                )
            }
            else -> {
                builder.addAction(replyAction)
                builder.addAction(
                    android.R.drawable.ic_btn_speak_now,
                    "🎙️ बोलें",
                    voiceListenPendingIntent
                )
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "✖ Close",
                    closePendingIntent
                )
            }
        }

        return builder.build()
    }

    private fun postTaskCompletedAlertNotification(goal: String, summaryHindi: String) {
        if (isHardKilledByUser) return
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            202,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cleanGoal = goal.trim()
        val bigBody = buildString {
            append(summaryHindi.ifBlank { "टास्क सफलतापूर्वक पूरा हो गया है और AI पॉज़ हो गया है।" })
            if (cleanGoal.isNotBlank()) {
                append("\n🎯 Task: $cleanGoal")
            }
        }
        val alertNotification = NotificationCompat.Builder(this, TASK_COMPLETE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tapmind)
            .setContentTitle("✅ TapMind • Task Completed!")
            .setContentText(summaryHindi.ifBlank { "टास्क सफलतापूर्वक पूरा हो गया!" })
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigBody))
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setSilent(false)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        runCatching {
            notificationManager.notify(TASK_COMPLETE_NOTIFICATION_ID, alertNotification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TapMind Live Agent & Voice Control",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Displays real-time AI agent steps with Voice Conversation, Pause, Stop, and Direct Command Reply"
                setShowBadge(true)
            }
            notificationManager.createNotificationChannel(channel)

            val completeChannel = NotificationChannel(
                TASK_COMPLETE_CHANNEL_ID,
                "TapMind Task Completed Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Instant heads-up notification whenever TapMind completes a task and pauses"
                setShowBadge(true)
                enableVibration(true)
            }
            notificationManager.createNotificationChannel(completeChannel)
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        runCatching { unregisterReceiver(userUnlockReceiver) }
        runCatching {
            bandMediaSession?.isActive = false
            bandMediaSession?.release()
            bandMediaSession = null
        }
        studyTimerJob?.cancel()
        lectureTickerJob?.cancel()
        alwaysOnLiveJob?.cancel()
        normalLiveVoiceLoopJob?.cancel()
        taskLiveVoiceLoopJob?.cancel()
        autoRouteJob?.cancel()
        normalAiJob?.cancel()
        normalLiveWsEngine.disconnectAsync()
        normalLiveWsEngine.destroy()
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { closePersistentTaskPipe() }
        }
        lectureRecorder.cancelAndCleanup()
        releaseLongTaskWakeLock()
        TapMindAccessibilityService.instance.value?.hideTopHudBar()
        serviceFallbackHudOverlay.hide()
        voiceController.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TapMindAgentService"
        const val CHANNEL_ID = "tapmind_live_agent_channel"
        const val TASK_COMPLETE_CHANNEL_ID = "tapmind_task_complete_alerts"
        const val NOTIFICATION_ID = 4041
        const val TASK_COMPLETE_NOTIFICATION_ID = 4042
        const val USE_EVENT_DRIVEN_STEP_VERIFICATION = true

        @Volatile
        private var activeInstance: TapMindAgentService? = null

        const val ACTION_START_TASK = "com.example.tapmind.ACTION_START_TASK"
        const val ACTION_START_NORMAL = "com.example.tapmind.ACTION_START_NORMAL"
        const val ACTION_AUTO_ROUTE_MESSAGE = "com.example.tapmind.ACTION_AUTO_ROUTE_MESSAGE"
        const val ACTION_CONNECT_NORMAL_LIVE_WS = "com.example.tapmind.ACTION_CONNECT_NORMAL_LIVE_WS"
        const val ACTION_DISCONNECT_NORMAL_LIVE_WS = "com.example.tapmind.ACTION_DISCONNECT_NORMAL_LIVE_WS"
        const val ACTION_CONNECT_TASK_LIVE_WS = "com.example.tapmind.ACTION_CONNECT_TASK_LIVE_WS"
        const val ACTION_DISCONNECT_TASK_LIVE_WS = "com.example.tapmind.ACTION_DISCONNECT_TASK_LIVE_WS"
        const val ACTION_NORMAL_VOICE_TURN = "com.example.tapmind.ACTION_NORMAL_VOICE_TURN"
        const val ACTION_SYNC_ACTIVATION_MODE = "com.example.tapmind.ACTION_SYNC_ACTIVATION_MODE"
        const val ACTION_START_LECTURE_REC = "com.example.tapmind.ACTION_START_LECTURE_REC"
        const val ACTION_STOP_LECTURE_REC = "com.example.tapmind.ACTION_STOP_LECTURE_REC"
        const val ACTION_SPEAK_BAND_ONLY = "com.example.tapmind.ACTION_SPEAK_BAND_ONLY"
        const val ACTION_START_TIMER = "com.example.tapmind.ACTION_START_TIMER"
        const val ACTION_CANCEL_TIMER = "com.example.tapmind.ACTION_CANCEL_TIMER"
        const val ACTION_TRIGGER_SOS = "com.example.tapmind.ACTION_TRIGGER_SOS"
        const val ACTION_OFFLINE_UTILITY = "com.example.tapmind.ACTION_OFFLINE_UTILITY"
        const val ACTION_ASSISTANT_WAKEUP = "com.example.tapmind.ACTION_ASSISTANT_WAKEUP"
        const val ACTION_PAUSE = "com.example.tapmind.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.tapmind.ACTION_RESUME"
        const val ACTION_STOP = "com.example.tapmind.ACTION_STOP"
        const val ACTION_HARD_KILL = "com.example.tapmind.ACTION_HARD_KILL"
        const val ACTION_REPLY = "com.example.tapmind.ACTION_REPLY"
        const val ACTION_RUN_SUGGESTION = "com.example.tapmind.ACTION_RUN_SUGGESTION"
        const val ACTION_VOICE_LISTEN = "com.example.tapmind.ACTION_VOICE_LISTEN"
        const val ACTION_TOGGLE_MUTE = "com.example.tapmind.ACTION_TOGGLE_MUTE"
        const val ACTION_TOGGLE_WAKE_WORD = "com.example.tapmind.ACTION_TOGGLE_WAKE_WORD"
        const val ACTION_SYNC_WAKE_WORD = "com.example.tapmind.ACTION_SYNC_WAKE_WORD"
        const val ACTION_PROVIDER_CONFIG_UPDATED = "com.example.tapmind.ACTION_PROVIDER_CONFIG_UPDATED"

        const val EXTRA_COMMAND = "extra_command"
        const val EXTRA_FROM_NOTIFICATION = "extra_from_notification"
        const val EXTRA_FROM_VOICE = "extra_from_voice"
        const val EXTRA_START_VOICE_LOOP = "extra_start_voice_loop"
        const val EXTRA_MIC_SOURCE = "extra_mic_source"
        const val EXTRA_LANG_TAG = "extra_lang_tag"
        const val EXTRA_TIMER_SECONDS = "extra_timer_seconds"
        const val KEY_NOTIFICATION_REPLY = "key_tapmind_notification_reply"

        fun sendNormalAiPrompt(context: Context, userPrompt: String) {
            val clean = userPrompt.trim()
            if (clean.isBlank()) return
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_START_NORMAL
                putExtra(EXTRA_COMMAND, clean)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun sendAutoRoutedPrompt(context: Context, userPrompt: String, fromVoice: Boolean = false) {
            val clean = userPrompt.trim()
            if (clean.isBlank()) return
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_AUTO_ROUTE_MESSAGE
                putExtra(EXTRA_COMMAND, clean)
                putExtra(EXTRA_FROM_VOICE, fromVoice)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun connectNormalLiveVoiceSession(context: Context, startVoiceLoop: Boolean = true) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_CONNECT_NORMAL_LIVE_WS
                putExtra(EXTRA_START_VOICE_LOOP, startVoiceLoop)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun disconnectNormalLiveVoiceSession(context: Context) {
            sendControlAction(context, ACTION_DISCONNECT_NORMAL_LIVE_WS)
        }

        fun connectTaskLiveVoiceSession(context: Context, startVoiceLoop: Boolean = true) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_CONNECT_TASK_LIVE_WS
                putExtra(EXTRA_START_VOICE_LOOP, startVoiceLoop)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun disconnectTaskLiveVoiceSession(context: Context) {
            sendControlAction(context, ACTION_DISCONNECT_TASK_LIVE_WS)
        }

        fun triggerNormalVoiceListen(context: Context) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_NORMAL_VOICE_TURN
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun syncActivationMode(context: Context) {
            sendControlAction(context, ACTION_SYNC_ACTIVATION_MODE)
        }

        fun notifyProviderConfigUpdated(context: Context) {
            if (activeInstance != null) {
                sendControlAction(context, ACTION_PROVIDER_CONFIG_UPDATED)
            }
        }

        fun startLectureRecording(context: Context, micSource: LectureMicSource) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_START_LECTURE_REC
                putExtra(EXTRA_MIC_SOURCE, micSource.name)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun stopLectureRecording(context: Context) {
            sendControlAction(context, ACTION_STOP_LECTURE_REC)
        }

        fun speakStrictlyOnBand(context: Context, text: String, languageTag: String = "hi-IN") {
            if (text.isBlank()) return
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_SPEAK_BAND_ONLY
                putExtra(EXTRA_COMMAND, text)
                putExtra(EXTRA_LANG_TAG, languageTag)
            }
            runCatching { context.startService(intent) }
                .onFailure { runCatching { ContextCompat.startForegroundService(context, intent) } }
        }

        fun startStudyTimerAction(context: Context, durationSeconds: Int, label: String) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_START_TIMER
                putExtra(EXTRA_TIMER_SECONDS, durationSeconds)
                putExtra(EXTRA_COMMAND, label)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun cancelStudyTimerAction(context: Context) {
            sendControlAction(context, ACTION_CANCEL_TIMER)
        }

        fun triggerEmergencySosAction(context: Context) {
            sendControlAction(context, ACTION_TRIGGER_SOS)
        }

        fun runOfflineUtilityAction(context: Context) {
            sendControlAction(context, ACTION_OFFLINE_UTILITY)
        }

        fun startTask(context: Context, userCommand: String, fromNotification: Boolean = false) {
            val cleanCommand = userCommand.trim()
            if (cleanCommand.isBlank()) return
            val live = activeInstance
            if (live != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    live.promoteToForeground(
                        title = "TapMind",
                        body = "Thinking...",
                        badge = "THINKING",
                        isPaused = false,
                        isRunning = true,
                        showHud = fromNotification
                    )
                    live.launchAgentTask(cleanCommand, fromNotification)
                }
                return
            }
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_START_TASK
                putExtra(EXTRA_COMMAND, cleanCommand)
                putExtra(EXTRA_FROM_NOTIFICATION, fromNotification)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                runCatching { context.startService(intent) }
            }
        }

        fun wakeUpAsAssistant(context: Context) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = ACTION_ASSISTANT_WAKEUP
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                runCatching { context.startService(intent) }
            }
        }

        fun markHardKilledByUser(context: Context) {
            activeInstance?.isHardKilledByUser = true
            runCatching {
                TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
            }
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID)
                nm?.cancelAll()
            }
        }

        fun triggerHudActionImmediate(context: Context, controlAction: String) {
            val live = activeInstance
            if (live != null) {
                if (controlAction == ACTION_HARD_KILL || controlAction == ACTION_STOP) {
                    live.isHardKilledByUser = true
                    runCatching {
                        TapMindAccessibilityService.instance.value?.closeHudPreservingPermissions(explicitUserClose = true)
                    }
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    when (controlAction) {
                        ACTION_PAUSE -> {
                            live.voiceController.stopSpeaking()
                            live.pauseExecution(
                                reason = "टास्क रोक दिया गया है — ऊपर पॉपअप से अगला सुझाव क्लिक करें या ▶ दबाएँ।",
                                speakAloud = true
                            )
                        }
                        ACTION_RESUME -> {
                            live.clearUserHardKillGate()
                            live.resumeExecution()
                        }
                        ACTION_STOP -> {
                            live.voiceController.stopSpeaking()
                            live.stopExecution("Stopped by user.")
                        }
                        ACTION_HARD_KILL -> {
                            live.executeEmergencyHardKill()
                        }
                        ACTION_VOICE_LISTEN -> {
                            live.clearUserHardKillGate()
                            live.triggerManualVoiceListenFromNotification()
                        }
                        ACTION_TOGGLE_MUTE -> {
                            val isNowMuted = AgentRuntimeState.toggleVoiceMute()
                            if (isNowMuted) live.voiceController.stopSpeaking()
                        }
                        ACTION_TOGGLE_WAKE_WORD -> {
                            val nowEnabled = AgentRuntimeState.toggleHeyMindWakeWord(live.applicationContext)
                            if (nowEnabled && PermissionUtils.isMicrophonePermissionGranted(live.applicationContext)) {
                                live.startHeyMindHotwordEngine()
                                live.voiceController.speakDevanagariNonBlocking("हे माइंड वेकअप वर्ड चालू हो गया है।")
                            } else {
                                live.voiceController.stopHeyMindWakeWordListening()
                            }
                        }
                        else -> sendControlAction(context, controlAction)
                    }
                }
                return
            }
            // If service is already stopped and user tapped Close/Stop, NEVER restart the service!
            if (controlAction == ACTION_HARD_KILL || controlAction == ACTION_STOP) {
                markHardKilledByUser(context)
                AgentRuntimeState.resetToIdle("Closed by user — ready whenever you need.")
                return
            }
            sendControlAction(context, controlAction)
        }

        fun submitUpfrontRequiredFields(context: Context, values: Map<String, String>) {
            AgentRuntimeState.saveUserFieldsToVault(context, values)
            val live = activeInstance
            val deferred = live?.pendingUpfrontFieldsDeferred
            if (deferred != null && !deferred.isCompleted) {
                deferred.complete(values)
            } else {
                AgentRuntimeState.update { it.copy(pendingUpfrontInputs = null) }
            }
        }

        fun sendControlAction(context: Context, controlAction: String) {
            val intent = Intent(context, TapMindAgentService::class.java).apply {
                action = controlAction
            }
            runCatching {
                context.startService(intent)
            }.onFailure {
                runCatching { ContextCompat.startForegroundService(context, intent) }
            }
        }

        data class StepVerificationOutcome(
            val activeIdxBefore: Int = -1,
            val advancedMilestoneIndex: Int? = null,
            val wasOutOfOrderJump: Boolean = false,
            val blockedReason: String = "",
            val blockedReasonHindi: String = ""
        )

        /**
         * Strictly enforces sequential milestone verification:
         * 1. Never allows jumping ahead to milestone #k while an earlier milestone #activeIdx is still unverified.
         * 2. Never marks milestone #activeIdx as [✓] unless BOTH mechanical confirmation (`lastStepConfirmedSuccess`)
         *    AND AI's own explicit verification (`lastStepVerified != false`, and for normal actions explicit verification) passed.
         */
        fun verifyAndAdvanceSequentialMilestone(
            milestones: List<String>,
            completedMilestones: MutableSet<Int>,
            stepNum: Int,
            lastStepConfirmedSuccess: Boolean,
            decision: AgentActionDecision
        ): StepVerificationOutcome {
            if (milestones.isEmpty()) return StepVerificationOutcome(activeIdxBefore = -1)
            val activeIdx = milestones.indices.firstOrNull { it !in completedMilestones }
                ?: return StepVerificationOutcome(activeIdxBefore = -1)

            // Turn 1 has not executed any prior action yet — never pre-mark milestones as completed before running Step 1
            if (stepNum <= 1) {
                return StepVerificationOutcome(activeIdxBefore = activeIdx)
            }

            val claimedIdx = decision.completedMilestoneIndex ?: return StepVerificationOutcome(activeIdxBefore = activeIdx)

            // Already marked done earlier — no-op
            if (claimedIdx in completedMilestones || claimedIdx < activeIdx) {
                return StepVerificationOutcome(activeIdxBefore = activeIdx)
            }

            // Rule A: NEVER jump past the current [🔄 ACTIVE] step!
            if (claimedIdx > activeIdx) {
                val activeLabel = milestones.getOrNull(activeIdx).orEmpty()
                return StepVerificationOutcome(
                    activeIdxBefore = activeIdx,
                    wasOutOfOrderJump = true,
                    blockedReason = "🛡️ SEQUENTIAL VERIFICATION LOCK: Cannot jump to Milestone #$claimedIdx while Milestone #$activeIdx ('$activeLabel') is NOT verified complete yet! First verify on LIVE_SCREEN_UI whether #$activeIdx genuinely succeeded (`lastStepVerified: true`, `completedMilestoneIndex: $activeIdx`) or fix/retry it.",
                    blockedReasonHindi = "स्टेप #$activeIdx ('${activeLabel.take(40)}') अभी verify नहीं हुआ है — बिना पूरा verify किए आगे के स्टेप #$claimedIdx पर कूदना मना है।"
                )
            }

            // Rule B (claimedIdx == activeIdx): Strictly verify whether active step genuinely succeeded!
            val isExplicitlyVerifiedByAi = if (decision.action == AgentActionType.DONE || decision.action == AgentActionType.WAIT) {
                decision.lastStepVerified != false
            } else {
                decision.lastStepVerified == true ||
                    (decision.lastStepVerified == null && decision.verificationNote.isNotBlank())
            }

            if (!lastStepConfirmedSuccess || decision.lastStepVerified == false || !isExplicitlyVerifiedByAi) {
                val activeLabel = milestones.getOrNull(activeIdx).orEmpty()
                return StepVerificationOutcome(
                    activeIdxBefore = activeIdx,
                    wasOutOfOrderJump = false,
                    blockedReason = "🛡️ UNVERIFIED STEP BLOCKED: Cannot mark Milestone #$activeIdx ('$activeLabel') complete because previous action was NOT verified on screen (`lastStepConfirmedSuccess=$lastStepConfirmedSuccess`, `lastStepVerified=${decision.lastStepVerified}`). Re-check LIVE_SCREEN_UI and complete/verify #$activeIdx first!",
                    blockedReasonHindi = "स्टेप #$activeIdx ('${activeLabel.take(40)}') का असर स्क्रीन पर कन्फर्म नहीं हुआ — बिना verification इसे पूरा मार्क नहीं कर सकते।"
                )
            }

            completedMilestones.add(activeIdx)
            return StepVerificationOutcome(
                activeIdxBefore = activeIdx,
                advancedMilestoneIndex = activeIdx
            )
        }

        private val GENERIC_EVIDENCE_STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "into", "now", "here",
            "screen", "page", "app", "open", "opened", "opening", "done", "complete",
            "completed", "completing", "finish", "finished", "success", "successful",
            "successfully", "succeeded", "verified", "verify", "visible", "shown",
            "showing", "appears", "appeared", "task", "user", "goal", "button",
            "click", "clicked", "tap", "tapped", "step", "steps", "result", "results",
            "matches", "matched", "requested", "check", "checked", "live", "ui",
            "package", "status", "ok", "true", "yes", "all",
            "hai", "hain", "gaya", "gayi", "ho", "kar", "kiya", "pura", "poora"
        )

        /**
         * Builds a guaranteed natural Devanagari Hindi completion announcement so the user ALWAYS hears
         * clearly that the task finished and auto-paused, even if the model left `spokenHindi` empty.
         */
        fun buildCompletionAnnouncementHindi(
            rawSpokenHindi: String,
            thought: String,
            activeGoal: String
        ): String {
            val cleanedSpoken = rawSpokenHindi.trim()
            if (cleanedSpoken.isNotBlank()) {
                val mentionsCompletion = cleanedSpoken.contains("पूरा") ||
                    cleanedSpoken.contains("पूर्ण") ||
                    cleanedSpoken.contains("हो गया") ||
                    cleanedSpoken.contains("हो गई") ||
                    cleanedSpoken.contains("complete", ignoreCase = true) ||
                    cleanedSpoken.contains("done", ignoreCase = true)
                return if (mentionsCompletion) {
                    cleanedSpoken
                } else {
                    "$cleanedSpoken आपका टास्क पूरा हो गया है और अब पॉज़ है।"
                }
            }
            val shortGoal = activeGoal.trim().take(60)
            return if (shortGoal.isNotBlank()) {
                "आपका टास्क पूरा हो गया है और ऑटो-पॉज़ कर दिया गया है।"
            } else {
                "टास्क पूरा हो गया है और अब पॉज़ है।"
            }
        }

        /**
         * Strict proof checker (zero hardcoding):
         * 1. Rejects package-name-only or generic filler claims (e.g., "Chrome opened done").
         * 2. Rejects query-echo claims where the evidence only repeats what was typed into a search box
         *    without any visible non-editable result text proving completion!
         */
        fun verifyEvidenceAgainstLiveScreenStrict(
            evidenceText: String,
            snapshot: ScreenUiSnapshot,
            alreadySearchedQuery: String = ""
        ): Boolean = verifyEvidenceAgainstLiveScreenStrict(
            evidenceText = evidenceText,
            packageName = snapshot.packageName,
            visibleLabels = snapshot.elements.map { it.label },
            editableLabels = snapshot.elements.filter { it.isEditable }.map { it.label },
            alreadySearchedQuery = alreadySearchedQuery
        )

        fun verifyEvidenceAgainstLiveScreenStrict(
            evidenceText: String,
            packageName: String,
            visibleLabels: List<String>,
            editableLabels: List<String> = emptyList(),
            alreadySearchedQuery: String = ""
        ): Boolean {
            val trimmed = evidenceText.trim()
            if (trimmed.isBlank() || visibleLabels.isEmpty()) return false

            val nonEditableLabels = if (editableLabels.isNotEmpty()) {
                val editSet = editableLabels.map { it.trim().lowercase() }.toSet()
                visibleLabels.filter { it.trim().lowercase() !in editSet }.ifEmpty { visibleLabels }
            } else {
                visibleLabels
            }

            val elementsTextLower = nonEditableLabels
                .map { it.trim().lowercase() }
                .filter { it.isNotBlank() }
                .joinToString(" \n ")
            if (elementsTextLower.isBlank()) return false

            val pkgTokens = packageName
                .lowercase()
                .split('.', '_', '-', ':')
                .map { it.trim() }
                .filter { it.length >= 3 }
                .toSet()

            val queryEchoTokens = alreadySearchedQuery
                .lowercase()
                .split(Regex("[^\\p{L}\\p{N}:%°@.+_-]+"))
                .map { it.trim('.', '-', '_', ':') }
                .filter { it.length >= 2 }
                .toSet()

            val evidenceTokens = trimmed.lowercase()
                .split(Regex("[^\\p{L}\\p{N}:%°@.+_-]+"))
                .map { it.trim('.', '-', '_', ':') }
                .filter { it.length >= 2 && it !in GENERIC_EVIDENCE_STOP_WORDS }
                .distinct()

            val nonPackageTokens = evidenceTokens.filter { tok ->
                tok !in pkgTokens && tok != "com" && tok != "android" && tok != "google"
            }

            if (nonPackageTokens.isEmpty()) {
                return false
            }

            // Anti-query-echo check: if the user searched something and the evidence ONLY quotes the exact typed search query
            // with zero distinct result tokens on screen, block fake completion!
            if (queryEchoTokens.isNotEmpty() && nonPackageTokens.all { it in queryEchoTokens }) {
                return false
            }

            val matchedCount = nonPackageTokens.count { token ->
                elementsTextLower.contains(token)
            }
            val requiredMatches = if (nonPackageTokens.size == 1) 1 else minOf(2, nonPackageTokens.size)
            return matchedCount >= requiredMatches
        }

        fun hasScrollLoopOrOscillation(directions: List<String>, consecutiveCount: Int): Boolean {
            if (consecutiveCount >= 4) return true
            if (consecutiveCount >= 3 && directions.size >= 2) {
                val recent = directions.takeLast(4).map { it.trim().uppercase() }
                if (recent.contains("DOWN") && recent.contains("UP")) return true
            }
            return false
        }
    }
}
