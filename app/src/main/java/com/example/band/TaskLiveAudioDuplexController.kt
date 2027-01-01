package com.example.band

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import com.example.agent.AgentRuntimeState
import com.example.agent.PermissionUtils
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
 *   * Buffers up to ~2.5s of PCM chunks while a `toolResponse` is mid-flight so `1007/1008` protocol collisions never happen.
 */
class TaskLiveAudioDuplexController(
    private val context: Context,
    private val bandManager: TapMindBluetoothBandManager,
    private val bandAudioEngine: TapMindBandAudioEngine,
    private val isSocketReadyToSendAudio: () -> Boolean,
    private val onSendMicPcmChunk: (ByteArray) -> Boolean
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val isActiveSession = AtomicBoolean(false)
    private val isAiSpeakingOrDraining = AtomicBoolean(false)

    @Volatile
    private var micJob: Job? = null

    @Volatile
    private var activeAudioRecord: AudioRecord? = null

    @Volatile
    private var activeAec: AcousticEchoCanceler? = null

    private val pendingPcmLock = Any()
    private val pendingPcmBuffer = ArrayDeque<ByteArray>()

    @Volatile
    private var lastReopenAllowedAtMs: Long = 0L

    fun startSession() {
        isActiveSession.set(true)
        isAiSpeakingOrDraining.set(false)
        AgentRuntimeState.setTaskLiveDuplexAudioActive(true)
        syncMicCaptureGate()
    }

    fun stopSession() {
        isActiveSession.set(false)
        isAiSpeakingOrDraining.set(false)
        stopMicLoopAndReleaseRecorder()
        bandAudioEngine.stopLiveAudioStreamImmediately()
        clearPendingPcmBuffer()
        AgentRuntimeState.update {
            it.copy(
                isTaskLiveDuplexAudioActive = false,
                isTaskLiveAiStreamingAudio = false,
                isFloatingListeningGlow = false,
                taskLivePartialTranscript = ""
            )
        }
    }

    /**
     * Called immediately on each Option A incoming PCM audio chunk from Gemini 4 Live WebSocket.
     * Auto-closes microphone capture first so zero speaker sound enters the mic.
     */
    fun onIncomingServerPcmChunk(pcmBytes: ByteArray, sampleRate: Int) {
        if (!isActiveSession.get() || pcmBytes.isEmpty()) return
        if (!isAiSpeakingOrDraining.getAndSet(true)) {
            AgentRuntimeState.update {
                it.copy(
                    isTaskLiveAiStreamingAudio = true,
                    isFloatingListeningGlow = false
                )
            }
            // Instant speak-time mic auto-close
            stopMicLoopAndReleaseRecorder()
            clearPendingPcmBuffer()
        }
        bandAudioEngine.writeLiveStreamPcmChunk(pcmBytes = pcmBytes, sampleRate = sampleRate)
    }

    /**
     * Called on `turnComplete` once AI audio stream ends. Drains the Bluetooth Band AudioTrack
     * cleanly, then automatically re-opens the microphone if not muted by user.
     */
    fun onServerAudioTurnComplete() {
        if (!isActiveSession.get()) return
        if (!isAiSpeakingOrDraining.get()) {
            syncMicCaptureGate()
            return
        }
        scope.launch {
            runCatching {
                bandAudioEngine.finishLiveStreamTurnAndDrain()
            }
            isAiSpeakingOrDraining.set(false)
            AgentRuntimeState.setTaskLiveAiStreamingAudio(false)
            // Brief acoustic settle so Band speaker echo fades completely before auto-opening mic
            lastReopenAllowedAtMs = System.currentTimeMillis() + POST_SPEECH_SETTLE_MS
            delay(POST_SPEECH_SETTLE_MS)
            syncMicCaptureGate()
        }
    }

    fun onServerInterruptedOrCancelled() {
        bandAudioEngine.stopLiveAudioStreamImmediately()
        isAiSpeakingOrDraining.set(false)
        AgentRuntimeState.setTaskLiveAiStreamingAudio(false)
        lastReopenAllowedAtMs = System.currentTimeMillis() + 80L
        syncMicCaptureGate()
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

    fun syncMicCaptureGate() {
        if (shouldMicBeOpenNow()) {
            startMicLoopIfNeeded()
        } else {
            stopMicLoopAndReleaseRecorder()
            if (AgentRuntimeState.state.value.isTaskLiveMicMuted || isAiSpeakingOrDraining.get()) {
                AgentRuntimeState.update { it.copy(isFloatingListeningGlow = false) }
            }
        }
    }

    private fun shouldMicBeOpenNow(): Boolean {
        val st = AgentRuntimeState.state.value
        val bandUnlocked = bandManager.refreshState().isAppUnlockedForBand
        val micPermGranted = PermissionUtils.isMicrophonePermissionGranted(context.applicationContext)
        return shouldOpenTaskLiveMic(
            isDuplexSessionActive = isActiveSession.get(),
            isBandUnlocked = bandUnlocked,
            hasMicPermission = micPermGranted,
            isMicMutedByUser = st.isTaskLiveMicMuted,
            isAiStreamingOrPlaying = isAiSpeakingOrDraining.get() || st.isTaskLiveAiStreamingAudio,
            isOtherCaptureBusy = st.isRecordingLecture || st.isListeningVoice
        )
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
            if (!isActive || !shouldMicBeOpenNow()) return@launch

            val minBuf = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(INPUT_CHUNK_BYTES * 2)

            val recorder = createRecorderWithEchoGuard(minBuf) ?: run {
                Log.w(TAG, "Unable to initialize AudioRecord for Task Live Mic")
                AgentRuntimeState.update { it.copy(isFloatingListeningGlow = false) }
                return@launch
            }
            activeAudioRecord = recorder
            runCatching { recorder.startRecording() }.onFailure { err ->
                Log.w(TAG, "AudioRecord startRecording failed: ${err.message}")
                releaseRecorder(recorder)
                return@launch
            }

            if (AgentRuntimeState.state.value.isFloatingSkydiveActive) {
                AgentRuntimeState.update { it.copy(isFloatingListeningGlow = true) }
            }

            val pcmBuf = ByteArray(INPUT_CHUNK_BYTES)
            try {
                while (isActive && shouldMicBeOpenNow()) {
                    val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0) {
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
                        delay(40L)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Task Live mic read loop stopped: ${t.message}")
            } finally {
                releaseRecorder(recorder)
                if (activeAudioRecord === recorder) {
                    activeAudioRecord = null
                }
                if (!shouldMicBeOpenNow()) {
                    AgentRuntimeState.update { it.copy(isFloatingListeningGlow = false) }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorderWithEchoGuard(bufferSizeBytes: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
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
                attachAecIfSupported(candidate.audioSessionId)
                return candidate
            }
            runCatching { candidate?.release() }
        }
        return null
    }

    private fun attachAecIfSupported(audioSessionId: Int) {
        runCatching {
            activeAec?.release()
            activeAec = null
            if (AcousticEchoCanceler.isAvailable()) {
                activeAec = AcousticEchoCanceler.create(audioSessionId)?.apply {
                    enabled = true
                }
            }
        }
    }

    private fun stopMicLoopAndReleaseRecorder() {
        micJob?.cancel()
        micJob = null
        val rec = activeAudioRecord
        activeAudioRecord = null
        releaseRecorder(rec)
    }

    private fun releaseRecorder(rec: AudioRecord?) {
        runCatching {
            activeAec?.enabled = false
            activeAec?.release()
            activeAec = null
        }
        if (rec == null) return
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
        const val MAX_BUFFERED_CHUNKS = 25 // ~2.5 seconds max buffered while a toolResponse is in flight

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
            isOtherCaptureBusy: Boolean
        ): Boolean {
            return isDuplexSessionActive &&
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
