package com.example.agent

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.example.band.TapMindBluetoothBandManager
import org.vosk.Model
import org.vosk.Recognizer
import java.util.Locale
import kotlin.math.abs

data class OfflinePttStopResult(
    val transcript: String,
    val durationSeconds: Int,
    val hadVoiceActivity: Boolean
)

/**
 * Single Unified 16kHz Phone-Mic Pipeline (Bluetooth SCO strictly OFF) powered by on-device Vosk:
 *
 * - In [Mode.WAKE_WORD_PASSIVE]: Runs continuously inside the foreground service (screen ON or locked)
 *   with zero Google ASR restarts, zero mic-indicator flicker, and grammar-constrained "Hey Mind" matching.
 * - On 1st button click (or "Hey Mind"): Hot-swaps the SAME open AudioRecord stream in 0ms to
 *   [Mode.ACTIVE_PTT], streaming live offline text word-by-word as the user speaks.
 * - On 2nd button click: Synchronously flushes `Recognizer.finalResult` in <20ms and returns the ready
 *   transcript immediately for light-speed 0ms app chat & AI dispatch, then seamlessly returns to passive wake mode.
 */
class UnifiedOfflineAudioEngine(
    private val context: Context,
    private val bandManager: TapMindBluetoothBandManager,
    private val isOutputAudioBusy: () -> Boolean
) {
    enum class Mode {
        STOPPED,
        WAKE_WORD_PASSIVE,
        ACTIVE_PTT
    }

    private val engineLock = Any()
    private val pttTextLock = Any()
    private val recognizerNativeLock = Any()

    @Volatile
    private var desiredMode: Mode = Mode.STOPPED

    @Volatile
    private var wakeLoopEnabled: Boolean = false

    @Volatile
    private var wakeDetectedCallback: ((String) -> Unit)? = null

    @Volatile
    private var pttPartialCallback: ((String) -> Unit)? = null

    @Volatile
    private var pttStartedAtMs: Long = 0L

    @Volatile
    private var pttStartedUptimeMs: Long = 0L

    @Volatile
    private var pttHadVoiceEnergy: Boolean = false

    @Volatile
    private var lastWakeTriggerUptimeMs: Long = 0L

    @Volatile
    private var wakeTtsCooldownUntilUptimeMs: Long = 0L

    @Volatile
    private var pttDictationModel: Model? = null

    @Volatile
    private var pttDictationLang: OfflineVoiceLanguage = OfflineVoiceLanguage.HINDI

    @Volatile
    private var wakeModel: Model? = null

    @Volatile
    private var wakeLang: OfflineVoiceLanguage = OfflineVoiceLanguage.ENGLISH_IN

    private val pttSegments = mutableListOf<String>()
    private var pttCurrentPartial: String = ""
    private var lastEmittedPttCombined: String = ""

    private var workerThread: Thread? = null

    @Volatile
    private var activeDictationRecognizer: Recognizer? = null

    @Volatile
    private var activeWakeRecognizer: Recognizer? = null

    @Volatile
    private var needResetDictationRecognizer = false

    @Volatile
    private var needResetWakeRecognizer = false

    fun isRunning(): Boolean = desiredMode != Mode.STOPPED

    fun isInActivePtt(): Boolean = desiredMode == Mode.ACTIVE_PTT

    fun startWakeWordLoop(onWakeDetected: (inlineCommand: String) -> Unit): Boolean {
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            return false
        }
        OfflineVoskModelManager.loadInstalledModelsFromDiskSync(context)
        val bestWake = OfflineVoskModelManager.getBestLoadedWakeModel() ?: return false
        synchronized(engineLock) {
            wakeDetectedCallback = onWakeDetected
            wakeModel = bestWake.second
            wakeLang = bestWake.first
            wakeLoopEnabled = true
            if (desiredMode != Mode.ACTIVE_PTT) {
                desiredMode = Mode.WAKE_WORD_PASSIVE
                needResetWakeRecognizer = true
            }
            ensureWorkerRunningLocked()
        }
        return true
    }

    fun stopWakeWordLoopOnly() {
        synchronized(engineLock) {
            wakeLoopEnabled = false
            wakeDetectedCallback = null
            if (desiredMode == Mode.WAKE_WORD_PASSIVE) {
                desiredMode = Mode.STOPPED
                AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
            }
        }
    }

    fun pauseWakeWordTemporarily() {
        synchronized(engineLock) {
            if (desiredMode == Mode.WAKE_WORD_PASSIVE) {
                desiredMode = Mode.STOPPED
                AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
            }
        }
    }

    fun resumeWakeWordIfEnabled(): Boolean {
        if (!wakeLoopEnabled || wakeDetectedCallback == null) return false
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) return false
        val bestWake = OfflineVoskModelManager.getBestLoadedWakeModel() ?: return false
        synchronized(engineLock) {
            wakeModel = bestWake.second
            wakeLang = bestWake.first
            if (desiredMode != Mode.ACTIVE_PTT) {
                desiredMode = Mode.WAKE_WORD_PASSIVE
                needResetWakeRecognizer = true
                ensureWorkerRunningLocked()
            }
        }
        return true
    }

    fun beginPushToTalk(
        preferredLanguage: OfflineVoiceLanguage,
        onLivePartial: (String) -> Unit
    ): Boolean {
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            return false
        }
        OfflineVoskModelManager.loadInstalledModelsFromDiskSync(context)
        val bestDict = OfflineVoskModelManager.getBestLoadedDictationModel(preferredLanguage)
            ?: return false

        synchronized(pttTextLock) {
            pttSegments.clear()
            pttCurrentPartial = ""
            lastEmittedPttCombined = ""
            pttHadVoiceEnergy = false
            pttPartialCallback = onLivePartial
            pttStartedAtMs = System.currentTimeMillis()
            pttStartedUptimeMs = SystemClock.uptimeMillis()
        }

        synchronized(engineLock) {
            pttDictationLang = bestDict.first
            pttDictationModel = bestDict.second
            // Refresh wake model pointer too if available
            OfflineVoskModelManager.getBestLoadedWakeModel()?.let {
                wakeLang = it.first
                wakeModel = it.second
            }
            needResetDictationRecognizer = true
            desiredMode = Mode.ACTIVE_PTT
            ensureWorkerRunningLocked()
        }

        AgentRuntimeState.update {
            it.copy(
                isListeningVoice = true,
                isWakeWordListening = false
            )
        }
        return true
    }

    /**
     * Synchronously drains any remaining audio buffered in Vosk and returns the complete transcript
     * in ~5-20ms without waiting for AudioRecord teardown or cloud uploads.
     */
    fun finishPushToTalkNow(): OfflinePttStopResult {
        val elapsedSec = ((System.currentTimeMillis() - pttStartedAtMs) / 1000L).toInt().coerceAtLeast(1)
        val hadEnergy = pttHadVoiceEnergy

        val tailText: String
        synchronized(engineLock) {
            tailText = synchronized(recognizerNativeLock) {
                val rec = activeDictationRecognizer
                val extracted = if (rec != null) {
                    runCatching { OfflineVoskModelManager.extractVoskText(rec.finalResult) }.getOrDefault("")
                } else {
                    ""
                }
                runCatching { activeDictationRecognizer?.close() }
                activeDictationRecognizer = null
                extracted
            }
            needResetDictationRecognizer = false

            if (wakeLoopEnabled && wakeDetectedCallback != null) {
                needResetWakeRecognizer = true
                desiredMode = Mode.WAKE_WORD_PASSIVE
                ensureWorkerRunningLocked()
            } else {
                desiredMode = Mode.STOPPED
            }
        }

        val finalCombined = synchronized(pttTextLock) {
            if (tailText.isNotBlank()) {
                pttSegments.add(tailText)
            } else if (pttCurrentPartial.isNotBlank()) {
                pttSegments.add(pttCurrentPartial.trim())
            }
            pttCurrentPartial = ""
            pttPartialCallback = null
            val out = buildCombinedPttTranscriptLocked()
            pttSegments.clear()
            lastEmittedPttCombined = ""
            out
        }

        AgentRuntimeState.update {
            it.copy(
                isListeningVoice = false,
                isWakeWordListening = (desiredMode == Mode.WAKE_WORD_PASSIVE)
            )
        }
        return OfflinePttStopResult(
            transcript = finalCombined,
            durationSeconds = elapsedSec,
            hadVoiceActivity = hadEnergy || finalCombined.isNotBlank()
        )
    }

    fun cancelPushToTalkImmediately() {
        synchronized(pttTextLock) {
            pttSegments.clear()
            pttCurrentPartial = ""
            lastEmittedPttCombined = ""
            pttPartialCallback = null
            pttHadVoiceEnergy = false
        }
        synchronized(engineLock) {
            synchronized(recognizerNativeLock) {
                runCatching { activeDictationRecognizer?.close() }
                activeDictationRecognizer = null
            }
            needResetDictationRecognizer = false
            if (wakeLoopEnabled && wakeDetectedCallback != null) {
                needResetWakeRecognizer = true
                desiredMode = Mode.WAKE_WORD_PASSIVE
                ensureWorkerRunningLocked()
            } else {
                desiredMode = Mode.STOPPED
            }
        }
        AgentRuntimeState.update { it.copy(isListeningVoice = false) }
    }

    fun shutdownAll() {
        synchronized(engineLock) {
            wakeLoopEnabled = false
            wakeDetectedCallback = null
            desiredMode = Mode.STOPPED
        }
        cancelPushToTalkImmediately()
        AgentRuntimeState.update { it.copy(isListeningVoice = false, isWakeWordListening = false) }
    }

    private fun buildCombinedPttTranscriptLocked(): String {
        return buildList {
            pttSegments.forEach { if (it.isNotBlank()) add(it.trim()) }
            val partial = pttCurrentPartial.trim()
            if (partial.isNotBlank()) add(partial)
        }.joinToString(" ").replace(Regex("\\s+"), " ").trim()
    }

    private fun ensureWorkerRunningLocked() {
        val current = workerThread
        if (current != null && current.isAlive) {
            return
        }
        val t = Thread({ runAudioLoop() }, "TapMindUnifiedOfflineAudio")
        t.priority = Thread.MAX_PRIORITY
        workerThread = t
        t.start()
    }

    @SuppressLint("MissingPermission")
    private fun openPhoneMicAudioRecord(): AudioRecord? {
        // Strictly keep Bluetooth SCO OFF so Phone Mic captures instantaneously without HFP deadlock
        bandManager.stopBandScoMic()
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 2)
        val recBufSize = maxOf(minBuf * 2, CHUNK_BYTES * 6)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    recBufSize
                )
            }.getOrNull() ?: continue

            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                val started = runCatching {
                    rec.startRecording()
                    rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
                }.getOrDefault(false)
                if (started) {
                    Log.i(TAG, "Opened unified 16kHz Phone Mic AudioRecord (source=$src)")
                    return rec
                }
            }
            runCatching { rec.release() }
        }
        return null
    }

    private fun runAudioLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var audioRecord: AudioRecord? = null
        val pcmBytes = ByteArray(CHUNK_BYTES)
        var consecutiveReadErrors = 0

        try {
            while (desiredMode != Mode.STOPPED) {
                if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
                    desiredMode = Mode.STOPPED
                    break
                }

                if (audioRecord == null) {
                    audioRecord = openPhoneMicAudioRecord()
                    if (audioRecord == null) {
                        AgentRuntimeState.update { it.copy(isWakeWordListening = false) }
                        Thread.sleep(500L)
                        continue
                    }
                    consecutiveReadErrors = 0
                    if (desiredMode == Mode.WAKE_WORD_PASSIVE) {
                        AgentRuntimeState.update { it.copy(isWakeWordListening = true) }
                    }
                }

                val readBytes = runCatching {
                    audioRecord?.read(pcmBytes, 0, pcmBytes.size) ?: -1
                }.getOrDefault(-1)

                if (readBytes <= 0) {
                    consecutiveReadErrors++
                    if (consecutiveReadErrors >= 15) {
                        Log.w(TAG, "AudioRecord stalled ($readBytes); reopening phone mic cleanly")
                        runCatching { audioRecord?.stop() }
                        runCatching { audioRecord?.release() }
                        audioRecord = null
                        consecutiveReadErrors = 0
                        Thread.sleep(350L)
                    } else {
                        Thread.sleep(30L)
                    }
                    continue
                }
                consecutiveReadErrors = 0

                when (desiredMode) {
                    Mode.STOPPED -> break
                    Mode.ACTIVE_PTT -> {
                        processActivePttFrame(pcmBytes, readBytes)
                    }
                    Mode.WAKE_WORD_PASSIVE -> {
                        processWakeWordFrame(pcmBytes, readBytes)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Unified offline audio loop interrupted: ${t.message}", t)
        } finally {
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            synchronized(engineLock) {
                synchronized(recognizerNativeLock) {
                    runCatching { activeDictationRecognizer?.close() }
                    activeDictationRecognizer = null
                    runCatching { activeWakeRecognizer?.close() }
                    activeWakeRecognizer = null
                }
                workerThread = null
            }
            if (desiredMode == Mode.STOPPED) {
                AgentRuntimeState.update {
                    it.copy(
                        isWakeWordListening = false,
                        isListeningVoice = false
                    )
                }
            }
        }
    }

    private fun processActivePttFrame(pcmBytes: ByteArray, readBytes: Int) {
        // Prevent the brief Bluetooth A2DP "मैं सुन रहा हूँ।" start cue from leaking back into Phone Mic
        val pttElapsedMs = SystemClock.uptimeMillis() - pttStartedUptimeMs
        if (pttElapsedMs < 1300L && isOutputAudioBusy()) {
            return
        }
        if (!pttHadVoiceEnergy && hasSpeechEnergy(pcmBytes, readBytes)) {
            pttHadVoiceEnergy = true
        }

        val frameOutcome: Pair<Boolean, String?> = synchronized(recognizerNativeLock) {
            val rec = synchronized(engineLock) {
                if (desiredMode != Mode.ACTIVE_PTT) return
                if (needResetDictationRecognizer || activeDictationRecognizer == null) {
                    runCatching { activeDictationRecognizer?.close() }
                    activeDictationRecognizer = null
                    val model = pttDictationModel ?: return
                    activeDictationRecognizer = runCatching {
                        Recognizer(model, SAMPLE_RATE_HZ.toFloat())
                    }.onFailure { err ->
                        Log.w(TAG, "Failed to create dictation recognizer: ${err.message}")
                    }.getOrNull()
                    needResetDictationRecognizer = false
                }
                activeDictationRecognizer
            } ?: return

            val isBoundary = runCatching {
                rec.acceptWaveForm(pcmBytes, readBytes)
            }.getOrDefault(false)

            val rawJson = if (isBoundary) {
                runCatching { rec.result }.getOrNull()
            } else {
                runCatching { rec.partialResult }.getOrNull()
            }
            isBoundary to rawJson
        }

        if (desiredMode != Mode.ACTIVE_PTT) return

        val (isFinalBoundary, rawJson) = frameOutcome
        val combinedToEmit: String? = synchronized(pttTextLock) {
            if (isFinalBoundary) {
                val seg = OfflineVoskModelManager.extractVoskText(rawJson)
                if (seg.isNotBlank()) {
                    pttSegments.add(seg)
                }
                pttCurrentPartial = ""
            } else {
                val partial = OfflineVoskModelManager.extractVoskPartial(rawJson)
                if (partial != pttCurrentPartial) {
                    pttCurrentPartial = partial
                }
            }
            val combined = buildCombinedPttTranscriptLocked()
            if (combined.isNotBlank() && combined != lastEmittedPttCombined) {
                lastEmittedPttCombined = combined
                combined
            } else {
                null
            }
        }

        if (combinedToEmit != null) {
            pttPartialCallback?.invoke(combinedToEmit)
        }
    }

    private fun processWakeWordFrame(pcmBytes: ByteArray, readBytes: Int) {
        val now = SystemClock.uptimeMillis()
        if (isOutputAudioBusy()) {
            wakeTtsCooldownUntilUptimeMs = now + 220L
            synchronized(recognizerNativeLock) {
                runCatching { activeWakeRecognizer?.reset() }
            }
            return
        }
        if (now < wakeTtsCooldownUntilUptimeMs) {
            return
        }

        if (!AgentRuntimeState.state.value.isWakeWordListening) {
            AgentRuntimeState.update { it.copy(isWakeWordListening = true) }
        }

        val wakeOutcome: Pair<Boolean, String?> = synchronized(recognizerNativeLock) {
            val wakeRec = synchronized(engineLock) {
                if (desiredMode != Mode.WAKE_WORD_PASSIVE) return
                if (needResetWakeRecognizer || activeWakeRecognizer == null) {
                    runCatching { activeWakeRecognizer?.close() }
                    activeWakeRecognizer = null
                    val model = wakeModel ?: return
                    val grammar = OfflineVoskModelManager.wakeGrammarFor(wakeLang)
                    activeWakeRecognizer = runCatching {
                        Recognizer(model, SAMPLE_RATE_HZ.toFloat(), grammar)
                    }.onFailure { err ->
                        Log.w(TAG, "Failed to create wake recognizer: ${err.message}")
                    }.getOrNull()
                    needResetWakeRecognizer = false
                }
                activeWakeRecognizer
            } ?: return

            val isBoundary = runCatching {
                wakeRec.acceptWaveForm(pcmBytes, readBytes)
            }.getOrDefault(false)

            val rawJson = if (isBoundary) {
                runCatching { wakeRec.result }.getOrNull()
            } else {
                runCatching { wakeRec.partialResult }.getOrNull()
            }
            isBoundary to rawJson
        }

        if (desiredMode != Mode.WAKE_WORD_PASSIVE) return

        val (isFinalBoundary, rawJson) = wakeOutcome
        val candidate = if (isFinalBoundary) {
            OfflineVoskModelManager.extractVoskText(rawJson)
        } else {
            OfflineVoskModelManager.extractVoskPartial(rawJson)
        }

        if (candidate.isBlank() || candidate.equals("[unk]", ignoreCase = true)) return

        val cleanCandidate = candidate.replace("[unk]", "", ignoreCase = true)
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleanCandidate.isBlank()) return

        val wakeMatch = TapMindVoiceController.detectHeyMindWakeWord(cleanCandidate)
        if (wakeMatch.detected) {
            val triggerNow = SystemClock.uptimeMillis()
            if (triggerNow - lastWakeTriggerUptimeMs < 1350L) return
            lastWakeTriggerUptimeMs = triggerNow
            synchronized(recognizerNativeLock) {
                runCatching { activeWakeRecognizer?.reset() }
            }
            Log.i(TAG, "Offline Vosk Hey Mind triggered (${wakeLang.code})! candidate='$cleanCandidate'")
            wakeDetectedCallback?.invoke(wakeMatch.inlineCommand)
        }
    }

    companion object {
        private const val TAG = "UnifiedOfflineAudio"
        private const val SAMPLE_RATE_HZ = 16_000
        // 1600 bytes = 800 PCM-16 samples = 50ms chunks for 0ms snappy partials & wake detection
        private const val CHUNK_BYTES = 1600

        fun hasSpeechEnergy(pcmBytes: ByteArray, length: Int): Boolean {
            var peak = 0
            var i = 0
            while (i + 1 < length) {
                val low = pcmBytes[i].toInt() and 0xFF
                val high = pcmBytes[i + 1].toInt()
                val sample = (high shl 8) or low
                val a = abs(sample)
                if (a > peak) peak = a
                if (peak >= 900) return true
                i += 4
            }
            return false
        }

        fun resolveOfflineLanguageForPtt(
            userSelectedLang: OfflineVoiceLanguage,
            translatorDirection: TranslatorDirection
        ): OfflineVoiceLanguage {
            return when (translatorDirection) {
                TranslatorDirection.EN_TO_HI -> OfflineVoiceLanguage.ENGLISH_IN
                TranslatorDirection.HI_TO_EN -> OfflineVoiceLanguage.HINDI
                TranslatorDirection.OFF -> userSelectedLang
            }
        }
    }
}
