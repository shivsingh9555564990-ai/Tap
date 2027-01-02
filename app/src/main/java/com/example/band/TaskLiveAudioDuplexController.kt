package com.example.band

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.util.Log
import com.example.agent.AgentRuntimeState
import com.example.agent.PermissionUtils
import com.example.agent.TapMindAppMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-Duplex Option A Audio Controller for Task Mode Live Voice Chat:
 *
 * - **Speak-Time Mic Auto-Close / Post-Speech Auto-On**:
 *   * Automatically closes & releases `AudioRecord` the exact instant AI audio begins streaming (`onIncomingServerPcmChunk`),
 *     preventing any speaker echo or self-interruption.
 *   * Streams incoming 24kHz PCM chunks live in real time through [TapMindBandAudioEngine] strictly on the Bluetooth Smart Band.
 *   * Automatically re-opens `AudioRecord` once the turn's audio finishes draining on the Band speaker (`onServerAudioTurnComplete`),
 *     unless the user muted the mic via the Floating Orb.
 * - **Floating Orb Mic Mute Support**:
 *   * Immediately pauses mic capture when [AgentLiveState.isTaskLiveMicMuted] is true while leaving any running task untouched.
 * - **Protocol-Safe Pre-Send Buffering**:
 *   * Buffers up to ~6.0s of PCM chunks while a `toolResponse` is mid-flight so `1007/1008` protocol collisions never happen.
 */
