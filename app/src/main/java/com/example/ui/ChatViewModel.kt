package com.example.ui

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
import com.example.band.SosChannel
import com.example.band.SosContact
import com.example.band.SosSaveStatus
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
            AiProviderMode.GEMINI_LIVE_WEBSOCKET to listOf(AiProviderConfig.LIVE_MODEL_ID)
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
        AgentRuntimeState.update { it.copy(activeModel = "Gemini 4 Live ⚡ WS") }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                repository.ensureActiveSessionInitialized()
                repository.ensureActiveNormalSessionInitialized()
                val cfg = AiProviderConfigStore.current()
                if (cfg.geminiProfile.primaryApiKey().isNotBlank()) {
                    val fetchedResult = SuperAvonAiClient.fetchAvailableModelsForConfig(cfg)
                    val liveModels = fetchedResult.getOrNull().orEmpty().ifEmpty {
                        listOf(AiProviderConfig.LIVE_MODEL_ID)
                    }
                    AiProviderConfigStore.updateProfileCacheAndSave(
                        context = getApplication(),
                        targetMode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
                        fetchedModels = liveModels
                    )
                    _fetchedModelsByProvider.value = mapOf(AiProviderMode.GEMINI_LIVE_WEBSOCKET to liveModels)
                }
                AgentRuntimeState.update { it.copy(activeModel = "Gemini 4 Live ⚡ WS") }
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

    private fun normalizeDraftForGemini4Live(draftConfig: AiProviderConfig): AiProviderConfig {
        val cleanedProfile = draftConfig.geminiProfile.copy(
            selectedModel = AiProviderConfig.LIVE_MODEL_ID,
            cachedFetchedModels = listOf(AiProviderConfig.LIVE_MODEL_ID)
        ).sanitizedForPersistence()
        return AiProviderConfig(
            mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
            geminiProfile = cleanedProfile
        )
    }

    fun fetchModelsForDraft(
        draftConfig: AiProviderConfig,
        @Suppress("UNUSED_PARAMETER") targetMode: AiProviderMode = AiProviderMode.GEMINI_LIVE_WEBSOCKET
    ) {
        viewModelScope.launch {
            val normalizedDraft = normalizeDraftForGemini4Live(draftConfig)
            val resolved = AiProviderConfigStore.resolveEndpoint(normalizedDraft)
            val keys = resolved.apiKeys.filter { it.isNotBlank() }
            if (keys.isEmpty()) {
                _fetchedModelsByProvider.value = mapOf(
                    AiProviderMode.GEMINI_LIVE_WEBSOCKET to listOf(AiProviderConfig.LIVE_MODEL_ID)
                )
                _providerStatusMessage.value = "⚠️ Add at least one Gemini API Key (AIza... or AQ....) above."
                return@launch
            }
            if (keys.any { it.startsWith("gsk_") }) {
                _providerStatusMessage.value = "⚠️ Groq keys (gsk_...) are not supported — paste a Gemini API key (AIza... or AQ....)."
                return@launch
            }
            _isFetchingModels.value = true
            _providerStatusMessage.value = "Testing ${AiProviderConfig.LIVE_MODEL_ID} WebSocket (${keys.size} key(s))..."
            val result = SuperAvonAiClient.fetchAvailableModelsForConfig(normalizedDraft)
            result.onSuccess { liveModels ->
                val verified = liveModels.ifEmpty { listOf(AiProviderConfig.LIVE_MODEL_ID) }
                _fetchedModelsByProvider.value = mapOf(AiProviderMode.GEMINI_LIVE_WEBSOCKET to verified)
                AiProviderConfigStore.updateProfileCacheAndSave(
                    context = getApplication(),
                    targetMode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
                    fetchedModels = verified
                )
                _providerStatusMessage.value = "✅ ${AiProviderConfig.LIVE_MODEL_ID} WebSocket Verified (${keys.size} key(s) ready)"
            }.onFailure { err ->
                _providerStatusMessage.value = "Could not connect ${AiProviderConfig.LIVE_MODEL_ID} WebSocket: ${err.message ?: "Check API key or internet"}"
            }
            _isFetchingModels.value = false
        }
    }

    fun saveProviderConfigAndRunDirect(newConfig: AiProviderConfig) {
        val normalizedConfig = normalizeDraftForGemini4Live(newConfig)
        val keys = normalizedConfig.geminiProfile.apiKeys.filter { it.isNotBlank() }
        if (keys.any { it.startsWith("gsk_") }) {
            _providerStatusMessage.value = "⚠️ Groq keys (gsk_...) were ignored — use Gemini API Keys (AIza... or AQ....)."
        }
        AiProviderConfigStore.updateAndSave(getApplication(), normalizedConfig)
        SuperAvonAiClient.invalidateModelCache()
        val savedCfg = AiProviderConfigStore.current()
        AgentRuntimeState.update { it.copy(activeModel = "Gemini 4 Live ⚡ WS") }
        TapMindAgentService.notifyProviderConfigUpdated(getApplication())

        if (savedCfg.geminiProfile.primaryApiKey().isBlank()) {
            _providerStatusMessage.value = "⚠️ Saved empty vault — add your Gemini API key to connect."
            return
        }

        _providerStatusMessage.value = "Saved! Verifying ${AiProviderConfig.LIVE_MODEL_ID} WebSocket..."
        viewModelScope.launch(Dispatchers.IO) {
            _isFetchingModels.value = true
            val result = SuperAvonAiClient.fetchAvailableModelsForConfig(savedCfg)
            result.onSuccess { liveModels ->
                val verified = liveModels.ifEmpty { listOf(AiProviderConfig.LIVE_MODEL_ID) }
                AiProviderConfigStore.updateProfileCacheAndSave(
                    context = getApplication(),
                    targetMode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
                    fetchedModels = verified
                )
                _fetchedModelsByProvider.value = mapOf(AiProviderMode.GEMINI_LIVE_WEBSOCKET to verified)
                AgentRuntimeState.update { it.copy(activeModel = "Gemini 4 Live ⚡ WS") }
                _providerStatusMessage.value = "✅ Active & Verified: ${AiProviderConfig.LIVE_MODEL_ID} WebSocket (${verified.size} mode ready)"
            }.onFailure { err ->
                _providerStatusMessage.value = "Saved! Live WS check failed: ${err.message ?: "Check Gemini API key"}"
            }
            _isFetchingModels.value = false
        }
    }

    fun reloadPreloadedGeminiKey(): String? {
        val result = AiProviderConfigStore.reloadPreloadedKey(getApplication())
        return result.fold(
            onSuccess = { reloadedCfg ->
                SuperAvonAiClient.invalidateModelCache()
                AgentRuntimeState.update { it.copy(activeModel = "Gemini 4 Live ⚡ WS") }
                TapMindAgentService.notifyProviderConfigUpdated(getApplication())
                _providerStatusMessage.value = "🔄 Preloaded Gemini key restored to Slot #1!"
                fetchModelsForDraft(reloadedCfg, AiProviderMode.GEMINI_LIVE_WEBSOCKET)
                reloadedCfg.geminiProfile.primaryApiKey()
            },
            onFailure = { err ->
                _providerStatusMessage.value = "⚠️ ${err.message ?: "Preloaded key unavailable."}"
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

    fun refreshPermissions() {
        viewModelScope.launch(Dispatchers.IO) {
            val report = runCatching {
                PermissionUtils.checkAllPermissions(getApplication())
            }.getOrNull() ?: return@launch
            bandManager.refreshState()
            withContext(Dispatchers.Main) {
                _permissionStatus.value = report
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

    fun syncHeyMindWakeWord() {
        TapMindAgentService.ensureWakeWordServiceAlive(getApplication())
    }

    /**
     * Routes the user's message strictly inside the user's currently active tab (Normal AI or Task Mode).
     * Never auto-detects or forces mode switches.
     */
    fun sendUnifiedCommand(customCommand: String? = null, @Suppress("UNUSED_PARAMETER") fromVoice: Boolean = false) {
        val textToSend = (customCommand ?: _inputText.value).trim()
        if (textToSend.isBlank()) return
        if (customCommand == null) {
            _inputText.value = ""
        }

        val live = AgentRuntimeState.state.value
        if (live.activeAppMode == TapMindAppMode.NORMAL_MODE) {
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

    fun stopActiveAiAndDisconnect(isNormalTab: Boolean) {
        TapMindAgentService.stopAndDisconnectActiveSession(getApplication(), isNormalTab = isNormalTab)
    }

    fun triggerVoiceListenNow() {
        val live = AgentRuntimeState.state.value
        if (live.activeAppMode == TapMindAppMode.NORMAL_MODE) {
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
