package com.example.ui

import ai.skydive.agent.SkydiveApplication
import ai.skydive.agent.accessibility.SkydiveAccessibilityService
import ai.skydive.agent.agent.PhoneAgentBackend
import ai.skydive.agent.automation.PlaybackControl
import ai.skydive.agent.brain.JarvisCommandRouter
import ai.skydive.agent.core.AgentMode
import ai.skydive.agent.core.AgentPrefs
import ai.skydive.agent.core.JarvisPolicy
import ai.skydive.agent.service.McpState
import ai.skydive.agent.service.VoiceOrbState
import ai.skydive.agent.voice.DeepXBandSpeakerGate
import ai.skydive.agent.voice.VoiceAssistantEngine
import android.app.Application
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.agent.AgentLiveState
import com.example.agent.AgentRuntimeState
import com.example.agent.BandActivationMode
import com.example.agent.LectureMicSource
import com.example.agent.PendingDocumentPickRequest
import com.example.agent.PendingNavigationRequest
import com.example.agent.SavedDocumentRecord
import com.example.agent.PermissionStatusReport
import com.example.agent.PermissionUtils
import com.example.agent.TapMindAgentService
import com.example.agent.TapMindAppMode
import com.example.agent.TaskSubMode
import com.example.agent.TranslatorDirection
import com.example.ai.AiProviderConfig
import com.example.ai.AiProviderConfigStore
import com.example.ai.AiProviderMode
import com.example.ai.GeminiMaleVoiceTtsEngine
import com.example.ai.MaleVoicePlaybackState
import com.example.ai.SuperAvonAiClient
import com.example.band.BluetoothBandState
import com.example.band.SosChannel
import com.example.band.SosContact
import com.example.band.SosSaveStatus
import com.example.band.TapMindBluetoothBandManager
import com.example.band.TapMindUtilityEngine
import com.example.browser.TapMindVirtualBrowserManager
import com.example.browser.VirtualBrowserUiState
import com.example.data.ChatMessageEntity
import com.example.data.ChatRepository
import com.example.data.ChatSessionEntity
import com.example.data.LectureNoteEntity
import com.example.data.NormalMemoryEntity
import com.example.music.MusicPlayerUiState
import com.example.music.TapMindMusicPlayerManager
import com.example.music.TapMindMusicTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

class ChatViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = ChatRepository.getInstance(application)
    private val bandManager = TapMindBluetoothBandManager.getInstance(application)
    private val maleVoiceTtsEngine = GeminiMaleVoiceTtsEngine.getInstance(application)
    private val musicPlayer = TapMindMusicPlayerManager.getInstance(application)
    private val virtualBrowser = TapMindVirtualBrowserManager.getInstance(application)

    // Strictly separated Task Mode history
    val taskMessages: StateFlow<List<ChatMessageEntity>> = repository.taskMessages
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val taskSessions: StateFlow<List<ChatSessionEntity>> = repository.taskSessions
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val activeTaskSessionId: StateFlow<Long> = repository.activeTaskSessionId

    // Strictly separated Normal AI Mode history
    val normalMessages: StateFlow<List<ChatMessageEntity>> = repository.normalMessages
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val normalSessions: StateFlow<List<ChatSessionEntity>> = repository.normalSessions
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val activeNormalSessionId: StateFlow<Long> = repository.activeNormalSessionId

    // Backward-compatible aliases pointing to Task Mode
    val messages: StateFlow<List<ChatMessageEntity>> = taskMessages
    val chatSessions: StateFlow<List<ChatSessionEntity>> = taskSessions
    val activeSessionId: StateFlow<Long> = activeTaskSessionId

    val memories: StateFlow<List<NormalMemoryEntity>> = repository.allMemories
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val lectureNotes: StateFlow<List<LectureNoteEntity>> = repository.allLectureNotes
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val agentLiveState: StateFlow<AgentLiveState> = AgentRuntimeState.state
    val pendingDocumentPickRequest: StateFlow<PendingDocumentPickRequest?> = AgentRuntimeState.pendingDocumentPickRequest
    val pendingNavigationRequest: StateFlow<PendingNavigationRequest?> = AgentRuntimeState.pendingNavigationRequest

    val bandState: StateFlow<BluetoothBandState> = bandManager.state

    val maleVoiceState: StateFlow<MaleVoicePlaybackState> = maleVoiceTtsEngine.state

    val musicState: StateFlow<MusicPlayerUiState> = musicPlayer.uiState
    val virtualBrowserState: StateFlow<VirtualBrowserUiState> = virtualBrowser.uiState

    val deepXInLiveCall: StateFlow<Boolean> = McpState.isInLiveCall
    val deepXCallMuted: StateFlow<Boolean> = McpState.callMuted
    val deepXCaption: StateFlow<String> = McpState.caption
    val deepXLiveModeLabel: StateFlow<String> = McpState.liveModeLabel
    val deepXOrbState: StateFlow<VoiceOrbState> = McpState.orbState

    val providerConfig: StateFlow<AiProviderConfig> = AiProviderConfigStore.config

    private val _fetchedModelsByProvider = MutableStateFlow<Map<AiProviderMode, List<String>>>(emptyMap())
    val fetchedModelsByProvider: StateFlow<Map<AiProviderMode, List<String>>> = _fetchedModelsByProvider.asStateFlow()

    private val _planCustomFetchedModels = MutableStateFlow<List<String>>(emptyList())
    val planCustomFetchedModels: StateFlow<List<String>> = _planCustomFetchedModels.asStateFlow()

    private val _isFetchingModels = MutableStateFlow(false)
    val isFetchingModels: StateFlow<Boolean> = _isFetchingModels.asStateFlow()

    private val _providerStatusMessage = MutableStateFlow("")
    val providerStatusMessage: StateFlow<String> = _providerStatusMessage.asStateFlow()

    private var modelFetchJob: Job? = null
    private var planModelFetchJob: Job? = null
    private val configMutationEpoch = AtomicLong(0L)
    private val mirroredDeepXTimelineIds = Collections.synchronizedSet(HashSet<String>())
    @Volatile
    private var lastTypedTaskCommand: String = ""
    @Volatile
    private var lastTypedTaskCommandAtMs: Long = 0L
    @Volatile
    private var deepXTaskVoiceManuallyPaused: Boolean = false

    private val _sosContacts = MutableStateFlow(TapMindUtilityEngine.getSosContacts(application))
    val sosContacts: StateFlow<List<SosContact>> = _sosContacts.asStateFlow()

    private val _sosSaveStatus = MutableStateFlow<SosSaveStatus?>(null)
    val sosSaveStatus: StateFlow<SosSaveStatus?> = _sosSaveStatus.asStateFlow()

    private val _isDispatchingSos = MutableStateFlow(false)
    val isDispatchingSos: StateFlow<Boolean> = _isDispatchingSos.asStateFlow()

    private val _guardianName = MutableStateFlow(TapMindUtilityEngine.getGuardianName(application))
    val guardianName: StateFlow<String> = _guardianName.asStateFlow()

    private val _guardianPhone = MutableStateFlow(TapMindUtilityEngine.getGuardianPhone(application))
    val guardianPhone: StateFlow<String> = _guardianPhone.asStateFlow()

    private val permissionPrefs by lazy {
        application.getSharedPreferences(PERMISSION_PREFS_NAME, Context.MODE_PRIVATE)
    }
    private var permissionRecheckJob: Job? = null

    private val _permissionStatus = MutableStateFlow(
        PermissionStatusReport(
            isAccessibilityEnabled = false,
            isNotificationEnabled = true,
            isMicrophoneEnabled = false,
            isDefaultAssistantEnabled = false,
            isBluetoothEnabled = true,
            isLocationEnabled = false
        )
    )
    val permissionStatus: StateFlow<PermissionStatusReport> = _permissionStatus.asStateFlow()

    private val _skippedPermissionIds = MutableStateFlow(loadSkippedPermissionIds())
    val skippedPermissionIds: StateFlow<Set<String>> = _skippedPermissionIds.asStateFlow()

    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    init {
        AiProviderConfigStore.init(application)
        val initialCfg = AiProviderConfigStore.current()
        val initialCustomModels = initialCfg.customBaseUrlProfile.cachedFetchedModels.ifEmpty {
            listOfNotNull(initialCfg.customBaseUrlProfile.selectedModel.takeIf { it.isNotBlank() })
        }
        _fetchedModelsByProvider.value = mapOf(
            AiProviderMode.CUSTOM_BASE_URL to initialCustomModels
        )
        _planCustomFetchedModels.value = initialCfg.planCustomBaseUrlProfile.cachedFetchedModels.ifEmpty {
            listOfNotNull(initialCfg.planCustomBaseUrlProfile.selectedModel.takeIf { it.isNotBlank() })
        }
        AgentRuntimeState.ensureVaultLoaded(application)
        bandManager.startMonitoring()
        bandManager.refreshState()
        viewModelScope.launch {
            TapMindUtilityEngine.sosContactsFlow.collect { updated ->
                _sosContacts.value = updated
                val primary = updated.firstOrNull()
                _guardianName.value = primary?.name.orEmpty()
                _guardianPhone.value = primary?.phone.orEmpty()
            }
        }
        refreshPermissions()
        if ((AgentRuntimeState.state.value.isHeyMindWakeWordEnabled &&
                PermissionUtils.isMicrophonePermissionGranted(application)) ||
            bandManager.refreshState().isAppUnlockedForBand
        ) {
            TapMindAgentService.syncActivationMode(application)
        }
        if (AgentRuntimeState.state.value.activeAppMode == TapMindAppMode.TASK_MODE) {
            TapMindAgentService.prewarmTaskLiveSocket(application)
        }
        viewModelScope.launch {
            var seeded = false
            McpState.chatTimeline.collect { timeline ->
                if (!seeded) {
                    timeline.forEach { mirroredDeepXTimelineIds.add(it.id) }
                    seeded = true
                    return@collect
                }
                val inTaskMode = AgentRuntimeState.state.value.activeAppMode == TapMindAppMode.TASK_MODE
                if (!inTaskMode) {
                    timeline.forEach { mirroredDeepXTimelineIds.add(it.id) }
                    return@collect
                }
                for (item in timeline) {
                    if (mirroredDeepXTimelineIds.add(item.id)) {
                        val cleanText = item.text.trim()
                        if (cleanText.isBlank()) continue
                        if (item.sender == "user") {
                            val isRecentTyped = cleanText == lastTypedTaskCommand &&
                                (System.currentTimeMillis() - lastTypedTaskCommandAtMs) in 0L..4_500L
                            if (!isRecentTyped) {
                                val currentSession = taskSessions.value.firstOrNull { it.id == activeTaskSessionId.value }
                                if (currentSession?.isTaskCompleted == true) {
                                    repository.startNewChatSession("New Task Chat")
                                } else {
                                    repository.ensureActiveSessionInitialized()
                                }
                                val prefix = if (item.source == "voice") "🎙️ " else ""
                                repository.addUserMessage("$prefix$cleanText")
                            }
                        } else if (item.sender == "agent") {
                            val lowMsg = cleanText.lowercase()
                            val isTrivialStatusChatter = cleanText.length < 3 ||
                                lowMsg in setOf(
                                    "stopped.", "रोक दिया।", "stopped scrolling.",
                                    "okay.", "ok.", "done.", "listening…", "listening...",
                                    "tapmind core started", "dispatched to tapmind core."
                                ) ||
                                (com.example.agent.TapMindAgentService.isTaskCoreActive() &&
                                    (lowMsg.startsWith("stopped") || lowMsg.startsWith("working with")))
                            if (!isTrivialStatusChatter) {
                                repository.ensureActiveSessionInitialized()
                                repository.addSystemMessage(text = cleanText, badge = "DEEPX ⚡")
                            }
                        }
                    }
                }
            }
        }
        AgentRuntimeState.update {
            it.copy(
                activeModel = initialCfg.shortBadgeLabel(),
                normalLiveWsModel = initialCfg.selectedModel
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                repository.ensureActiveSessionInitialized()
                repository.ensureActiveNormalSessionInitialized()
                val initEpoch = configMutationEpoch.get()
                val cfg = AiProviderConfigStore.current()
                val fetchedResult = SuperAvonAiClient.fetchAvailableModelsForConfig(cfg, AiProviderMode.CUSTOM_BASE_URL)
                val liveModels = fetchedResult.getOrNull().orEmpty()
                if (liveModels.isNotEmpty() && initEpoch == configMutationEpoch.get()) {
                    val explicit = AiProviderConfigStore.current().customBaseUrlProfile.selectedModel.trim()
                    val chosenDefault = explicit.ifBlank { liveModels.firstOrNull().orEmpty() }
                    AiProviderConfigStore.updateFetchedModelsCacheSafely(
                        context = getApplication(),
                        targetMode = AiProviderMode.CUSTOM_BASE_URL,
                        fetchedModels = liveModels,
                        preferredSelectedModelIfBlank = chosenDefault
                    )
                    _fetchedModelsByProvider.value = _fetchedModelsByProvider.value +
                        (AiProviderMode.CUSTOM_BASE_URL to liveModels)
                }
                val planUrl = cfg.planCustomBaseUrlProfile.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL }
                val planRes = com.example.ai.TapMindDirectAiFallback.fetchModelsForEndpoint(
                    baseUrl = planUrl,
                    apiKeys = cfg.planCustomBaseUrlProfile.apiKeys,
                    selectedKeyIndex = cfg.planCustomBaseUrlProfile.selectedKeyIndex,
                    filterGroqChatOnly = false
                ).getOrNull()
                if (planRes != null && initEpoch == configMutationEpoch.get()) {
                    val planLive = planRes.models
                    val currentPlanNow = AiProviderConfigStore.current().planCustomBaseUrlProfile.selectedModel.trim()
                    val chosenPlan = currentPlanNow.takeIf { sel ->
                        sel.isNotBlank() && planLive.any { it.equals(sel, ignoreCase = true) }
                    } ?: planLive.firstOrNull().orEmpty()
                    AiProviderConfigStore.updatePlanCustomModelsCacheSafely(
                        context = getApplication(),
                        fetchedModels = planLive,
                        baseUrl = planUrl,
                        activeKeyIndex = planRes.activeKeyIndex,
                        preferredSelectedModelIfBlank = chosenPlan
                    )
                    _planCustomFetchedModels.value = planLive
                }
                val latest = AiProviderConfigStore.current()
                AgentRuntimeState.update {
                    it.copy(
                        activeModel = latest.shortBadgeLabel(),
                        normalLiveWsModel = latest.selectedModel
                    )
                }
            }
        }
    }

    fun setFloatingTtsModeEnabled(enabled: Boolean) {
        AgentRuntimeState.setFloatingTtsModeEnabled(getApplication(), enabled)
        if (!enabled) {
            maleVoiceTtsEngine.stopSpeaking()
        }
    }

    fun setDemoMaxStreamingEnabled(enabled: Boolean) {
        AgentRuntimeState.setDemoMaxStreamingEnabled(getApplication(), enabled)
        AgentRuntimeState.update {
            it.copy(
                lastBandHubFeedback = if (enabled) {
                    "⚡ Demo Max Vision Streaming ON — अब Task Mode में लाइव स्क्रीन स्ट्रीम + हर स्टेप पर लाइव विज़न चलेगा!"
                } else {
                    "⚡ Demo Max Vision Streaming OFF — लाइटवेट टेक्स्ट-फर्स्ट मोड सक्रिय।"
                }
            )
        }
    }

    fun setScreenHighlighterEnabled(enabled: Boolean) {
        AgentRuntimeState.setScreenHighlighterEnabled(getApplication(), enabled)
        if (!enabled) {
            com.example.agent.TapMindScreenHighlightOverlay.clearAllGlobalHighlights()
        }
    }

    fun isTaskModeUnlocked(): Boolean {
        return bandManager.refreshState().isAppUnlockedForBand
    }

    fun isNormalModeUnlocked(): Boolean {
        return bandManager.refreshState().isAppUnlockedForBand
    }

    private fun getSharedDeepXOrNull(createIfMissing: Boolean = true): Pair<PhoneAgentBackend, VoiceAssistantEngine>? {
        val app = getApplication<Application>() as? SkydiveApplication ?: return null
        return if (createIfMissing) app.getOrCreateSharedVoice() else app.getSharedVoiceOrNull()
    }

    /**
     * Automatically starts continuous DeepX permanent mic in Task Mode with zero button press required.
     * Leaves Normal Mode strictly button-driven.
     */
    fun ensureDeepXTaskVoiceActive(forceResume: Boolean = false) {
        val app = getApplication<Application>()
        if (AgentRuntimeState.state.value.activeAppMode != TapMindAppMode.TASK_MODE) return
        if (!isTaskModeUnlocked() || !PermissionUtils.isMicrophonePermissionGranted(app)) return
        if (!forceResume && deepXTaskVoiceManuallyPaused) return
        if (forceResume) {
            deepXTaskVoiceManuallyPaused = false
        }
        val (_, voiceEngine) = getSharedDeepXOrNull(createIfMissing = true) ?: return
        McpState.chatTimeline.value.forEach { mirroredDeepXTimelineIds.add(it.id) }
        TapMindAgentService.pauseLegacyMicForDeepXTaskMode(app)
        JarvisPolicy.wake(app)
        AgentPrefs.setAiConsentAccepted(app, true)
        AgentPrefs.setVoiceSetupDoneOnce(app, true)
        AgentPrefs.setPermissionsCompletedOnce(app, true)
        AgentPrefs.setSetupComplete(app, true)
        AgentPrefs.setMode(app, AgentMode.ACT)
        McpState.setMode(AgentMode.ACT)
        if (!McpState.isInLiveCall.value || !voiceEngine.isContinuousSessionActive()) {
            voiceEngine.startLiveCall()
        } else if (McpState.callMuted.value && forceResume) {
            voiceEngine.toggleCallMute()
        }
    }

    fun stopDeepXTaskVoiceIfActive() {
        deepXTaskVoiceManuallyPaused = false
        val voiceEngine = getSharedDeepXOrNull(createIfMissing = false)?.second ?: return
        if (McpState.isInLiveCall.value || voiceEngine.isContinuousSessionActive()) {
            voiceEngine.endLiveCall(speakGoodbye = false)
        }
    }

    fun pauseDeepXTaskVoiceManually() {
        deepXTaskVoiceManuallyPaused = true
        val voiceEngine = getSharedDeepXOrNull(createIfMissing = false)?.second ?: return
        if (McpState.isInLiveCall.value || voiceEngine.isContinuousSessionActive()) {
            voiceEngine.endLiveCall(speakGoodbye = false)
        }
    }

    fun toggleDeepXTaskMuteOrResume() {
        if (!isTaskModeUnlocked()) {
            AgentRuntimeState.update {
                it.copy(
                    lastBandHubFeedback = "🔒 Unverified Device — Connect ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})."
                )
            }
            return
        }
        if (McpState.isInLiveCall.value) {
            getSharedDeepXOrNull(createIfMissing = true)?.second?.toggleCallMute()
        } else {
            ensureDeepXTaskVoiceActive(forceResume = true)
        }
    }

    fun onActiveTabChanged(isTaskTab: Boolean, isBandHubTab: Boolean) {
        if (isTaskTab) {
            TapMindAgentService.prewarmTaskLiveSocket(getApplication())
            ensureDeepXTaskVoiceActive()
        } else {
            // Leaving to Normal AI or Band Hub stops DeepX continuous mic so Normal Mode stays button-only
            stopDeepXTaskVoiceIfActive()
            if (!isBandHubTab) {
                TapMindAgentService.syncActivationMode(getApplication())
            }
        }
    }

    // Dual-Mode, Auto-Routing & Persistent Normal Live WebSocket Controls
    fun selectAppMode(mode: TapMindAppMode) {
        AgentRuntimeState.setActiveAppMode(getApplication(), mode)
        if (mode == TapMindAppMode.TASK_MODE) {
            deepXTaskVoiceManuallyPaused = false
            AgentRuntimeState.setTaskSubMode(getApplication(), TaskSubMode.EXECUTE_MODE)
            TapMindAgentService.pauseLegacyMicForDeepXTaskMode(getApplication())
            TapMindAgentService.prewarmTaskLiveSocket(getApplication())
            ensureDeepXTaskVoiceActive()
        } else {
            stopDeepXTaskVoiceIfActive()
            TapMindAgentService.syncActivationMode(getApplication())
        }
    }

    fun setTaskSubMode(@Suppress("UNUSED_PARAMETER") subMode: TaskSubMode) {
        TapMindAgentService.switchTaskSubMode(getApplication(), TaskSubMode.EXECUTE_MODE)
    }

    fun startPlannedExecution() {
        TapMindAgentService.startPlannedExecution(getApplication())
    }

    fun openWriteSettings() {
        PermissionUtils.openWriteSettingsDirect(getApplication())
    }

    fun openDndPolicySettings() {
        PermissionUtils.openDndPolicySettingsDirect(getApplication())
    }

    fun setAutoIntentRoutingEnabled(enabled: Boolean) {
        AgentRuntimeState.setAutoIntentRoutingEnabled(getApplication(), enabled)
    }

    fun connectNormalLiveVoiceSession(startVoiceLoop: Boolean = true) {
        TapMindAgentService.connectNormalLiveVoiceSession(getApplication(), startVoiceLoop = startVoiceLoop)
    }

    fun disconnectNormalLiveVoiceSession() {
        TapMindAgentService.disconnectNormalLiveVoiceSession(getApplication())
    }

    fun connectTaskLiveVoiceSession(startVoiceLoop: Boolean = true) {
        TapMindAgentService.connectTaskLiveVoiceSession(getApplication(), startVoiceLoop = startVoiceLoop)
    }

    fun disconnectTaskLiveVoiceSession() {
        TapMindAgentService.disconnectTaskLiveVoiceSession(getApplication())
    }

    fun selectActivationMode(mode: BandActivationMode) {
        AgentRuntimeState.setActivationMode(getApplication(), mode)
        TapMindAgentService.syncActivationMode(getApplication())
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "✅ Activation Mode बदल गया: ${mode.title} (${mode.shortHint})")
        }
    }

    fun selectTranslatorMode(direction: TranslatorDirection) {
        AgentRuntimeState.setTranslatorMode(getApplication(), direction)
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "🌐 Live Translator: ${direction.label}")
        }
    }

    fun selectOfflineVoiceLanguage(language: com.example.agent.OfflineVoiceLanguage) {
        AgentRuntimeState.setOfflineVoiceLanguage(getApplication(), language)
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "🎙️ Offline Voice Language: ${language.label}")
        }
    }

    fun downloadOrRefreshOfflineVoiceModels() {
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "🎙️ Phone ka normal built-in mic SpeechRecognizer active hai.")
        }
    }

    fun selectLectureMicSource(source: LectureMicSource) {
        AgentRuntimeState.setLectureMicSource(getApplication(), source)
    }

    fun refreshBandState() {
        val refreshed = bandManager.refreshState()
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "🔄 Band Status Updated: ${refreshed.statusSummary}")
        }
    }

    fun bindAuthorizedBand(name: String, address: String) {
        bandManager.bindAuthorizedBand(name, address)
        AgentRuntimeState.update {
            it.copy(
                lastBandHubFeedback = "🔒 Permanent Hardware Security Lock: TapMind सिर्फ़ ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) के लिए लॉक्ड है।"
            )
        }
    }

    fun clearAuthorizedBand() {
        bandManager.clearAuthorizedBand()
        AgentRuntimeState.update {
            it.copy(
                lastBandHubFeedback = "🔒 Unbind Disabled: सुरक्षा के लिए ऐप हमेशा ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) से लॉक रहेगा।"
            )
        }
    }

    fun setHardwareLockEnabled(enabled: Boolean) {
        bandManager.setHardwareLockEnabled(enabled)
        AgentRuntimeState.update {
            it.copy(
                lastBandHubFeedback = "🔒 Permanent Hardware Security Lock ON: App केवल verified ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) से ही खुलेगा।"
            )
        }
    }

    fun testBandSpeakerAudio() {
        val st = bandManager.refreshState()
        if (st.isAppUnlockedForBand && st.isAuthorizedBandConnected) {
            TapMindAgentService.speakStrictlyOnBand(
                context = getApplication(),
                text = "टैपमाइंड ऑडियो टेस्ट सफल। आवाज़ सीधे आपके ब्लूटूथ बैंड से आ रही है।",
                languageTag = "hi-IN"
            )
            AgentRuntimeState.update {
                it.copy(lastBandHubFeedback = "🔊 Test Audio sent to ${st.connectedAudioDeviceName.ifBlank { TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME }} (Phone speaker 100% muted).")
            }
        } else {
            AgentRuntimeState.update {
                it.copy(lastBandHubFeedback = "🔒 Test Blocked: पहले authorized Bluetooth device ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) कनेक्ट करें!")
            }
        }
    }

    fun saveDocumentToVault(key: String, labelHindi: String, uri: Uri): SavedDocumentRecord? {
        val saved = runCatching {
            AgentRuntimeState.saveDocumentToVaultFromUri(
                context = getApplication(),
                key = key,
                labelHindi = labelHindi,
                uri = uri
            )
        }.getOrNull()
        AgentRuntimeState.update {
            it.copy(
                lastBandHubFeedback = if (saved != null) {
                    "📄 Document Permanently Saved on Phone Storage: ${saved.labelHindi} (${saved.displayName}) — अपने आप कभी डिलीट नहीं होगा!"
                } else {
                    "⚠️ Document सेव नहीं हो सका — कृपया दोबारा फाइल चुनें।"
                }
            )
        }
        return saved
    }

    fun removeDocumentFromVault(key: String) {
        AgentRuntimeState.removeDocumentFromVault(getApplication(), key)
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "🗑️ Saved Document removed from Vault.")
        }
    }

    fun clearBandHubFeedback() {
        AgentRuntimeState.update { it.copy(lastBandHubFeedback = "") }
    }

    fun clearPendingDocumentPickRequest() {
        AgentRuntimeState.clearPendingDocumentPickRequest()
    }

    fun clearPendingUiNavigation() {
        AgentRuntimeState.clearPendingUiNavigation()
    }

    // Long-Term Memory CRUD
    fun addPersonalMemory(factKey: String, factValue: String, category: String = "Personal") {
        viewModelScope.launch(Dispatchers.IO) {
            repository.savePersonalMemory(factKey = factKey, factValue = factValue, category = category)
            AgentRuntimeState.update {
                it.copy(lastBandHubFeedback = "🧠 Saved to Long-Term Memory: ${factKey.trim()} = ${factValue.trim()}")
            }
        }
    }

    fun deletePersonalMemory(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deletePersonalMemory(id)
        }
    }

    // Lecture Recorder & Notes PDF
    fun startLectureRecording() {
        val micSource = AgentRuntimeState.state.value.lectureMicSource
        TapMindAgentService.startLectureRecording(getApplication(), micSource)
    }

    fun stopLectureRecordingAndGeneratePdf() {
        TapMindAgentService.stopLectureRecording(getApplication())
    }

    fun deleteLectureNote(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteLectureNote(id)
        }
    }

    fun readNoteAloudOnBand(note: LectureNoteEntity) {
        val toSpeak = note.spokenSummaryHindi.ifBlank { note.summaryMarkdown.take(500) }
        TapMindAgentService.speakStrictlyOnBand(getApplication(), toSpeak, languageTag = "hi-IN")
    }

    // Study Timer, Offline Utility & Emergency SOS
    fun startStudyTimer(minutes: Int, label: String = "Study Timer") {
        TapMindAgentService.startStudyTimerAction(getApplication(), minutes * 60, label)
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "⏱️ $label ($minutes min) शुरू हो गया है!")
        }
    }

    fun cancelStudyTimer() {
        TapMindAgentService.cancelStudyTimerAction(getApplication())
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "⏱️ Study Timer रद्द कर दिया गया।")
        }
    }

    fun stopRingingAlarm() {
        TapMindAgentService.stopAlarmAction(getApplication())
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "🔕 Alarm बंद कर दिया गया।")
        }
    }

    fun runOfflineUtilityCheck() {
        TapMindAgentService.runOfflineUtilityAction(getApplication())
    }

    fun saveGuardianContact(name: String, phone: String) {
        val outcome = runCatching {
            TapMindUtilityEngine.saveSosContact(getApplication(), name, phone)
        }.getOrNull()
        if (outcome == null) {
            AgentRuntimeState.update {
                it.copy(lastBandHubFeedback = "⚠️ Contact सेव करते समय समस्या आई — कृपया दोबारा कोशिश करें।")
            }
            return
        }
        _sosContacts.value = outcome.contacts
        _sosSaveStatus.value = outcome.status
        val primary = outcome.contacts.firstOrNull()
        _guardianName.value = primary?.name.orEmpty()
        _guardianPhone.value = primary?.phone.orEmpty()

        val feedback = when (outcome.status) {
            SosSaveStatus.SAVED ->
                "✅ Saved Permanently on Phone Storage! ${outcome.targetContact?.name} (${outcome.targetContact?.phone}) • कुल ${outcome.contacts.size} SOS कॉन्टैक्ट सुरक्षित।"
            SosSaveStatus.ALREADY_SAVED ->
                "ℹ️ Already Saved! ${outcome.targetContact?.name} (${outcome.targetContact?.phone}) पहले से SOS लिस्ट में सेव है।"
            SosSaveStatus.INVALID ->
                "⚠️ कृपया Guardian का वैध फ़ोन नंबर डालें।"
        }
        AgentRuntimeState.update { it.copy(lastBandHubFeedback = feedback) }
    }

    fun removeSosContact(phone: String) {
        val updated = TapMindUtilityEngine.removeSosContact(getApplication(), phone)
        _sosContacts.value = updated
        _sosSaveStatus.value = null
        val primary = updated.firstOrNull()
        _guardianName.value = primary?.name.orEmpty()
        _guardianPhone.value = primary?.phone.orEmpty()
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "🗑️ SOS कॉन्टैक्ट हटाया गया • बचे हुए कॉन्टैक्ट: ${updated.size}")
        }
    }

    fun setPrimarySosContact(phone: String) {
        val updated = TapMindUtilityEngine.setPrimarySosContact(getApplication(), phone)
        _sosContacts.value = updated
        val primary = updated.firstOrNull()
        _guardianName.value = primary?.name.orEmpty()
        _guardianPhone.value = primary?.phone.orEmpty()
        if (primary != null) {
            AgentRuntimeState.update {
                it.copy(
                    lastBandHubFeedback = "⭐ Primary SOS Contact सेट हुआ: ${primary.name} (${primary.phone}) — अब 1-tap SOS सीधा इसी नंबर पर जाएगा।"
                )
            }
        }
    }

    fun resetSosSaveStatus() {
        _sosSaveStatus.value = null
    }

    fun triggerEmergencySos(
        activityContext: Context = getApplication(),
        targetPhone: String? = null,
        channel: SosChannel = SosChannel.SMS
    ) {
        if (_isDispatchingSos.value) return
        viewModelScope.launch {
            _isDispatchingSos.value = true
            try {
                val channelLabel = if (channel == SosChannel.WHATSAPP) "WhatsApp" else "Messages"
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = "📍 Live Exact GPS लोकेशन लॉक हो रही है...",
                        activeActionBadge = "SOS GPS 📡",
                        lastBandHubFeedback = "📡 Live Exact GPS लोकेशन फेच हो रही है — अभी $channelLabel खुल रहा है..."
                    )
                }
                val result = TapMindUtilityEngine.dispatchEmergencySosSuspend(
                    context = activityContext,
                    targetPhoneOverride = targetPhone,
                    channel = channel
                )
                AgentRuntimeState.update {
                    it.copy(
                        liveStatusLine = result.spokenHindi,
                        activeActionBadge = "SOS 🚨",
                        lastBandHubFeedback = result.displaySummary
                    )
                }
                if (result.guardianPhone.isBlank() || !result.launchedSmsComposer) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(activityContext, result.displaySummary, Toast.LENGTH_LONG).show()
                    }
                }
                TapMindAgentService.speakStrictlyOnBand(
                    context = getApplication(),
                    text = result.spokenHindi,
                    languageTag = "hi-IN"
                )
            } finally {
                _isDispatchingSos.value = false
            }
        }
    }

    // Strictly separated Chat Sessions (Task vs Normal)
    fun startNewChat() {
        val isNormal = AgentRuntimeState.state.value.activeAppMode == TapMindAppMode.NORMAL_MODE
        startNewChatForMode(isNormal = isNormal)
    }

    fun startNewChatForMode(isNormal: Boolean) {
        viewModelScope.launch {
            if (isNormal) {
                repository.startNewNormalChatSession("New Normal AI Chat")
            } else {
                repository.startNewChatSession("New Task Chat")
            }
        }
    }

    fun switchToChatSession(sessionId: Long) {
        viewModelScope.launch {
            repository.switchToChatSession(sessionId)
        }
    }

    fun deleteChatSession(sessionId: Long) {
        viewModelScope.launch {
            repository.deleteChatSession(sessionId)
        }
    }

    private fun normalizeDraftForGroq(draftConfig: AiProviderConfig): AiProviderConfig {
        val cleanedCustom = draftConfig.customBaseUrlProfile
            .sanitizedForPersistence(forGeminiTask = false, allowGeminiModels = true)
            .let { prof ->
                prof.copy(
                    baseUrl = AiProviderConfigStore.normalizeBaseUrl(
                        prof.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL },
                        fallback = AiProviderConfig.CUSTOM_BASE_URL
                    )
                )
            }
        val cleanedGemini = draftConfig.geminiTaskProfile.sanitizedForPersistence(forGeminiTask = true)
        val cleanedPlanCustom = draftConfig.planCustomBaseUrlProfile
            .sanitizedForPersistence(forGeminiTask = false, allowGeminiModels = true)
            .let { prof ->
                prof.copy(
                    baseUrl = AiProviderConfigStore.normalizeBaseUrl(
                        prof.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL },
                        fallback = AiProviderConfig.CUSTOM_BASE_URL
                    )
                )
            }
        return draftConfig.copy(
            mode = AiProviderMode.CUSTOM_BASE_URL,
            customBaseUrlProfile = cleanedCustom,
            geminiTaskProfile = cleanedGemini,
            planModeProviderType = com.example.ai.PlanModeProviderType.CUSTOM_BASE_URL,
            planCustomBaseUrlProfile = cleanedPlanCustom
        )
    }

    fun fetchPlanCustomBaseUrlModels(draftConfig: AiProviderConfig) {
        modelFetchJob?.cancel()
        val fetchEpoch = configMutationEpoch.get()
        modelFetchJob = viewModelScope.launch {
            val normalizedDraft = normalizeDraftForGroq(draftConfig)
            val baseUrl = normalizedDraft.planCustomBaseUrlProfile.baseUrl
                .ifBlank { AiProviderConfig.CUSTOM_BASE_URL }
            val keys = normalizedDraft.planCustomBaseUrlProfile.apiKeys
            _isFetchingModels.value = true
            _providerStatusMessage.value = "Fetching live models from Plan Mode Base URL ($baseUrl)..."
            val result = com.example.ai.TapMindDirectAiFallback.fetchModelsForEndpoint(
                baseUrl = baseUrl,
                apiKeys = keys,
                selectedKeyIndex = normalizedDraft.planCustomBaseUrlProfile.selectedKeyIndex,
                filterGroqChatOnly = false
            )
            if (fetchEpoch != configMutationEpoch.get()) {
                _isFetchingModels.value = false
                return@launch
            }
            result.onSuccess { fetchRes ->
                val liveModels = fetchRes.models
                val chosenModel = normalizedDraft.planCustomBaseUrlProfile.selectedModel
                    .takeIf { sel -> sel.isNotBlank() && liveModels.any { it.equals(sel, ignoreCase = true) } }
                    ?: liveModels.firstOrNull().orEmpty()
                _planCustomFetchedModels.value = liveModels
                AiProviderConfigStore.updatePlanCustomModelsCacheSafely(
                    context = getApplication(),
                    fetchedModels = liveModels,
                    baseUrl = baseUrl,
                    activeKeyIndex = fetchRes.activeKeyIndex,
                    preferredSelectedModelIfBlank = chosenModel
                )
                _providerStatusMessage.value = "✅ Plan Mode Base URL: ${chosenModel.ifBlank { "Auto" }} (${liveModels.size} live models, ${fetchRes.latencyMs}ms)"
            }.onFailure { err ->
                _providerStatusMessage.value = "Could not fetch Plan Mode Base URL models: ${err.message ?: "Check Base URL or internet"}"
            }
            _isFetchingModels.value = false
        }
    }

    fun fetchModelsForDraft(
        draftConfig: AiProviderConfig,
        targetMode: AiProviderMode = AiProviderMode.CUSTOM_BASE_URL
    ) {
        if (targetMode == AiProviderMode.GEMINI_PLAN_MODE) {
            fetchPlanCustomBaseUrlModels(draftConfig)
            return
        }
        modelFetchJob?.cancel()
        val fetchEpoch = configMutationEpoch.get()
        modelFetchJob = viewModelScope.launch {
            val normalizedDraft = normalizeDraftForGroq(draftConfig)
            val baseUrl = normalizedDraft.customBaseUrlProfile.baseUrl
                .ifBlank { AiProviderConfig.CUSTOM_BASE_URL }
            val keys = normalizedDraft.customBaseUrlProfile.apiKeys
            _isFetchingModels.value = true
            _providerStatusMessage.value = "Fetching live models from $baseUrl..."
            val result = com.example.ai.TapMindDirectAiFallback.fetchModelsForEndpoint(
                baseUrl = baseUrl,
                apiKeys = keys,
                selectedKeyIndex = normalizedDraft.customBaseUrlProfile.selectedKeyIndex,
                filterGroqChatOnly = false
            )
            if (fetchEpoch != configMutationEpoch.get()) {
                _isFetchingModels.value = false
                return@launch
            }
            result.onSuccess { fetchRes ->
                val liveModels = fetchRes.models
                _fetchedModelsByProvider.value = _fetchedModelsByProvider.value + (AiProviderMode.CUSTOM_BASE_URL to liveModels)
                AiProviderConfigStore.updateFetchedModelsCacheSafely(
                    context = getApplication(),
                    targetMode = AiProviderMode.CUSTOM_BASE_URL,
                    fetchedModels = liveModels,
                    activeKeyIndex = fetchRes.activeKeyIndex,
                    preferredSelectedModelIfBlank = normalizedDraft.customBaseUrlProfile.selectedModel.trim()
                        .ifBlank { liveModels.firstOrNull().orEmpty() }
                )
                val latest = AiProviderConfigStore.current()
                AgentRuntimeState.update {
                    it.copy(
                        activeModel = latest.shortBadgeLabel(),
                        normalLiveWsModel = latest.selectedModel
                    )
                }
                _providerStatusMessage.value = "✅ Loaded ${liveModels.size} live models from $baseUrl (${fetchRes.latencyMs}ms)"
            }.onFailure { err ->
                _providerStatusMessage.value = "Could not fetch models from $baseUrl: ${err.message ?: "Check Base URL or internet"}"
            }
            _isFetchingModels.value = false
        }
    }

    fun saveProviderConfigAndRunDirect(newConfig: AiProviderConfig) {
        val normalizedConfig = normalizeDraftForGroq(newConfig)
        val saveEpoch = configMutationEpoch.incrementAndGet()
        modelFetchJob?.cancel()

        AiProviderConfigStore.updateAndSave(
            context = getApplication(),
            newConfig = normalizedConfig,
            synchronousCommit = true
        )
        SuperAvonAiClient.invalidateModelCache()
        val savedCfg = AiProviderConfigStore.current()
        val activeModelId = savedCfg.selectedModel.trim()
        AgentRuntimeState.update {
            it.copy(
                activeModel = savedCfg.shortBadgeLabel(),
                normalLiveWsModel = activeModelId
            )
        }
        TapMindAgentService.notifyProviderConfigUpdated(getApplication())

        val hasGeminiKey = savedCfg.geminiTaskProfile.primaryApiKey().isNotBlank()
        planModelFetchJob?.cancel()
        val planUrl = savedCfg.planCustomBaseUrlProfile.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL }
        planModelFetchJob = viewModelScope.launch(Dispatchers.IO) {
            val urlRes = com.example.ai.TapMindDirectAiFallback.fetchModelsForEndpoint(
                baseUrl = planUrl,
                apiKeys = savedCfg.planCustomBaseUrlProfile.apiKeys,
                selectedKeyIndex = savedCfg.planCustomBaseUrlProfile.selectedKeyIndex,
                filterGroqChatOnly = false
            ).getOrNull()
            if (urlRes != null && saveEpoch == configMutationEpoch.get()) {
                val liveModels = urlRes.models
                val selNow = savedCfg.planCustomBaseUrlProfile.selectedModel.trim()
                val finalModel = selNow.takeIf { sel -> sel.isNotBlank() && liveModels.any { it.equals(sel, ignoreCase = true) } }
                    ?: liveModels.firstOrNull().orEmpty()
                AiProviderConfigStore.updatePlanCustomModelsCacheSafely(
                    context = getApplication(),
                    fetchedModels = liveModels,
                    baseUrl = planUrl,
                    activeKeyIndex = urlRes.activeKeyIndex,
                    preferredSelectedModelIfBlank = finalModel
                )
                _planCustomFetchedModels.value = liveModels
            }
        }

        val baseUrl = savedCfg.customBaseUrlProfile.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL }
        _providerStatusMessage.value = if (activeModelId.isNotBlank()) {
            "✅ Saved Base URL ($activeModelId) — refreshing live models..."
        } else {
            "✅ Saved Base URL — fetching live models..."
        }
        modelFetchJob = viewModelScope.launch(Dispatchers.IO) {
            _isFetchingModels.value = true
            val result = com.example.ai.TapMindDirectAiFallback.fetchModelsForEndpoint(
                baseUrl = baseUrl,
                apiKeys = savedCfg.customBaseUrlProfile.apiKeys,
                selectedKeyIndex = savedCfg.customBaseUrlProfile.selectedKeyIndex,
                filterGroqChatOnly = false
            )
            if (saveEpoch != configMutationEpoch.get()) {
                _isFetchingModels.value = false
                return@launch
            }
            result.onSuccess { fetchRes ->
                val liveModels = fetchRes.models
                val preservedModel = savedCfg.customBaseUrlProfile.selectedModel.trim()
                    .ifBlank { liveModels.firstOrNull().orEmpty() }
                AiProviderConfigStore.updateFetchedModelsCacheSafely(
                    context = getApplication(),
                    targetMode = AiProviderMode.CUSTOM_BASE_URL,
                    fetchedModels = liveModels,
                    activeKeyIndex = fetchRes.activeKeyIndex,
                    preferredSelectedModelIfBlank = preservedModel
                )
                val uiModels = if (preservedModel.isNotBlank() && liveModels.none { it == preservedModel }) {
                    listOf(preservedModel) + liveModels
                } else {
                    liveModels
                }
                _fetchedModelsByProvider.value = _fetchedModelsByProvider.value + (AiProviderMode.CUSTOM_BASE_URL to uiModels)
                val updatedNow = AiProviderConfigStore.current()
                AgentRuntimeState.update {
                    it.copy(
                        activeModel = updatedNow.shortBadgeLabel(),
                        normalLiveWsModel = updatedNow.selectedModel
                    )
                }
                val geminiNote = if (hasGeminiKey) "Task: Gemini Live 1 ✓ • " else ""
                _providerStatusMessage.value = "✅ ${geminiNote}Normal/Plan Base URL: ${updatedNow.selectedModel} (${liveModels.size} live models, ${fetchRes.latencyMs}ms)"
            }.onFailure { err ->
                _providerStatusMessage.value = "Saved Base URL${if (activeModelId.isNotBlank()) " ($activeModelId)" else ""}, model fetch failed: ${err.message ?: "Check Base URL"}"
            }
            _isFetchingModels.value = false
        }
    }

    fun reloadPreloadedGroqKey(): String? {
        val result = AiProviderConfigStore.reloadPreloadedKey(getApplication())
        return result.fold(
            onSuccess = { reloadedCfg ->
                SuperAvonAiClient.invalidateModelCache()
                AgentRuntimeState.update { it.copy(activeModel = reloadedCfg.shortBadgeLabel()) }
                TapMindAgentService.notifyProviderConfigUpdated(getApplication())
                _providerStatusMessage.value = "🔄 Preloaded Groq key restored to Slot #1!"
                fetchModelsForDraft(reloadedCfg, AiProviderMode.GROQ_API)
                reloadedCfg.groqProfile.primaryApiKey()
            },
            onFailure = { err ->
                _providerStatusMessage.value = "⚠️ ${err.message ?: "Preloaded Groq key unavailable."}"
                null
            }
        )
    }

    fun reloadPreloadedGeminiKey(): String? {
        val result = AiProviderConfigStore.reloadPreloadedGeminiKey(getApplication())
        return result.fold(
            onSuccess = { reloadedCfg ->
                TapMindAgentService.notifyProviderConfigUpdated(getApplication())
                _providerStatusMessage.value = "🔄 Preloaded Gemini Live 1 key restored to Execute Vault Slot #1!"
                reloadedCfg.geminiTaskProfile.primaryApiKey()
            },
            onFailure = { err ->
                _providerStatusMessage.value = "⚠️ ${err.message ?: "Preloaded Gemini key unavailable."}"
                null
            }
        )
    }

    fun reloadPreloadedPlanGeminiKey(): String? {
        val result = AiProviderConfigStore.reloadPreloadedPlanGeminiKey(getApplication())
        return result.fold(
            onSuccess = { reloadedCfg ->
                TapMindAgentService.notifyProviderConfigUpdated(getApplication())
                _providerStatusMessage.value = "🔄 Preloaded Gemini key restored to Plan Mode Flash Vault Slot #1!"
                fetchModelsForDraft(reloadedCfg, AiProviderMode.GEMINI_PLAN_MODE)
                reloadedCfg.geminiPlanProfile.primaryApiKey()
            },
            onFailure = { err ->
                _providerStatusMessage.value = "⚠️ ${err.message ?: "Preloaded Plan Mode Gemini key unavailable."}"
                null
            }
        )
    }

    fun reloadPreloadedGeminiNormalKey(): String? {
        val result = AiProviderConfigStore.reloadPreloadedGeminiNormalKey(getApplication())
        return result.fold(
            onSuccess = { reloadedCfg ->
                SuperAvonAiClient.invalidateModelCache()
                AgentRuntimeState.update { it.copy(activeModel = reloadedCfg.shortBadgeLabel()) }
                TapMindAgentService.notifyProviderConfigUpdated(getApplication())
                _providerStatusMessage.value = "🔄 Preloaded Gemini key restored to Normal AI Gemini Vault Slot #1!"
                fetchModelsForDraft(reloadedCfg, AiProviderMode.GEMINI_API)
                reloadedCfg.geminiNormalProfile.primaryApiKey()
            },
            onFailure = { err ->
                _providerStatusMessage.value = "⚠️ ${err.message ?: "Preloaded Normal Gemini key unavailable."}"
                null
            }
        )
    }

    fun clearProviderStatusMessage() {
        _providerStatusMessage.value = ""
    }

    fun updateInputText(newText: String) {
        _inputText.value = newText
    }

    private fun loadSkippedPermissionIds(): Set<String> {
        return runCatching {
            permissionPrefs.getStringSet(KEY_SKIPPED_GATE_PERMS, emptySet())?.toSet() ?: emptySet()
        }.getOrDefault(emptySet())
    }

    private fun saveSkippedPermissionIds(ids: Set<String>) {
        _skippedPermissionIds.value = ids
        runCatching {
            permissionPrefs.edit().putStringSet(KEY_SKIPPED_GATE_PERMS, ids.toSet()).apply()
        }
    }

    fun skipPermission(permissionId: String) {
        if (permissionId.isBlank()) return
        saveSkippedPermissionIds(_skippedPermissionIds.value + permissionId)
    }

    fun skipAllRemainingPermissions() {
        val currentMissing = _permissionStatus.value.missingPermissionIds
        saveSkippedPermissionIds(_skippedPermissionIds.value + currentMissing)
    }

    fun reopenPermissionSetupGate() {
        saveSkippedPermissionIds(emptySet())
        refreshPermissions(scheduleFollowUpRecheck = true)
    }

    fun refreshPermissions(scheduleFollowUpRecheck: Boolean = false) {
        permissionRecheckJob?.cancel()
        permissionRecheckJob = viewModelScope.launch(Dispatchers.IO) {
            val delaysMs = if (scheduleFollowUpRecheck) listOf(0L, 300L, 900L) else listOf(0L)
            for (waitMs in delaysMs) {
                if (waitMs > 0L) delay(waitMs)
                val report = runCatching {
                    PermissionUtils.checkAllPermissions(getApplication())
                }.getOrNull() ?: continue
                bandManager.refreshState()
                withContext(Dispatchers.Main) {
                    _permissionStatus.value = report
                    val currentSkipped = _skippedPermissionIds.value
                    val prunedSkipped = currentSkipped.intersect(report.missingPermissionIds)
                    if (prunedSkipped != currentSkipped) {
                        saveSkippedPermissionIds(prunedSkipped)
                    }
                    val live = AgentRuntimeState.state.value
                    if (report.isMicrophoneEnabled &&
                        live.activationMode == BandActivationMode.WAKE_WORD &&
                        live.isHeyMindWakeWordEnabled &&
                        !live.isWakeWordListening &&
                        !live.isActiveOrPaused
                    ) {
                        syncHeyMindWakeWord()
                    }
                }
            }
        }
    }

    fun syncHeyMindWakeWord() {
        TapMindAgentService.ensureWakeWordServiceAlive(getApplication())
    }

    companion object {
        private const val PERMISSION_PREFS_NAME = "tapmind_permission_prefs"
        private const val KEY_SKIPPED_GATE_PERMS = "skipped_gate_permission_ids"
    }

    /**
     * Enforces strict device verification, intercepts exact named offline commands before AI,
     * and routes commands to Normal AI or Task Mode matching the active UI tab cleanly.
     */
    fun sendUnifiedCommand(
        customCommand: String? = null,
        @Suppress("UNUSED_PARAMETER") fromVoice: Boolean = false,
        preferNormalMode: Boolean? = null
    ) {
        val textToSend = (customCommand ?: _inputText.value).trim()
        if (textToSend.isBlank()) return
        if (customCommand == null) {
            _inputText.value = ""
        }
        val matchedUtility = TapMindUtilityEngine.matchLocalUtilityCommand(getApplication(), textToSend)
        when (matchedUtility) {
            com.example.band.LocalUtilityMatch.SwitchToNormalMode -> {
                selectAppMode(TapMindAppMode.NORMAL_MODE)
                return
            }
            com.example.band.LocalUtilityMatch.SwitchToPlanMode,
            com.example.band.LocalUtilityMatch.SwitchToExecuteMode -> {
                if (!isTaskModeUnlocked()) {
                    postHardwareLockedChatFeedback(textToSend = textToSend, isNormalMode = false)
                    return
                }
                selectAppMode(TapMindAppMode.TASK_MODE)
                setTaskSubMode(TaskSubMode.EXECUTE_MODE)
                return
            }
            else -> Unit
        }

        val targetNormal = when {
            preferNormalMode != null -> preferNormalMode
            matchedUtility != null -> true
            else -> AgentRuntimeState.state.value.activeAppMode != TapMindAppMode.TASK_MODE
        }

        val unlockedForTarget = if (targetNormal) {
            isNormalModeUnlocked()
        } else {
            isTaskModeUnlocked()
        }
        if (!unlockedForTarget) {
            postHardwareLockedChatFeedback(textToSend = textToSend, isNormalMode = targetNormal)
            return
        }

        if (matchedUtility != null) {
            sendNormalAiMessage(textToSend)
            return
        }

        if (targetNormal) {
            sendNormalAiMessage(textToSend)
        } else {
            sendCommandAndStartBot(textToSend)
        }
    }

    private fun postHardwareLockedChatFeedback(textToSend: String, isNormalMode: Boolean) {
        val lockShort = "🔒 Unverified Device — Connect ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})."
        val lockChatBody = "🔒 Hardware Lock Active: ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC}) connect karein — phone speaker locked hai."
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = lockShort)
        }
        viewModelScope.launch {
            if (isNormalMode) {
                repository.ensureActiveNormalSessionInitialized()
                repository.addNormalUserMessage(textToSend)
                repository.addNormalSystemMessage(text = lockChatBody, badge = "UNVERIFIED 🔒")
            } else {
                val currentSession = taskSessions.value.firstOrNull { it.id == activeTaskSessionId.value }
                if (currentSession?.isTaskCompleted == true) {
                    repository.startNewChatSession("New Task Chat")
                } else {
                    repository.ensureActiveSessionInitialized()
                }
                repository.addUserMessage(textToSend)
                repository.addSystemMessage(text = lockChatBody, badge = "UNVERIFIED 🔒")
            }
        }
    }

    fun sendNormalAiMessage(customPrompt: String? = null) {
        val textToSend = (customPrompt ?: _inputText.value).trim()
        if (textToSend.isBlank()) return
        if (customPrompt == null) {
            _inputText.value = ""
        }
        if (!isNormalModeUnlocked()) {
            postHardwareLockedChatFeedback(textToSend = textToSend, isNormalMode = true)
            return
        }

        viewModelScope.launch {
            repository.ensureActiveNormalSessionInitialized()
            repository.addNormalUserMessage(textToSend)
            TapMindAgentService.sendNormalAiPrompt(getApplication(), textToSend)
        }
    }

    fun triggerNormalVoiceTurn() {
        if (!isNormalModeUnlocked()) {
            AgentRuntimeState.update {
                it.copy(
                    lastBandHubFeedback = "🔒 Unverified Device — Connect ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})."
                )
            }
            return
        }
        TapMindAgentService.triggerNormalVoiceListen(getApplication())
    }

    fun sendCommandAndStartBot(customCommand: String? = null) {
        val textToSend = (customCommand ?: _inputText.value).trim()
        if (textToSend.isBlank()) return

        if (customCommand == null) {
            _inputText.value = ""
        }
        if (!isTaskModeUnlocked()) {
            postHardwareLockedChatFeedback(textToSend = textToSend, isNormalMode = false)
            return
        }

        val matchedUtility = TapMindUtilityEngine.matchLocalUtilityCommand(getApplication(), textToSend)
        if (matchedUtility != null) {
            when (matchedUtility) {
                com.example.band.LocalUtilityMatch.SwitchToNormalMode -> {
                    selectAppMode(TapMindAppMode.NORMAL_MODE)
                }
                com.example.band.LocalUtilityMatch.SwitchToPlanMode,
                com.example.band.LocalUtilityMatch.SwitchToExecuteMode -> {
                    selectAppMode(TapMindAppMode.TASK_MODE)
                }
                else -> sendNormalAiMessage(textToSend)
            }
            return
        }

        refreshPermissions()

        viewModelScope.launch {
            val currentSession = taskSessions.value.firstOrNull { it.id == activeTaskSessionId.value }
            if (currentSession?.isTaskCompleted == true) {
                repository.startNewChatSession("New Task Chat")
            } else {
                repository.ensureActiveSessionInitialized()
            }
            lastTypedTaskCommand = textToSend
            lastTypedTaskCommandAtMs = System.currentTimeMillis()
            repository.addUserMessage(textToSend)
            AgentRuntimeState.setActiveAppMode(getApplication(), TapMindAppMode.TASK_MODE)
            AgentRuntimeState.setTaskSubMode(getApplication(), TaskSubMode.EXECUTE_MODE)
            val app = getApplication<Application>()
            val deepX = getSharedDeepXOrNull(createIfMissing = true)
            if (deepX != null) {
                val (backend, voiceEngine) = deepX
                JarvisPolicy.wake(app)
                AgentPrefs.setAiConsentAccepted(app, true)
                AgentPrefs.setMode(app, AgentMode.ACT)
                McpState.setMode(AgentMode.ACT)
                if (PermissionUtils.isMicrophonePermissionGranted(app) && !deepXTaskVoiceManuallyPaused) {
                    ensureDeepXTaskVoiceActive()
                }
                if (TapMindAgentService.shouldDelegateToTapMindCore(textToSend)) {
                    TapMindAgentService.startOrCoordinateTaskFromDeepX(
                        context = app,
                        userCommand = textToSend,
                        fromVoice = false
                    )
                } else {
                    withContext(Dispatchers.IO) {
                        JarvisCommandRouter.handle(
                            context = app,
                            backend = backend,
                            rawText = textToSend,
                            source = "chat",
                            callbacks = object : JarvisCommandRouter.Callbacks {
                                override val speakReply: Boolean
                                    get() = !McpState.callMuted.value && !AgentRuntimeState.state.value.isVoiceMuted
                                override fun onBargeIn() {
                                    voiceEngine.bargeIn()
                                }
                                override fun onSpeak(text: String, fastLocal: Boolean) {
                                    if (speakReply && DeepXBandSpeakerGate.isAuthorizedBandConnected(app)) {
                                        voiceEngine.speak(text, fastLocal = fastLocal)
                                    }
                                }
                                override fun onEnqueueSpeak(text: String, fastLocal: Boolean) {
                                    if (speakReply && DeepXBandSpeakerGate.isAuthorizedBandConnected(app)) {
                                        voiceEngine.enqueueSpeak(text, fastLocal = fastLocal)
                                    }
                                }
                            },
                            finalTranscript = true
                        )
                    }
                }
            } else {
                TapMindAgentService.startOrCoordinateTaskFromDeepX(
                    context = app,
                    userCommand = textToSend,
                    fromVoice = false
                )
            }
        }
    }

    fun pauseAgent() {
        TapMindAgentService.sendControlAction(getApplication(), TapMindAgentService.ACTION_PAUSE)
    }

    fun resumeAgent() {
        TapMindAgentService.sendControlAction(getApplication(), TapMindAgentService.ACTION_RESUME)
    }

    fun stopAgent() {
        TapMindAgentService.sendControlAction(getApplication(), TapMindAgentService.ACTION_STOP)
    }

    fun stopActiveAiAndDisconnect(isNormalTab: Boolean) {
        if (!isNormalTab) {
            PlaybackControl.stopNow()
            McpState.cancelQueuedWork()
            SkydiveAccessibilityService.bumpEpoch("task_stop_button", isUserTakeover = true)
            getSharedDeepXOrNull(createIfMissing = false)?.second?.bargeIn()
        }
        TapMindAgentService.stopAndDisconnectActiveSession(getApplication(), isNormalTab = isNormalTab)
    }

    fun triggerVoiceListenNow() {
        val live = AgentRuntimeState.state.value
        if (live.activeAppMode == TapMindAppMode.NORMAL_MODE) {
            triggerNormalVoiceTurn()
        } else {
            if (!isTaskModeUnlocked()) {
                AgentRuntimeState.update {
                    it.copy(
                        lastBandHubFeedback = "🔒 Unverified Device — Connect ${TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME} (${TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC})."
                    )
                }
                return
            }
            ensureDeepXTaskVoiceActive(forceResume = true)
        }
    }

    fun toggleVoiceMute() {
        TapMindAgentService.sendControlAction(getApplication(), TapMindAgentService.ACTION_TOGGLE_MUTE)
    }

    fun toggleHeyMindWakeWord() {
        TapMindAgentService.sendControlAction(getApplication(), TapMindAgentService.ACTION_TOGGLE_WAKE_WORD)
    }

    fun submitUpfrontInputs(fieldValues: Map<String, String>) {
        TapMindAgentService.submitUpfrontRequiredFields(getApplication(), fieldValues)
    }

    fun toggleSpeakMessageWithGeminiMaleVoice(messageId: Long, messageText: String) {
        maleVoiceTtsEngine.toggleSpeakMessage(messageId = messageId, rawText = messageText)
    }

    fun stopMessageVoicePlayback() {
        maleVoiceTtsEngine.stopSpeaking()
    }

    override fun onCleared() {
        maleVoiceTtsEngine.stopSpeaking()
        super.onCleared()
    }

    fun clearHistory() {
        viewModelScope.launch {
            repository.clearHistory()
        }
    }

    // ===== IN-APP BACKGROUND MUSIC PLAYER & OFFLINE LIBRARY =====
    fun searchMusic(query: String) {
        viewModelScope.launch {
            musicPlayer.searchTracks(query = query, forceOnline = true)
        }
    }

    fun playMusicTrack(track: TapMindMusicTrack, queue: List<TapMindMusicTrack>) {
        viewModelScope.launch {
            musicPlayer.playTrack(track = track, queueOverride = queue)
        }
    }

    fun toggleMusicPlayPause() {
        musicPlayer.togglePlayPause()
    }

    fun musicNext() {
        viewModelScope.launch {
            musicPlayer.nextTrack(fromAutoAdvance = false)
        }
    }

    fun musicPrevious() {
        viewModelScope.launch {
            musicPlayer.previousTrack()
        }
    }

    fun musicSeekTo(positionMs: Long) {
        musicPlayer.seekTo(positionMs)
    }

    fun musicStop() {
        musicPlayer.stop()
    }

    fun toggleMusicShuffle() {
        musicPlayer.toggleShuffle()
    }

    fun cycleMusicRepeat() {
        musicPlayer.cycleRepeatMode()
    }

    fun downloadMusicTrack(track: TapMindMusicTrack) {
        viewModelScope.launch {
            musicPlayer.downloadTrackOffline(track)
        }
    }

    fun deleteOfflineMusicTrack(trackId: String) {
        viewModelScope.launch {
            musicPlayer.deleteOfflineTrack(trackId)
        }
    }

    fun importLocalAudioUri(uri: Uri) {
        viewModelScope.launch {
            val res = musicPlayer.importLocalAudioFromUri(uri)
            res.onSuccess { imported ->
                musicPlayer.playTrack(imported, listOf(imported) + musicState.value.offlineTracks)
            }
        }
    }

    fun setCustomMusicBaseUrl(rawUrl: String) {
        musicPlayer.setCustomMusicBaseUrl(rawUrl)
    }

    // ===== SELECTIVE BACKGROUND VIRTUAL BROWSER =====
    fun attachVirtualBrowserView(container: android.widget.FrameLayout) {
        virtualBrowser.attachToLiveContainer(container)
    }

    fun detachVirtualBrowserView(container: android.widget.FrameLayout) {
        virtualBrowser.detachLiveContainer(container)
    }

    fun virtualBrowserBack() {
        virtualBrowser.goBackFromUi()
    }

    fun virtualBrowserReload() {
        virtualBrowser.reloadFromUi()
    }

    fun closeVirtualBrowser() {
        virtualBrowser.closeSession()
    }
}