class TaskLiveAudioDuplexController(
    private val context: Context,
    private val bandManager: TapMindBluetoothBandManager,
    private val bandAudioEngine: TapMindBandAudioEngine,
    private val isSocketReadyToSendAudio: () -> Boolean,
    private val onSendMicPcmChunk: (ByteArray) -> Boolean,
    private val onMicCaptureStateChanged: ((isOpen: Boolean) -> Unit)? = null,
    private val onMicStatusError: ((String) -> Unit)? = null,
    private val forNormalMode: Boolean = false
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val isActiveSession = AtomicBoolean(false)
    private val isAiSpeakingOrDraining = AtomicBoolean(false)
    private val isMicCurrentlyCapturing = AtomicBoolean(false)

    @Volatile
    private var lastServerAudioChunkAtMs: Long = 0L

    @Volatile
    private var drainWatchdogJob: Job? = null

    @Volatile
    private var micSupervisorJob: Job? = null

    @Volatile
    private var micJob: Job? = null

    @Volatile
    private var activeAudioRecord: AudioRecord? = null

    private val aecByRecorder = java.util.Collections.synchronizedMap(
        java.util.IdentityHashMap<AudioRecord, AcousticEchoCanceler>()
    )

    private val pendingPcmLock = Any()
    private val pendingPcmBuffer = ArrayDeque<ByteArray>()

    @Volatile
    private var lastReopenAllowedAtMs: Long = 0L

    @Volatile
    private var lastMicBlockReason: String = ""

    @Volatile
    private var isPlaybackOnlySession: Boolean = false

    fun startSession() {
        isPlaybackOnlySession = false
        isActiveSession.set(true)
        isAiSpeakingOrDraining.set(false)
        lastMicBlockReason = ""
        runCatching { bandManager.stopBandScoMic() }
        if (forNormalMode) {
            AgentRuntimeState.setNormalLiveDuplexAudioActive(true)
        } else {
            AgentRuntimeState.setTaskLiveDuplexAudioActive(true)
        }
        startMicSupervisorWatchdog()
        syncMicCaptureGate()
    }

    /**
     * Enables live 24kHz PCM playback for text turns when a full voice-mic session isn't active,
     * without opening the microphone. If a full session is already running, this is a no-op.
     */
    fun ensurePlaybackSessionIfIdle() {
        if (isActiveSession.get()) return
        isPlaybackOnlySession = true
        isActiveSession.set(true)
        isAiSpeakingOrDraining.set(false)
        if (forNormalMode) {
            AgentRuntimeState.setNormalLiveDuplexAudioActive(true)
        } else {
            AgentRuntimeState.setTaskLiveDuplexAudioActive(true)
        }
    }

    /**
     * Upgrades a text-turn playback-only session (or idle state) into a full duplex voice session
     * when the user unmutes the live mic chip.
     */
    fun upgradeFromPlaybackOnlyToVoiceSession() {
        if (!isActiveSession.get() || isPlaybackOnlySession) {
            startSession()
        } else {
            syncMicCaptureGate()
        }
    }

    fun stopSession() {
        isPlaybackOnlySession = false
        isActiveSession.set(false)
        isAiSpeakingOrDraining.set(false)
        micSupervisorJob?.cancel()
        micSupervisorJob = null
        drainWatchdogJob?.cancel()
        drainWatchdogJob = null
        stopMicLoopAndReleaseRecorder()
        bandAudioEngine.stopLiveAudioStreamImmediately(isNormalMode = forNormalMode)
        clearPendingPcmBuffer()
        notifyMicCaptureState(isOpen = false)
        AgentRuntimeState.update {
            if (forNormalMode) {
                it.copy(
                    isNormalLiveDuplexAudioActive = false,
                    isNormalLiveAiStreamingAudio = false,
                    isFloatingListeningGlow = false,
                    normalLivePartialTranscript = ""
                )
            } else {
                it.copy(
                    isTaskLiveDuplexAudioActive = false,
                    isTaskLiveAiStreamingAudio = false,
                    isFloatingListeningGlow = false,
                    taskLivePartialTranscript = ""
                )
            }
        }
    }

    private fun startMicSupervisorWatchdog() {
        if (micSupervisorJob?.isActive == true) return
        micSupervisorJob = scope.launch {
            while (isActive && isActiveSession.get()) {
                delay(MIC_SUPERVISOR_INTERVAL_MS)
                if (!isActiveSession.get()) break
                val needRestart = shouldSupervisorRestartMic(
                    isSessionActive = isActiveSession.get(),
                    isAiSpeaking = isAiSpeakingOrDraining.get(),
                    shouldMicBeOpen = shouldMicBeOpenNow(),
                    isMicJobActive = micJob?.isActive == true
                )
                if (needRestart) {
                    Log.i(TAG, "Task phone mic supervisor auto-reopening mic (stays ON during silence)")
                    startMicLoopIfNeeded()
                }
            }
        }
    }

    /**
     * Called immediately on each Option A incoming PCM audio chunk from Gemini 4 Live WebSocket.
     * Auto-closes microphone capture first so zero speaker sound enters the mic.
     */
    fun onIncomingServerPcmChunk(pcmBytes: ByteArray, sampleRate: Int) {
        if (!isActiveSession.get() || pcmBytes.isEmpty()) return
        lastServerAudioChunkAtMs = System.currentTimeMillis()
        if (!isAiSpeakingOrDraining.getAndSet(true)) {
            AgentRuntimeState.update {
                if (forNormalMode) {
                    it.copy(
                        isNormalLiveAiStreamingAudio = true,
                        isFloatingListeningGlow = false
                    )
                } else {
                    it.copy(
                        isTaskLiveAiStreamingAudio = true,
                        isFloatingListeningGlow = false
                    )
                }
            }
            // Instant speak-time mic auto-close
            stopMicLoopAndReleaseRecorder()
            clearPendingPcmBuffer()
            notifyMicCaptureState(isOpen = false)
            scheduleAudioDrainWatchdog()
        }
        bandAudioEngine.writeLiveStreamPcmChunk(
            pcmBytes = pcmBytes,
            sampleRate = sampleRate,
            isNormalMode = forNormalMode
        )
    }

    private fun scheduleAudioDrainWatchdog() {
        drainWatchdogJob?.cancel()
        drainWatchdogJob = scope.launch {
            while (isActive && isActiveSession.get() && isAiSpeakingOrDraining.get()) {
                delay(550L)
                val idleSinceLastChunk = System.currentTimeMillis() - lastServerAudioChunkAtMs
                if (idleSinceLastChunk >= 3_500L && isAiSpeakingOrDraining.get()) {
                    // Fail-safe: if turnComplete was skipped during toolCall or socket handoff,
                    // drain audio cleanly and auto-reopen permanent mic.
                    onServerAudioTurnComplete()
                    break
                }
            }
        }
    }

    /**
     * Called on `turnComplete` once AI audio stream ends. Drains the Bluetooth Band AudioTrack
     * cleanly, then automatically re-opens the microphone if in TASK_MODE and not muted by user.
     */
    fun onServerAudioTurnComplete() {
        if (!isActiveSession.get()) return
        drainWatchdogJob?.cancel()
        drainWatchdogJob = null
        if (!isAiSpeakingOrDraining.get()) {
            if (forNormalMode) {
                AgentRuntimeState.setNormalLiveAiStreamingAudio(false)
            } else {
                AgentRuntimeState.setTaskLiveAiStreamingAudio(false)
            }
            syncMicCaptureGate()
            return
        }
        scope.launch {
            runCatching {
                bandAudioEngine.finishLiveStreamTurnAndDrain(isNormalMode = forNormalMode)
            }
            isAiSpeakingOrDraining.set(false)
            val st = AgentRuntimeState.state.value
            if (forNormalMode) {
                AgentRuntimeState.setNormalLiveAiStreamingAudio(false)
                if (!st.isNormalPermanentMicEnabled) {
                    AgentRuntimeState.setNormalLiveMicMuted(true)
                }
            } else {
                AgentRuntimeState.setTaskLiveAiStreamingAudio(false)
                // Brief acoustic settle so Band speaker echo fades completely before auto-opening mic
                if (!st.isTaskPermanentMicEnabled) {
                    // Button/Push-to-Talk mode: stay OFF after AI finishes speaking until user taps again.
                    AgentRuntimeState.setTaskLiveMicMuted(true)
                }
            }
            lastReopenAllowedAtMs = System.currentTimeMillis() + POST_SPEECH_SETTLE_MS
            delay(POST_SPEECH_SETTLE_MS)
            syncMicCaptureGate()
        }
    }

    fun onServerInterruptedOrCancelled() {
        drainWatchdogJob?.cancel()
        drainWatchdogJob = null
        bandAudioEngine.stopLiveAudioStreamImmediately(isNormalMode = forNormalMode)
        isAiSpeakingOrDraining.set(false)
        val st = AgentRuntimeState.state.value
        if (forNormalMode) {
            AgentRuntimeState.setNormalLiveAiStreamingAudio(false)
            if (!st.isNormalPermanentMicEnabled) {
                AgentRuntimeState.setNormalLiveMicMuted(true)
            }
        } else {
            AgentRuntimeState.setTaskLiveAiStreamingAudio(false)
            if (!st.isTaskPermanentMicEnabled) {
                AgentRuntimeState.setTaskLiveMicMuted(true)
            }
        }
        lastReopenAllowedAtMs = System.currentTimeMillis() + 80L
        syncMicCaptureGate()
    }

    /**
     * Stops microphone capture immediately in Task Mode Push-to-Talk (Button Mode),
     * flushes any remaining buffered PCM audio chunks so the tail of speech is never clipped,
     * and invokes [onStreamEnd] to signal `realtimeInput.audioStreamEnd: true` to Gemini Live.
     */
    fun finishPushToTalkAndFlush(onStreamEnd: () -> Unit) {
        stopMicLoopAndReleaseRecorder()
        AgentRuntimeState.update { it.copy(isFloatingListeningGlow = false) }
        notifyMicCaptureState(isOpen = false)
        val chunks = synchronized(pendingPcmLock) {
            val list = ArrayList<ByteArray>(pendingPcmBuffer.size)
            while (pendingPcmBuffer.isNotEmpty()) {
                list.add(pendingPcmBuffer.removeFirst())
            }
            list
        }
        if (chunks.isNotEmpty() && isSocketReadyToSendAudio()) {
            for (chunk in chunks) {
                onSendMicPcmChunk(chunk)
            }
        }
        runCatching { onStreamEnd() }
    }

    fun flushBufferedMicChunksIfReady() {
        if (!isSocketReadyToSendAudio() || !shouldMicBeOpenNow()) return
        val chunks = synchronized(pendingPcmLock) {
            if (pendingPcmBuffer.isEmpty()) return
            val list = ArrayList<ByteArray>(pendingPcmBuffer.size)
            while (pendingPcmBuffer.isNotEmpty()) {
                list.add(pendingPcmBuffer.removeFirst())
            }
            list
        }
        for (chunk in chunks) {
            if (!isSocketReadyToSendAudio()) {
                enqueueBufferedChunk(chunk)
                break
            }
            onSendMicPcmChunk(chunk)
        }
    }

    private fun notifyMicCaptureState(isOpen: Boolean) {
        val prev = isMicCurrentlyCapturing.getAndSet(isOpen)
        if (prev != isOpen) {
            onMicCaptureStateChanged?.invoke(isOpen)
        }
    }

    fun syncMicCaptureGate() {
        if (shouldMicBeOpenNow()) {
            startMicLoopIfNeeded()
        } else {
            stopMicLoopAndReleaseRecorder()
            val curSt = AgentRuntimeState.state.value
            val curMuted = if (forNormalMode) curSt.isNormalLiveMicMuted else curSt.isTaskLiveMicMuted
            if (curMuted || isAiSpeakingOrDraining.get()) {
                AgentRuntimeState.update { it.copy(isFloatingListeningGlow = false) }
            }
            notifyMicCaptureState(isOpen = false)
        }
    }

    private fun shouldMicBeOpenNow(): Boolean {
        if (isPlaybackOnlySession) return false
        val st = AgentRuntimeState.state.value
        val bandUnlocked = bandManager.refreshState().isAppUnlockedForBand
        val micPermGranted = PermissionUtils.isMicrophonePermissionGranted(context.applicationContext)
        val isExpectedMode = if (forNormalMode) {
            st.activeAppMode != TapMindAppMode.TASK_MODE
        } else {
            st.activeAppMode == TapMindAppMode.TASK_MODE
        }
        val isDuplex = isActiveSession.get()
        val isMuted = if (forNormalMode) st.isNormalLiveMicMuted else st.isTaskLiveMicMuted
        val isAiBusy = isAiSpeakingOrDraining.get() ||
            (if (forNormalMode) st.isNormalLiveAiStreamingAudio else st.isTaskLiveAiStreamingAudio)
        val isOtherBusy = st.isRecordingLecture || st.isListeningVoice || st.isWakeWordListening
        val allowed = shouldOpenTaskLiveMic(
            isTaskModeActive = isExpectedMode,
            isDuplexSessionActive = isDuplex,
            isBandUnlocked = bandUnlocked,
            hasMicPermission = micPermGranted,
            isMicMutedByUser = isMuted,
            isAiStreamingOrPlaying = isAiBusy,
            isOtherCaptureBusy = isOtherBusy
        )
        val reason = if (allowed) {
            ""
        } else {
            buildString {
                if (!isExpectedMode) append(if (forNormalMode) "in_task_mode " else "not_task_mode ")
                if (!isDuplex) append("duplex_inactive ")
                if (!bandUnlocked) append("band_locked ")
                if (!micPermGranted) append("no_mic_permission ")
                if (isMuted) append("muted_by_user ")
                if (isAiBusy) append("ai_speaking ")
                if (st.isRecordingLecture) append("recording_lecture ")
                if (st.isListeningVoice) append("listening_voice ")
                if (st.isWakeWordListening) append("wake_word_busy ")
            }.trim()
        }
        if (reason != lastMicBlockReason) {
            lastMicBlockReason = reason
            if (reason.isNotEmpty()) {
                Log.i(TAG, "Task phone mic gated ($reason)")
            } else {
                Log.i(TAG, "Task phone mic gate OPEN (using built-in mobile mic)")
            }
        }
        return allowed
    }

    @SuppressLint("MissingPermission")
    private fun startMicLoopIfNeeded() {
        if (micJob?.isActive == true) return
        if (!shouldMicBeOpenNow()) return

        micJob = scope.launch {
            val waitRemaining = lastReopenAllowedAtMs - System.currentTimeMillis()
            if (waitRemaining > 0L) {
                delay(waitRemaining)
            }
            var initFailureCount = 0
            while (isActive && shouldMicBeOpenNow()) {
                val minBuf = AudioRecord.getMinBufferSize(
                    INPUT_SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(INPUT_CHUNK_BYTES * 2)

                val recorder = createRecorderWithEchoGuard(minBuf)
                if (recorder == null) {
                    initFailureCount++
                    val backoffMs = (240L * initFailureCount).coerceAtMost(900L)
                    Log.w(TAG, "AudioRecord unavailable for Task Live Mic (attempt $initFailureCount); auto-retrying in ${backoffMs}ms")
                    if (initFailureCount == 3 || initFailureCount % 8 == 0) {
                        onMicStatusError?.invoke("Phone mic busy hai — auto-retry chal raha hai...")
                    }
                    notifyMicCaptureState(isOpen = false)
                    delay(backoffMs)
                    continue
                }

                activeAudioRecord = recorder
                val startedOk = runCatching { recorder.startRecording() }.isSuccess
                if (!startedOk || recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    initFailureCount++
                    val backoffMs = (240L * initFailureCount).coerceAtMost(900L)
                    Log.w(TAG, "AudioRecord startRecording failed (attempt $initFailureCount); auto-retrying in ${backoffMs}ms")
                    if (initFailureCount == 3 || initFailureCount % 8 == 0) {
                        onMicStatusError?.invoke("Phone mic start nahi ho paya — auto-retry chal raha hai...")
                    }
                    releaseRecorder(recorder)
                    if (activeAudioRecord === recorder) activeAudioRecord = null
                    notifyMicCaptureState(isOpen = false)
                    delay(backoffMs)
                    continue
                }

                initFailureCount = 0
                if (AgentRuntimeState.state.value.isFloatingSkydiveActive) {
                    AgentRuntimeState.update { it.copy(isFloatingListeningGlow = true) }
                }
                notifyMicCaptureState(isOpen = true)

                val pcmBuf = ByteArray(INPUT_CHUNK_BYTES)
                var consecutiveReadErrors = 0
                var needRecreateRecorder = false
                try {
                    while (isActive && shouldMicBeOpenNow()) {
                        val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                        if (read > 0) {
                            consecutiveReadErrors = 0
                            val slice = if (read == pcmBuf.size) pcmBuf.copyOf() else pcmBuf.copyOf(read)
                            if (isSocketReadyToSendAudio()) {
                                flushBufferedMicChunksIfReady()
                                val sent = onSendMicPcmChunk(slice)
                                if (!sent) {
                                    enqueueBufferedChunk(slice)
                                }
                            } else {
                                enqueueBufferedChunk(slice)
                            }
                        } else if (read < 0) {
                            consecutiveReadErrors++
                            if (consecutiveReadErrors >= 4) {
                                Log.w(TAG, "AudioRecord read error=$read x$consecutiveReadErrors; transparently re-initializing mic")
                                needRecreateRecorder = true
                                break
                            }
                            delay(40L)
                        } else {
                            delay(15L)
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Task Live mic read loop interrupted: ${t.message}")
                    needRecreateRecorder = shouldMicBeOpenNow()
                } finally {
                    releaseRecorder(recorder)
                    if (activeAudioRecord === recorder) {
                        activeAudioRecord = null
                    }
                    if (!shouldMicBeOpenNow()) {
                        AgentRuntimeState.update { it.copy(isFloatingListeningGlow = false) }
                        notifyMicCaptureState(isOpen = false)
                    }
                }
                if (needRecreateRecorder && isActive && shouldMicBeOpenNow()) {
                    delay(220L)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorderWithEchoGuard(bufferSizeBytes: Int): AudioRecord? {
        // Always route input to the phone's built-in mic (never Bluetooth speaker/SCO, which may have no mic).
        runCatching { bandManager.stopBandScoMic() }
        val builtInMic = findPreferredBuiltInMicDevice(context)
        val sources = listOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )
        for (src in sources) {
            val candidate = runCatching {
                AudioRecord(
                    src,
                    INPUT_SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSizeBytes
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                if (builtInMic != null) {
                    runCatching {
                        val pinned = candidate.setPreferredDevice(builtInMic)
                        Log.i(TAG, "Pinned Task Live Mic to built-in phone mic (${builtInMic.productName}): $pinned")
                    }
                }
                attachAecIfSupported(candidate)
                return candidate
            }
            runCatching { candidate?.release() }
        }
        return null
    }

    private fun attachAecIfSupported(recorder: AudioRecord) {
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                val created = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply {
                    enabled = true
                }
                if (created != null) {
                    val previous = aecByRecorder.put(recorder, created)
                    runCatching {
                        previous?.enabled = false
                        previous?.release()
                    }
                }
            }
        }
    }

    private fun stopMicLoopAndReleaseRecorder() {
        val jobToCancel = micJob
        micJob = null
        jobToCancel?.cancel()
        val rec = activeAudioRecord
        activeAudioRecord = null
        releaseRecorder(rec)
    }

    private fun releaseRecorder(rec: AudioRecord?) {
        if (rec == null) return
        val ownedAec = aecByRecorder.remove(rec)
        runCatching {
            ownedAec?.enabled = false
            ownedAec?.release()
        }
        runCatching {
            if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                rec.stop()
            }
            rec.release()
        }
    }

    private fun enqueueBufferedChunk(chunk: ByteArray) {
        synchronized(pendingPcmLock) {
            appendToRollingBuffer(pendingPcmBuffer, chunk, MAX_BUFFERED_CHUNKS)
        }
    }

    private fun clearPendingPcmBuffer() {
        synchronized(pendingPcmLock) {
            pendingPcmBuffer.clear()
        }
    }

    companion object {
        private const val TAG = "TaskLiveDuplexAudio"
        const val INPUT_SAMPLE_RATE_HZ = 16_000
        const val INPUT_CHUNK_BYTES = 3_200 // 100ms mono PCM-16 at 16kHz
        const val POST_SPEECH_SETTLE_MS = 140L
        const val MIC_SUPERVISOR_INTERVAL_MS = 450L
        const val MAX_BUFFERED_CHUNKS = 60 // ~6.0 seconds max buffered while a toolResponse is in flight
        const val PHONE_MIC_PREFERRED_ORDER_HINT = "builtin_mic_only"

        /**
         * Pure invariant check for the permanent keep-alive supervisor:
         * restarts Task Mode's phone mic anytime the user is silent and AI is NOT speaking.
         */
        fun shouldSupervisorRestartMic(
            isSessionActive: Boolean,
            isAiSpeaking: Boolean,
            shouldMicBeOpen: Boolean,
            isMicJobActive: Boolean
        ): Boolean = isSessionActive && !isAiSpeaking && shouldMicBeOpen && !isMicJobActive

        /**
         * Determines whether entering/resuming Task Mode should automatically open the mic.
         * ON = permanent mic (current behavior); OFF = wait for button press (Push-to-Talk).
         */
        fun shouldAutoOpenTaskMic(isPermanentMicEnabled: Boolean): Boolean = isPermanentMicEnabled

        /**
         * Selects the mobile phone's built-in microphone input device so connected Bluetooth
         * speakers (which often lack a mic or advertise broken SCO) never steal voice input.
         */
        fun findPreferredBuiltInMicDevice(context: Context): AudioDeviceInfo? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return null
            val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull()
                ?: return null
            return selectBuiltInMicFromList(inputs.toList())
        }

        internal fun selectBuiltInMicFromList(devices: List<AudioDeviceInfo>): AudioDeviceInfo? {
            val builtIns = devices.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            if (builtIns.isEmpty()) return null
            // Prefer the primary/bottom microphone when address metadata is exposed
            return builtIns.firstOrNull {
                val addr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.address else ""
                addr.contains("bottom", ignoreCase = true) || addr.contains("primary", ignoreCase = true)
            } ?: builtIns.first()
        }

        /**
         * Pure decision gate determining whether the continuous Task Live microphone should be open.
         * Automatically closes whenever AI is streaming audio OR user muted mic on Floating Orb
         * OR Band lock / permission is unavailable.
         */
        fun shouldOpenTaskLiveMic(
            isDuplexSessionActive: Boolean,
            isBandUnlocked: Boolean,
            hasMicPermission: Boolean,
            isMicMutedByUser: Boolean,
            isAiStreamingOrPlaying: Boolean,
            isOtherCaptureBusy: Boolean,
            isTaskModeActive: Boolean = true
        ): Boolean {
            return isTaskModeActive &&
                isDuplexSessionActive &&
                isBandUnlocked &&
                hasMicPermission &&
                !isMicMutedByUser &&
                !isAiStreamingOrPlaying &&
                !isOtherCaptureBusy
        }

        fun appendToRollingBuffer(
            buffer: ArrayDeque<ByteArray>,
            chunk: ByteArray,
            maxChunks: Int = MAX_BUFFERED_CHUNKS
        ) {
            if (chunk.isEmpty()) return
            while (buffer.size >= maxChunks.coerceAtLeast(1)) {
                buffer.removeFirst()
            }
            buffer.addLast(chunk)
        }
    }
}
