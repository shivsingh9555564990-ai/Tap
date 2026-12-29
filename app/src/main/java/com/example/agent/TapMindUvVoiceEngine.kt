package com.example.agent

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.example.band.TapMindBluetoothBandManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Continuous zero-error-7 AudioRecord VAD + Fast STT engine exclusively for Task Mode UV Always-Live.
 *
 * Key architecture:
 * - Keeps `AudioRecord` (16kHz PCM16 MONO on `VOICE_COMMUNICATION` with `MIC` fallback) continuously open
 *   even while AI is executing steps or speaking on speaker/BT (zero SpeechRecognizer Error 7, zero restart beeps).
 * - Attaches hardware `AcousticEchoCanceler` and `NoiseSuppressor` when available.
 * - Maintains a 400ms pre-roll ring buffer so `"Hey Mind ..."` / first syllables are never clipped.
 * - Splits spoken clauses automatically after ~360ms natural pause and dispatches WAV transcription on a
 *   bounded worker channel while capture continues live.
 */
class TapMindUvVoiceEngine(
    private val context: Context,
    private val bandManager: TapMindBluetoothBandManager,
    private val isAiSpeakingNow: () -> Boolean,
    private val lastAiSpokenText: () -> String,
    private val onUtteranceCaptured: suspend (transcript: String, capturedDuringAiSpeech: Boolean) -> Unit,
    private val onEngineError: (String) -> Unit = {}
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runningFlag = AtomicBoolean(false)

    private var captureJob: Job? = null
    private var sttWorkerJob: Job? = null
    private var sttQueue: Channel<CapturedAudioChunk>? = null

    @Volatile
    private var lastSpeechEndTimestampMs: Long = 0L

    @Volatile
    private var activeLanguageTag: String = "hi-IN"

    private data class CapturedAudioChunk(
        val wavBytes: ByteArray,
        val capturedDuringAiSpeech: Boolean
    )

    fun isActive(): Boolean = runningFlag.get() && captureJob?.isActive == true

    fun updateLanguageTag(languageTag: String) {
        activeLanguageTag = languageTag.ifBlank { "hi-IN" }
    }

    fun start(languageTag: String = "hi-IN") {
        activeLanguageTag = languageTag.ifBlank { "hi-IN" }
        if (runningFlag.getAndSet(true)) {
            return
        }
        // Keep BT A2DP high-quality output clean (never force narrowband SCO HFP mic mode!)
        runCatching { bandManager.stopBandScoMic() }

        val queue = Channel<CapturedAudioChunk>(capacity = 8)
        sttQueue = queue

        sttWorkerJob?.cancel()
        sttWorkerJob = engineScope.launch {
            for (chunk in queue) {
                if (!runningFlag.get()) break
                try {
                    val rawText = TapMindUvCommandRouter.transcribeClauseWav(
                        wavBytes = chunk.wavBytes,
                        languageTag = activeLanguageTag
                    ).trim()
                    if (rawText.isBlank() || !TapMindVoiceController.isValidVoiceUtterance(rawText)) {
                        continue
                    }
                    // Guard against speaker bleed when captured during or right after TTS
                    val withinEchoTail = (System.currentTimeMillis() - lastSpeechEndTimestampMs) <= ECHO_TAIL_MS
                    if ((chunk.capturedDuringAiSpeech || withinEchoTail) &&
                        TapMindUvCommandRouter.isLikelyTtsEcho(rawText, lastAiSpokenText())
                    ) {
                        Log.d(TAG, "Filtered TTS echo clause: '$rawText'")
                        continue
                    }
                    onUtteranceCaptured(rawText, chunk.capturedDuringAiSpeech || withinEchoTail)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "UV STT worker error: ${t.message}")
                }
            }
        }

        captureJob?.cancel()
        captureJob = engineScope.launch {
            runContinuousCaptureWithAutoRecovery(queue)
        }
    }

    fun stop() {
        runningFlag.set(false)
        captureJob?.cancel()
        captureJob = null
        sttQueue?.close()
        sttQueue = null
        sttWorkerJob?.cancel()
        sttWorkerJob = null
    }

    private suspend fun runContinuousCaptureWithAutoRecovery(queue: Channel<CapturedAudioChunk>) {
        var recoveryAttempts = 0
        while (currentCoroutineContext().isActive && runningFlag.get()) {
            val shouldRecover = runContinuousCaptureLoop(queue)
            if (!shouldRecover || !runningFlag.get()) {
                break
            }
            recoveryAttempts++
            if (recoveryAttempts > MAX_CAPTURE_RECOVERIES) {
                runningFlag.set(false)
                onEngineError("UV mic stopped after repeated audio device errors")
                break
            }
            Log.w(TAG, "UV AudioRecord auto-recovering (#$recoveryAttempts)...")
            delay(350L)
        }
    }

    /**
     * Returns `true` if a transient AudioRecord error occurred and caller should silently recover.
     */
    @SuppressLint("MissingPermission")
    private suspend fun runContinuousCaptureLoop(queue: Channel<CapturedAudioChunk>): Boolean {
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            runningFlag.set(false)
            onEngineError("Microphone permission required for UV Live")
            return false
        }

        val frameSamples = SAMPLE_RATE * FRAME_MS / 1000 // 320 samples (20ms)
        val frameBytes = frameSamples * 2
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameBytes * 8)

        var recorder: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null

        try {
            val sources = listOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC
            )
            for (src in sources) {
                val candidate = runCatching {
                    AudioRecord(
                        src,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBufBytes
                    )
                }.getOrNull()
                if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                    recorder = candidate
                    break
                } else {
                    runCatching { candidate?.release() }
                }
            }

            if (recorder == null) {
                runningFlag.set(false)
                onEngineError("Could not initialize continuous AudioRecord")
                return false
            }

            runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                }
            }
            runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                }
            }

            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                runningFlag.set(false)
                onEngineError("AudioRecord failed to start recording")
                return false
            }

            val pcmShort = ShortArray(frameSamples)
            val preRollFrames = ArrayDeque<ByteArray>(PRE_ROLL_FRAME_COUNT + 1)
            var speechBuffer: ByteArrayOutputStream? = null
            var inSpeech = false
            var onsetCount = 0
            var voicedFrameCount = 0
            var silenceMs = 0L
            var speechMs = 0L
            var peakRms = 0.0
            var noiseFloorRms = 240.0
            var wasSpeakingPrevFrame = false
            var capturedDuringSpeechFlag = false
            var consecutiveReadErrors = 0

            while (currentCoroutineContext().isActive && runningFlag.get()) {
                val readCount = recorder.read(pcmShort, 0, frameSamples)
                if (readCount <= 0) {
                    consecutiveReadErrors++
                    if (consecutiveReadErrors >= 30) {
                        Log.w(TAG, "UV AudioRecord hit $consecutiveReadErrors consecutive read errors ($readCount); triggering silent reopen")
                        return true
                    }
                    delay(10L)
                    continue
                }
                consecutiveReadErrors = 0

                val speakingNow = isAiSpeakingNow()
                if (wasSpeakingPrevFrame && !speakingNow) {
                    lastSpeechEndTimestampMs = System.currentTimeMillis()
                }
                wasSpeakingPrevFrame = speakingNow
                val inEchoTail = !speakingNow && (System.currentTimeMillis() - lastSpeechEndTimestampMs) <= ECHO_TAIL_MS

                val rms = computeRms(pcmShort, readCount)
                val frameByteCopy = shortsToLeBytes(pcmShort, readCount)

                // Adapt ambient noise floor slowly when completely idle and silent
                if (!inSpeech && !speakingNow && !inEchoTail && rms < noiseFloorRms * 2.2) {
                    noiseFloorRms = (noiseFloorRms * 0.94 + rms * 0.06).coerceIn(140.0, 1400.0)
                }

                val speechThreshold = when {
                    speakingNow || inEchoTail -> maxOf(noiseFloorRms * 2.9, 1300.0)
                    else -> maxOf(noiseFloorRms * 2.2, 480.0)
                }

                val isVoiceFrame = rms >= speechThreshold

                if (!inSpeech) {
                    preRollFrames.addLast(frameByteCopy)
                    while (preRollFrames.size > PRE_ROLL_FRAME_COUNT) {
                        preRollFrames.removeFirst()
                    }
                    if (isVoiceFrame) {
                        onsetCount++
                        if (onsetCount >= ONSET_FRAMES_REQUIRED) {
                            inSpeech = true
                            capturedDuringSpeechFlag = speakingNow || inEchoTail
                            silenceMs = 0L
                            speechMs = onsetCount * FRAME_MS.toLong()
                            voicedFrameCount = onsetCount
                            peakRms = rms
                            val out = ByteArrayOutputStream(SAMPLE_RATE * 4)
                            for (pre in preRollFrames) {
                                out.write(pre)
                            }
                            preRollFrames.clear()
                            speechBuffer = out
                        }
                    } else {
                        onsetCount = 0
                    }
                } else {
                    if (speakingNow || inEchoTail) {
                        capturedDuringSpeechFlag = true
                    }
                    speechBuffer?.write(frameByteCopy)
                    speechMs += FRAME_MS
                    if (rms > peakRms) peakRms = rms

                    if (isVoiceFrame) {
                        silenceMs = 0L
                        voicedFrameCount++
                    } else {
                        silenceMs += FRAME_MS
                    }

                    val reachedNaturalPause = silenceMs >= CLAUSE_SILENCE_MS && speechMs >= MIN_SPEECH_MS
                    val reachedMaxChunk = speechMs >= MAX_CLAUSE_MS

                    if (reachedNaturalPause || reachedMaxChunk) {
                        val pcmData = speechBuffer?.toByteArray() ?: ByteArray(0)
                        speechBuffer = null
                        inSpeech = false
                        onsetCount = 0
                        silenceMs = 0L
                        val minVoicedMs = voicedFrameCount * FRAME_MS.toLong()
                        voicedFrameCount = 0

                        // Require real voiced frames + clear peak energy so random clicks/rustles don't burn Groq RPM
                        if (pcmData.size >= MIN_PCM_BYTES &&
                            minVoicedMs >= MIN_VOICED_MS &&
                            peakRms >= speechThreshold * 1.05
                        ) {
                            val wav = TapMindUvCommandRouter.buildWavPcm16Mono16k(pcmData, SAMPLE_RATE)
                            queue.trySend(
                                CapturedAudioChunk(
                                    wavBytes = wav,
                                    capturedDuringAiSpeech = capturedDuringSpeechFlag
                                )
                            )
                        }
                        capturedDuringSpeechFlag = false
                    }
                }
            }
            return false
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "UV continuous AudioRecord crashed: ${t.message}", t)
            return runningFlag.get()
        } finally {
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching {
                if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            }
            runCatching { recorder?.release() }
        }
    }

    private fun computeRms(samples: ShortArray, count: Int): Double {
        if (count <= 0) return 0.0
        var sumSq = 0.0
        for (i in 0 until count) {
            val s = samples[i].toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / count)
    }

    private fun shortsToLeBytes(samples: ShortArray, count: Int): ByteArray {
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xff).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }

    companion object {
        private const val TAG = "TapMindUvVoiceEngine"
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_MS = 20
        private const val PRE_ROLL_FRAME_COUNT = 20 // 400ms
        private const val ONSET_FRAMES_REQUIRED = 3 // 60ms
        private const val CLAUSE_SILENCE_MS = 360L
        private const val MIN_SPEECH_MS = 260L
        private const val MIN_VOICED_MS = 140L
        private const val ECHO_TAIL_MS = 380L
        private const val MAX_CLAUSE_MS = 10_000L
        private const val MAX_CAPTURE_RECOVERIES = 4
        private const val MIN_PCM_BYTES = SAMPLE_RATE * 2 / 4 // >= 250ms
    }
}
