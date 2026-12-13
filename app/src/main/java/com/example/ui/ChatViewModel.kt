package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.agent.AgentLiveState
import com.example.agent.AgentRuntimeState
import com.example.agent.BandActivationMode
import com.example.agent.LectureMicSource
import com.example.agent.SavedDocumentRecord
import com.example.agent.PermissionStatusReport
import com.example.agent.PermissionUtils
import com.example.agent.TapMindAgentService
import com.example.agent.TapMindAppMode
import com.example.agent.TranslatorDirection
import com.example.ai.AiProviderConfig
import com.example.ai.AiProviderConfigStore
import com.example.ai.AiProviderMode
import com.example.ai.GeminiMaleVoiceTtsEngine
import com.example.ai.MaleVoicePlaybackState
import com.example.ai.SuperAvonAiClient
import com.example.band.BluetoothBandState
import com.example.band.TapMindBluetoothBandManager
import com.example.band.TapMindUtilityEngine
import com.example.data.ChatMessageEntity
import com.example.data.ChatRepository
import com.example.data.ChatSessionEntity
import com.example.data.LectureNoteEntity
import com.example.data.NormalMemoryEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ChatViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = ChatRepository.getInstance(application)
    private val bandManager = TapMindBluetoothBandManager.getInstance(application)
    private val maleVoiceTtsEngine = GeminiMaleVoiceTtsEngine.getInstance(application)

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

    val bandState: StateFlow<BluetoothBandState> = bandManager.state

    val maleVoiceState: StateFlow<MaleVoicePlaybackState> = maleVoiceTtsEngine.state

    val providerConfig: StateFlow<AiProviderConfig> = AiProviderConfigStore.config

    private val _fetchedModelsByProvider = MutableStateFlow<Map<AiProviderMode, List<String>>>(emptyMap())
    val fetchedModelsByProvider: StateFlow<Map<AiProviderMode, List<String>>> = _fetchedModelsByProvider.asStateFlow()

    private val _isFetchingModels = MutableStateFlow(false)
    val isFetchingModels: StateFlow<Boolean> = _isFetchingModels.asStateFlow()

    private val _providerStatusMessage = MutableStateFlow("")
    val providerStatusMessage: StateFlow<String> = _providerStatusMessage.asStateFlow()

    private val _guardianName = MutableStateFlow(TapMindUtilityEngine.getGuardianName(application))
    val guardianName: StateFlow<String> = _guardianName.asStateFlow()

    private val _guardianPhone = MutableStateFlow(TapMindUtilityEngine.getGuardianPhone(application))
    val guardianPhone: StateFlow<String> = _guardianPhone.asStateFlow()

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

    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    init {
        AiProviderConfigStore.init(application)
        val initialCfg = AiProviderConfigStore.current()
        _fetchedModelsByProvider.value = mapOf(
            AiProviderMode.GEMINI_LIVE_WEBSOCKET to initialCfg.geminiProfile.cachedFetchedModels,
            AiProviderMode.GROQ_LIVE_PIPE to initialCfg.groqProfile.cachedFetchedModels
        )
        AgentRuntimeState.ensureVaultLoaded(application)
        bandManager.startMonitoring()
        bandManager.refreshState()
        refreshPermissions()
        if (AgentRuntimeState.state.value.isHeyMindWakeWordEnabled &&
            PermissionUtils.isMicrophonePermissionGranted(application)
        ) {
            TapMindAgentService.sendControlAction(application, TapMindAgentService.ACTION_SYNC_WAKE_WORD)
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                repository.ensureActiveSessionInitialized()
                repository.ensureActiveNormalSessionInitialized()
                val cfg = AiProviderConfigStore.current()
                val fetchedResult = SuperAvonAiClient.fetchAvailableModelsForConfig(cfg)
                val liveModels = fetchedResult.getOrNull().orEmpty()
                if (liveModels.isNotEmpty()) {
                    AiProviderConfigStore.updateProfileCacheAndSave(
                        context = getApplication(),
                        targetMode = cfg.mode,
                        fetchedModels = liveModels
                    )
                    _fetchedModelsByProvider.value = _fetchedModelsByProvider.value + (cfg.mode to liveModels)
                }
                val bestModel = cfg.selectedModel.ifBlank {
                    liveModels.firstOrNull() ?: SuperAvonAiClient.discoverAndSelectBestModel()
                }
                val resolved = AiProviderConfigStore.resolveEndpoint(cfg)
                val badge = when {
                    cfg.selectedModel.isNotBlank() -> cfg.shortBadgeLabel()
                    resolved.useGeminiDirectApiKey -> "Gemini Live API ⚡ • ${bestModel.substringAfterLast('/')}"
                    resolved.useGeminiLiveWebSocket -> "Gemini Live WS ⚡ • $bestModel"
                    resolved.useGroqLivePipe -> "Groq Live Pipe ⚡ • ${bestModel.substringAfterLast('/')}"
                    else -> "${resolved.providerLabel} • $bestModel"
                }
                AgentRuntimeState.update { it.copy(activeModel = badge) }
            }
        }
    }

    // Dual-Mode, Auto-Routing & Persistent Normal Live WebSocket Controls
    fun selectAppMode(mode: TapMindAppMode) {
        AgentRuntimeState.setActiveAppMode(getApplication(), mode)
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
            it.copy(lastBandHubFeedback = "🔒 Authorized Smart Band bound: $name ($address)")
        }
    }

    fun clearAuthorizedBand() {
        bandManager.clearAuthorizedBand()
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "🔓 Smart Band unbound — any paired Bluetooth speaker can now connect.")
        }
    }

    fun setHardwareLockEnabled(enabled: Boolean) {
        bandManager.setHardwareLockEnabled(enabled)
        AgentRuntimeState.update {
            it.copy(
                lastBandHubFeedback = if (enabled) {
                    "🔒 Hardware Lock ON: Normal Band AI & audio strictly locked to authorized Smart Band."
                } else {
                    "🔓 Hardware Lock OFF: Any paired Bluetooth speaker allowed (phone speaker still strictly blocked)."
                }
            )
        }
    }

    fun testBandSpeakerAudio() {
        val st = bandManager.refreshState()
        if (st.isAuthorizedBandConnected) {
            TapMindAgentService.speakStrictlyOnBand(
                context = getApplication(),
                text = "टैपमाइंड स्मार्ट बैंड ऑडियो टेस्ट सफल। आवाज़ सीधे आपके ब्लूटूथ बैंड से आ रही है।",
                languageTag = "hi-IN"
            )
            AgentRuntimeState.update {
                it.copy(lastBandHubFeedback = "🔊 Test Audio sent to ${st.connectedAudioDeviceName.ifBlank { "Smart Band" }} (Phone speaker 100% muted).")
            }
        } else {
            AgentRuntimeState.update {
                it.copy(lastBandHubFeedback = "🔇 Test Blocked Safely: पहले Bluetooth Smart Band (M3) कनेक्ट करें — Phone Speaker कभी नहीं बजेगा!")
            }
        }
    }

    fun saveDocumentToVault(key: String, labelHindi: String, uri: Uri): SavedDocumentRecord? {
        val saved = AgentRuntimeState.saveDocumentToVaultFromUri(
            context = getApplication(),
            key = key,
            labelHindi = labelHindi,
            uri = uri
        )
        AgentRuntimeState.update {
            it.copy(
                lastBandHubFeedback = if (saved != null) {
                    "📄 Document Permanently Saved: ${saved.labelHindi} (${saved.displayName}) — AI अब इसे ऑटो-यूज़ करेगा!"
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

    fun runOfflineUtilityCheck() {
        TapMindAgentService.runOfflineUtilityAction(getApplication())
    }

    fun saveGuardianContact(name: String, phone: String) {
        val cleanName = name.trim()
        val cleanPhone = phone.trim()
        if (cleanPhone.isBlank()) {
            AgentRuntimeState.update {
                it.copy(lastBandHubFeedback = "⚠️ कृपया Guardian का वैध फ़ोन नंबर डालें।")
            }
            return
        }
        TapMindUtilityEngine.saveGuardianContact(getApplication(), cleanName, cleanPhone)
        _guardianName.value = cleanName
        _guardianPhone.value = cleanPhone
        AgentRuntimeState.update {
            it.copy(lastBandHubFeedback = "✅ Emergency SOS Guardian सेव हो गया: ${cleanName.ifBlank { "Guardian" }} ($cleanPhone)")
        }
    }

    fun triggerEmergencySos() {
        TapMindAgentService.triggerEmergencySosAction(getApplication())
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

    private fun autoNormalizeConfigByPastedKey(
        draftConfig: AiProviderConfig,
        targetMode: AiProviderMode
    ): Pair<AiProviderConfig, AiProviderMode> {
        if (targetMode == AiProviderMode.FIREBASE_FREE) {
            return draftConfig.copy(mode = AiProviderMode.FIREBASE_FREE) to AiProviderMode.FIREBASE_FREE
        }
        val activeKeys = draftConfig.profileFor(targetMode).apiKeys.map { it.trim() }.filter { it.isNotBlank() }
        val firstKey = activeKeys.firstOrNull().orEmpty()
        return when {
            targetMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET && firstKey.startsWith("gsk_") -> {
                val movedGroq = draftConfig.groqProfile.copy(
                    apiKeys = (activeKeys + draftConfig.groqProfile.apiKeys).distinct(),
                    selectedKeyIndex = 0
                ).sanitizedForPersistence()
                val cleanedGemini = draftConfig.geminiProfile.copy(
                    apiKeys = draftConfig.geminiProfile.apiKeys.filterNot { it.trim().startsWith("gsk_") }
                ).sanitizedForPersistence()
                draftConfig.copy(
                    mode = AiProviderMode.GROQ_LIVE_PIPE,
                    geminiProfile = cleanedGemini,
                    groqProfile = movedGroq
                ) to AiProviderMode.GROQ_LIVE_PIPE
            }
            targetMode == AiProviderMode.GROQ_LIVE_PIPE && (firstKey.startsWith("AIza") || firstKey.startsWith("AQ.")) -> {
                val movedGemini = draftConfig.geminiProfile.copy(
                    apiKeys = (activeKeys + draftConfig.geminiProfile.apiKeys).distinct(),
                    selectedKeyIndex = 0
                ).sanitizedForPersistence()
                val cleanedGroq = draftConfig.groqProfile.copy(
                    apiKeys = draftConfig.groqProfile.apiKeys.filterNot {
                        val t = it.trim()
                        t.startsWith("AIza") || t.startsWith("AQ.")
                    }
                ).sanitizedForPersistence()
                draftConfig.copy(
                    mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
                    geminiProfile = movedGemini,
                    groqProfile = cleanedGroq
                ) to AiProviderMode.GEMINI_LIVE_WEBSOCKET
            }
            else -> draftConfig.copy(mode = targetMode) to targetMode
        }
    }

    fun fetchModelsForDraft(
        draftConfig: AiProviderConfig,
        targetMode: AiProviderMode = draftConfig.mode
    ) {
        viewModelScope.launch {
            val (scopedDraft, effectiveMode) = autoNormalizeConfigByPastedKey(draftConfig, targetMode)
            val resolved = AiProviderConfigStore.resolveEndpoint(scopedDraft)
            if (effectiveMode == AiProviderMode.FIREBASE_FREE) {
                val builtIn = listOf(
                    com.example.ai.GeminiLiveWebSocketEngine.PRIMARY_LIVE_MODEL,
                    com.example.ai.GeminiLiveWebSocketEngine.FALLBACK_LIVE_MODEL,
                    com.example.ai.GeminiLiveWebSocketEngine.SECONDARY_FALLBACK_LIVE_MODEL,
                    "gemini-4-hydrogen",
                    "gemini-3.8-flash",
                    "gemini-3.5-flash-lite"
                ).distinct().filter { com.example.ai.GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
                _fetchedModelsByProvider.value = _fetchedModelsByProvider.value + (effectiveMode to builtIn)
                val firebaseReady = com.example.ai.TapMindDirectAiFallback.isFirebaseReady(getApplication())
                _providerStatusMessage.value = if (firebaseReady) {
                    "🔥 Firebase Built-in Free ready (0 keys). Live models use WebSocket; standard models use fast stream."
                } else {
                    "⚠️ Firebase config is not bundled in this APK — switch to 'My Gemini Key 🔑' or 'My Groq Key ⚡' to run immediately!"
                }
                return@launch
            }
            if (effectiveMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET && resolved.apiKeys.none { it.isNotBlank() }) {
                _fetchedModelsByProvider.value = _fetchedModelsByProvider.value + (effectiveMode to emptyList())
                _providerStatusMessage.value = "Could not connect Gemini: Add at least one Gemini API key (AIza... or AQ....) above."
                return@launch
            }
            if (effectiveMode == AiProviderMode.GROQ_LIVE_PIPE && resolved.apiKeys.none { it.isNotBlank() }) {
                _fetchedModelsByProvider.value = _fetchedModelsByProvider.value + (effectiveMode to emptyList())
                _providerStatusMessage.value = "Could not connect Groq: Add at least one Groq API key (gsk_...) above."
                return@launch
            }
            _isFetchingModels.value = true
            _providerStatusMessage.value = "Fetching ALL live models from ${resolved.providerLabel} (${resolved.apiKeys.size} key(s))..."
            val result = SuperAvonAiClient.fetchAvailableModelsForConfig(scopedDraft)
            result.onSuccess { rawModels ->
                val models = if (effectiveMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET) {
                    rawModels.filter { com.example.ai.GeminiDirectKeyLiveEngine.isUsableDirectKeyGeminiModel(it) }
                        .ifEmpty { rawModels }
                } else {
                    rawModels
                }
                _fetchedModelsByProvider.value = _fetchedModelsByProvider.value + (effectiveMode to models)
                val persisted = AiProviderConfigStore.current()
                if (persisted.profileFor(effectiveMode).apiKeys == scopedDraft.profileFor(effectiveMode).sanitizedForPersistence().apiKeys) {
                    AiProviderConfigStore.updateProfileCacheAndSave(
                        context = getApplication(),
                        targetMode = effectiveMode,
                        fetchedModels = models
                    )
                }
                val top = models.firstOrNull().orEmpty()
                val liveCount = models.count { com.example.ai.GeminiDirectKeyLiveEngine.isBidiOnlyModel(it) }
                val liveNote = if (liveCount > 0) " • $liveCount Live WS model(s)" else ""
                _providerStatusMessage.value = "✅ Fetched ${models.size} models for ${effectiveMode.displayName}$liveNote (Top: $top)"
            }.onFailure { err ->
                _providerStatusMessage.value = "Could not fetch live models: ${err.message ?: "Check API key or internet"}"
            }
            _isFetchingModels.value = false
        }
    }

    fun saveProviderConfigAndRunDirect(newConfig: AiProviderConfig) {
        val (normalizedConfig, _) = autoNormalizeConfigByPastedKey(newConfig, newConfig.mode)
        AiProviderConfigStore.updateAndSave(getApplication(), normalizedConfig)
        SuperAvonAiClient.invalidateModelCache()
        val savedCfg = AiProviderConfigStore.current()
        val immediateLabel = savedCfg.shortBadgeLabel()
        AgentRuntimeState.update { it.copy(activeModel = immediateLabel) }
        TapMindAgentService.notifyProviderConfigUpdated(getApplication())
        _providerStatusMessage.value = "Saved active root: $immediateLabel"

        viewModelScope.launch(Dispatchers.IO) {
            _isFetchingModels.value = true
            val result = SuperAvonAiClient.fetchAvailableModelsForConfig(savedCfg)
            result.onSuccess { rawModels ->
                val models = when (savedCfg.mode) {
                    AiProviderMode.GEMINI_LIVE_WEBSOCKET ->
                        rawModels.filter { com.example.ai.GeminiDirectKeyLiveEngine.isUsableDirectKeyGeminiModel(it) }
                            .ifEmpty { rawModels }
                    AiProviderMode.FIREBASE_FREE ->
                        rawModels.filter { com.example.ai.GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
                    AiProviderMode.GROQ_LIVE_PIPE -> rawModels
                }
                AiProviderConfigStore.updateProfileCacheAndSave(
                    context = getApplication(),
                    targetMode = savedCfg.mode,
                    fetchedModels = models
                )
                _fetchedModelsByProvider.value = _fetchedModelsByProvider.value + (savedCfg.mode to models)
                val active = if (savedCfg.selectedModel.isNotBlank()) {
                    savedCfg.shortBadgeLabel()
                } else {
                    "${AiProviderConfigStore.detectProviderLabel(savedCfg)} • ${models.firstOrNull()?.substringAfterLast('/').orEmpty()}".trimEnd(' ', '•')
                }
                AgentRuntimeState.update { it.copy(activeModel = active) }
                _providerStatusMessage.value = "✅ Active (${models.size} models): $active"
            }.onFailure { err ->
                _providerStatusMessage.value = "Saved! Could not fetch live models: ${err.message ?: "Check API key"}"
            }
            _isFetchingModels.value = false
        }
    }

    fun clearProviderStatusMessage() {
        _providerStatusMessage.value = ""
    }

    fun updateInputText(newText: String) {
        _inputText.value = newText
    }

    fun refreshPermissions() {
        viewModelScope.launch(Dispatchers.IO) {
            val report = runCatching {
                PermissionUtils.checkAllPermissions(getApplication())
            }.getOrNull() ?: return@launch
            bandManager.refreshState()
            withContext(Dispatchers.Main) {
                _permissionStatus.value = report
                val live = AgentRuntimeState.state.value
                if (report.isMicrophoneEnabled && live.isHeyMindWakeWordEnabled && !live.isWakeWordListening) {
                    syncHeyMindWakeWord()
                }
            }
        }
    }

    fun syncHeyMindWakeWord() {
        TapMindAgentService.sendControlAction(getApplication(), TapMindAgentService.ACTION_SYNC_WAKE_WORD)
    }

    /**
     * Routes the user's message:
     * - When Auto AI Intent Routing is ON (default): AI dynamically classifies Task vs Normal with ZERO hardcoding
     *   and routes strictly to the matching mode & isolated history!
     * - When Auto AI Intent Routing is OFF: strictly uses the explicitly active tab (Task Mode or Normal AI Mode).
     */
    fun sendUnifiedCommand(customCommand: String? = null, fromVoice: Boolean = false) {
        val textToSend = (customCommand ?: _inputText.value).trim()
        if (textToSend.isBlank()) return
        if (customCommand == null) {
            _inputText.value = ""
        }

        val live = AgentRuntimeState.state.value
        if (live.isAutoIntentRoutingEnabled || live.activeAppMode == TapMindAppMode.AUTO_MODE) {
            TapMindAgentService.sendAutoRoutedPrompt(getApplication(), textToSend, fromVoice = fromVoice)
        } else if (live.activeAppMode == TapMindAppMode.NORMAL_MODE) {
            sendNormalAiMessage(textToSend)
        } else {
            sendCommandAndStartBot(textToSend)
        }
    }

    fun sendNormalAiMessage(customPrompt: String? = null) {
        val textToSend = (customPrompt ?: _inputText.value).trim()
        if (textToSend.isBlank()) return
        if (customPrompt == null) {
            _inputText.value = ""
        }
        viewModelScope.launch {
            repository.addNormalUserMessage(textToSend)
            TapMindAgentService.sendNormalAiPrompt(getApplication(), textToSend)
        }
    }

    fun triggerNormalVoiceTurn() {
        TapMindAgentService.triggerNormalVoiceListen(getApplication())
    }

    fun sendCommandAndStartBot(customCommand: String? = null) {
        val textToSend = (customCommand ?: _inputText.value).trim()
        if (textToSend.isBlank()) return

        if (customCommand == null) {
            _inputText.value = ""
        }

        refreshPermissions()

        viewModelScope.launch {
            val currentSession = taskSessions.value.firstOrNull { it.id == activeTaskSessionId.value }
            if (currentSession?.isTaskCompleted == true) {
                repository.startNewChatSession("New Task Chat")
            }
            repository.addUserMessage(textToSend)
            TapMindAgentService.startTask(
                context = getApplication(),
                userCommand = textToSend,
                fromNotification = false
            )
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

    fun triggerVoiceListenNow() {
        val live = AgentRuntimeState.state.value
        if (live.activeAppMode == TapMindAppMode.NORMAL_MODE || live.isAutoIntentRoutingEnabled) {
            triggerNormalVoiceTurn()
        } else {
            TapMindAgentService.sendControlAction(getApplication(), TapMindAgentService.ACTION_VOICE_LISTEN)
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
}
