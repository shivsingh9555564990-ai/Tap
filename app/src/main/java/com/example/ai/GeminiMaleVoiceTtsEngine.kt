package com.example.ai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.example.band.TapMindBandAudioEngine
import com.example.band.TapMindBluetoothBandManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class MaleVoicePlaybackState(
    val activeMessageId: Long? = null,
    val isLoading: Boolean = false,
    val isPlaying: Boolean = false,
    val errorHint: String = ""
)

/**
 * 100% Local Offline Android Native Male Voice TTS Engine — ZERO API Key, ZERO Internet, ZERO Audio Download!
 *
 * Smart Routing:
 * - When an authorized Bluetooth Smart Band (e.g., M3) is connected: synthesizes WAV locally via
 *   Android `TextToSpeech.synthesizeToFile` and plays PCM strictly pinned to the Bluetooth Band
 *   via `AudioTrack.setPreferredDevice(btDevice)` (zero phone speaker leak + instant disconnect kill-switch).
 * - When no Band is connected and Hardware Lock is OFF (user taps Listen): speaks immediately using
 *   local Android Male `TextToSpeech` on phone speaker/earphones with zero API key or network needed!
 * - When no Band is connected and Hardware Lock is ON: blocks phone speaker cleanly.
 */
class GeminiMaleVoiceTtsEngine private constructor(
    private val appContext: Context
) {
    private val bandManager = TapMindBluetoothBandManager.getInstance(appContext)
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(MaleVoicePlaybackState())
    val state: StateFlow<MaleVoicePlaybackState> = _state.asStateFlow()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isTtsReady = false

    @Volatile
    private var selectedHindiMaleVoice: Voice? = null

    @Volatile
    private var selectedEnglishMaleVoice: Voice? = null

    @Volatile
    private var playbackJob: Job? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    private val playbackEpoch = AtomicInteger(0)
    private val utteranceWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val isNarrationPlaying = AtomicBoolean(false)
    private val narrationQueue = Channel<Pair<String, Boolean>>(
        capacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    @Volatile
    private var narrationWorkerJob: Job? = null

    private val disconnectListener: () -> Unit = {
        if (bandManager.state.value.hardwareLockEnabled) {
            stopSpeaking()
        }
    }

    init {
        bandManager.registerDisconnectKillSwitch(disconnectListener)
        initLocalAndroidTts()
    }

    @Volatile
    private var activeEnginePackage: String = ""

    private val ttsListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            if (utteranceId != null) {
                utteranceWaiters.remove(utteranceId)?.complete(true)
            }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            if (utteranceId != null) {
                utteranceWaiters.remove(utteranceId)?.complete(false)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            if (utteranceId != null) {
                utteranceWaiters.remove(utteranceId)?.complete(false)
            }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            if (utteranceId != null) {
                utteranceWaiters.remove(utteranceId)?.complete(false)
            }
        }
    }

    private fun initLocalAndroidTts(preferredPackage: String? = null) {
        engineScope.launch {
            runCatching {
                val initCallback = TextToSpeech.OnInitListener { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val engine = tts ?: return@OnInitListener
                        engineScope.launch {
                            runCatching {
                                // Some Android TTS engines populate `voices` slightly after onInit
                                var voices = runCatching { engine.voices ?: emptySet() }.getOrDefault(emptySet())
                                var maleList = findAllStrictHindiMaleVoices(voices)
                                if (maleList.isEmpty()) {
                                    delay(250L)
                                    voices = runCatching { engine.voices ?: emptySet() }.getOrDefault(emptySet())
                                    maleList = findAllStrictHindiMaleVoices(voices)
                                }

                                // If OEM default engine (e.g. Samsung TTS) has zero Hindi male voices,
                                // switch to Google Speech Services (`com.google.android.tts`) if installed.
                                val currentPkg = runCatching { engine.defaultEngine }.getOrDefault("")
                                val hasGoogleTts = runCatching {
                                    engine.engines?.any { it.name == GOOGLE_TTS_PACKAGE } == true
                                }.getOrDefault(false)
                                if (maleList.isEmpty() &&
                                    preferredPackage == null &&
                                    hasGoogleTts &&
                                    !currentPkg.equals(GOOGLE_TTS_PACKAGE, ignoreCase = true)
                                ) {
                                    runCatching { engine.shutdown() }
                                    tts = null
                                    isTtsReady = false
                                    initLocalAndroidTts(preferredPackage = GOOGLE_TTS_PACKAGE)
                                    return@runCatching
                                }

                                activeEnginePackage = preferredPackage ?: currentPkg
                                configureMaleVoices(engine)
                                engine.setOnUtteranceProgressListener(ttsListener)
                                isTtsReady = true
                            }
                        }
                    } else if (preferredPackage != null) {
                        // Retry with system default engine cleanly if explicit package init failed
                        initLocalAndroidTts(preferredPackage = null)
                    } else {
                        Log.w(TAG, "Local Android TTS init failed with status=$status")
                    }
                }
                tts = if (preferredPackage.isNullOrBlank()) {
                    TextToSpeech(appContext, initCallback)
                } else {
                    TextToSpeech(appContext, initCallback, preferredPackage)
                }
            }.onFailure { e ->
                Log.e(TAG, "Local Android TTS init error: ${e.message}")
            }
        }
    }

    private fun configureMaleVoices(engine: TextToSpeech) {
        val voices = runCatching { engine.voices ?: emptySet() }.getOrDefault(emptySet())
        val resolvedHindiMale = findStrictHindiMaleVoice(voices)
        selectedHindiMaleVoice = resolvedHindiMale
        selectedEnglishMaleVoice = resolvedHindiMale

        if (resolvedHindiMale != null) {
            runCatching { engine.voice = resolvedHindiMale }
        }
        engine.setPitch(0.88f)
        engine.setSpeechRate(1.04f)
    }

    private fun resolveStrictHindiMaleCandidates(engine: TextToSpeech): List<Voice> {
        val voices = runCatching { engine.voices ?: emptySet() }.getOrDefault(emptySet())
        val all = findAllStrictHindiMaleVoices(voices)
        val currentCached = selectedHindiMaleVoice
        return if (all.isNotEmpty()) {
            selectedHindiMaleVoice = all.first()
            selectedEnglishMaleVoice = all.first()
            if (currentCached != null && all.any { it.name == currentCached.name }) {
                listOf(currentCached) + all.filterNot { it.name == currentCached.name }
            } else {
                all
            }
        } else {
            listOfNotNull(currentCached?.takeIf { !isKnownFemaleTtsVoice(it.name) })
        }
    }

    private fun applyMaleVoice(engine: TextToSpeech, maleVoice: Voice): Boolean {
        return runCatching {
            engine.voice = maleVoice
            val activeName = engine.voice?.name.orEmpty()
            if (activeName.isNotBlank() && isKnownFemaleTtsVoice(activeName)) {
                return@runCatching false
            }
            engine.setPitch(0.88f)
            engine.setSpeechRate(1.04f)
            true
        }.getOrDefault(false)
    }

    fun toggleSpeakMessage(messageId: Long, rawText: String) {
        val current = _state.value
        if (current.activeMessageId == messageId && (current.isLoading || current.isPlaying)) {
            stopSpeaking()
            return
        }
        speakMessage(messageId, rawText)
    }

    private fun isTaskModeServerAudioActive(): Boolean {
        val st = com.example.agent.AgentRuntimeState.state.value
        return st.activeAppMode == com.example.agent.TapMindAppMode.TASK_MODE ||
            st.isTaskLiveDuplexAudioActive
    }

    fun speakMessage(
        messageId: Long,
        rawText: String,
        allowPhoneSpeakerFallback: Boolean = false
    ) {
        if (isTaskModeServerAudioActive()) return
        val cleaned = cleanTextForNaturalSpeech(rawText)
        if (cleaned.isBlank()) return

        stopSpeaking()
        val myEpoch = playbackEpoch.incrementAndGet()

        val bandSnapshot = bandManager.refreshState()
        val preferredBtDevice = bandManager.findAuthorizedBluetoothOutputDevice()
        val effectiveAllowFallback = allowPhoneSpeakerFallback ||
            com.example.band.TapMindBluetoothBandManager.isPreviewEmulatorEnvironment()
        if (!effectiveAllowFallback && bandSnapshot.hardwareLockEnabled && preferredBtDevice == null) {
            _state.value = MaleVoicePlaybackState(
                activeMessageId = messageId,
                isLoading = false,
                isPlaying = false,
                errorHint = "🔒 Band Hardware Lock ON: Voice केवल आपके Authorized Smart Band पर चलेगी।"
            )
            return
        }

        _state.value = MaleVoicePlaybackState(
            activeMessageId = messageId,
            isLoading = true,
            isPlaying = false,
            errorHint = ""
        )

        playbackJob = engineScope.launch {
            try {
                // Wait briefly for Android TTS engine initialization if app just launched
                var ticks = 0
                while (!isTtsReady && ticks < 30 && playbackEpoch.get() == myEpoch) {
                    delay(80L)
                    ticks++
                }
                val engine = tts
                if (!isTtsReady || engine == null) {
                    if (playbackEpoch.get() == myEpoch) {
                        _state.value = MaleVoicePlaybackState(
                            activeMessageId = messageId,
                            isLoading = false,
                            isPlaying = false,
                            errorHint = "Android TTS उपलब्ध नहीं है — फ़ोन Settings में Text-to-Speech ऑन करें।"
                        )
                    }
                    return@launch
                }

                if (preferredBtDevice != null) {
                    bandManager.stopBandScoMic()
                }

                val safeNextMax = computeSafeMaxChunkChars(engine, desired = 420)
                val chunks = chunkTextForSeamlessSpeech(
                    text = cleaned,
                    firstChunkMaxChars = computeSafeMaxChunkChars(engine, desired = 240),
                    nextChunkMaxChars = safeNextMax
                )
                var playedAnyChunk = false

                for (chunk in chunks) {
                    currentCoroutineContext().ensureActive()
                    if (playbackEpoch.get() != myEpoch) return@launch

                    val liveBt = bandManager.findAuthorizedBluetoothOutputDevice() ?: preferredBtDevice
                    val ok = speakChunkResilient(
                        engine = engine,
                        messageId = messageId,
                        chunkText = chunk,
                        liveBt = liveBt,
                        hardwareLocked = bandSnapshot.hardwareLockEnabled && !effectiveAllowFallback,
                        allowDefaultFallbackVoice = effectiveAllowFallback,
                        myEpoch = myEpoch
                    )

                    if (ok) {
                        playedAnyChunk = true
                    } else if (playbackEpoch.get() != myEpoch) {
                        return@launch
                    }
                }

                if (playbackEpoch.get() == myEpoch) {
                    val missingMaleHint = resolveStrictHindiMaleCandidates(engine).isEmpty()
                    _state.value = MaleVoicePlaybackState(
                        activeMessageId = if (playedAnyChunk) null else messageId,
                        isLoading = false,
                        isPlaying = false,
                        errorHint = when {
                            playedAnyChunk -> ""
                            missingMaleHint -> "केवल हिंदी Male Voice फिक्स है — इस फ़ोन की Android TTS Settings में Hindi Male voice (Google TTS) डाउनलोड/ऑन करें।"
                            else -> "Android TTS हिंदी Male आवाज़ प्ले नहीं हो सकी।"
                        }
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Local Android Male TTS playback failed: ${t.message}")
                if (playbackEpoch.get() == myEpoch) {
                    _state.value = MaleVoicePlaybackState(
                        activeMessageId = messageId,
                        isLoading = false,
                        isPlaying = false,
                        errorHint = "Voice error: ${t.message?.take(70) ?: "Try again"}"
                    )
                }
            } finally {
                releaseTrackSafely(activeTrack)
                activeTrack = null
            }
        }
    }

    suspend fun speakFloatingOrbReplyAndWait(rawText: String): Boolean {
        if (isTaskModeServerAudioActive()) return false
        val cleaned = cleanTextForNaturalSpeech(rawText)
        if (cleaned.isBlank()) return false

        stopSpeaking()
        val myEpoch = playbackEpoch.incrementAndGet()

        var ticks = 0
        while (!isTtsReady && ticks < 30 && playbackEpoch.get() == myEpoch) {
            delay(80L)
            ticks++
        }
        val engine = tts
        if (!isTtsReady || engine == null || playbackEpoch.get() != myEpoch) {
            return false
        }

        val preferredBtDevice = bandManager.findAuthorizedBluetoothOutputDevice()
        if (preferredBtDevice != null) {
            bandManager.stopBandScoMic()
        }

        val chunks = chunkTextForSeamlessSpeech(
            text = cleaned,
            firstChunkMaxChars = computeSafeMaxChunkChars(engine, desired = 240),
            nextChunkMaxChars = computeSafeMaxChunkChars(engine, desired = 420)
        )
        var playedAnyChunk = false
        try {
            for (chunk in chunks) {
                currentCoroutineContext().ensureActive()
                if (playbackEpoch.get() != myEpoch) break

                val liveBt = bandManager.findAuthorizedBluetoothOutputDevice() ?: preferredBtDevice
                val ok = speakChunkResilient(
                    engine = engine,
                    messageId = -1L,
                    chunkText = chunk,
                    liveBt = liveBt,
                    hardwareLocked = false,
                    allowDefaultFallbackVoice = (liveBt == null),
                    myEpoch = myEpoch
                )
                if (ok) {
                    playedAnyChunk = true
                } else if (playbackEpoch.get() != myEpoch) {
                    break
                }
            }
        } finally {
            releaseTrackSafely(activeTrack)
            activeTrack = null
            if (playbackEpoch.get() == myEpoch) {
                _state.value = MaleVoicePlaybackState()
            }
        }
        return playedAnyChunk
    }

    /**
     * Speaks a critical Human-Assist Wait Mode instruction via local offline Android TextToSpeech
     * strictly on Phone Speaker (or connected authorized Band if active) with zero server audio!
     * Falls back cleanly to default Hindi/system Android TTS if no strict male voice tag is present.
     */
    suspend fun speakCriticalAssistPromptAndWait(rawText: String): Boolean {
        if (isTaskModeServerAudioActive()) return false
        val cleaned = cleanTextForNaturalSpeech(rawText)
        if (cleaned.isBlank()) return false

        stopSpeaking()
        val myEpoch = playbackEpoch.incrementAndGet()

        var ticks = 0
        while (!isTtsReady && ticks < 30 && playbackEpoch.get() == myEpoch) {
            delay(80L)
            ticks++
        }
        val engine = tts
        if (!isTtsReady || engine == null || playbackEpoch.get() != myEpoch) {
            return false
        }

        val preferredBtDevice = bandManager.findAuthorizedBluetoothOutputDevice()
        if (preferredBtDevice != null) {
            bandManager.stopBandScoMic()
        }

        val chunks = chunkTextForSeamlessSpeech(
            text = cleaned,
            firstChunkMaxChars = computeSafeMaxChunkChars(engine, desired = 240),
            nextChunkMaxChars = computeSafeMaxChunkChars(engine, desired = 420)
        )
        var playedAnyChunk = false
        try {
            for (chunk in chunks) {
                currentCoroutineContext().ensureActive()
                if (playbackEpoch.get() != myEpoch) break

                val liveBt = bandManager.findAuthorizedBluetoothOutputDevice() ?: preferredBtDevice
                val ok = speakChunkResilient(
                    engine = engine,
                    messageId = -2L,
                    chunkText = chunk,
                    liveBt = liveBt,
                    hardwareLocked = false,
                    allowDefaultFallbackVoice = true,
                    myEpoch = myEpoch
                )
                if (ok) {
                    playedAnyChunk = true
                } else if (playbackEpoch.get() != myEpoch) {
                    break
                }
            }
        } finally {
            releaseTrackSafely(activeTrack)
            activeTrack = null
            if (playbackEpoch.get() == myEpoch) {
                _state.value = MaleVoicePlaybackState()
            }
        }
        return playedAnyChunk
    }

    /**
     * Queues a short, sequential live status narration sentence so consecutive milestones
     * play smoothly without clipping each other. Cleared instantly when the real AI reply arrives.
     */
    fun enqueueStatusNarration(
        rawText: String,
        allowPhoneSpeakerFallback: Boolean = true
    ) {
        if (isTaskModeServerAudioActive()) return
        val cleaned = cleanTextForNaturalSpeech(rawText)
        if (cleaned.isBlank()) return
        val bandSnapshot = bandManager.refreshState()
        val preferredBtDevice = bandManager.findAuthorizedBluetoothOutputDevice()
        if (!allowPhoneSpeakerFallback && bandSnapshot.hardwareLockEnabled && preferredBtDevice == null) {
            return
        }
        ensureNarrationWorkerRunning()
        narrationQueue.trySend(cleaned to allowPhoneSpeakerFallback)
    }

    fun clearStatusNarrationQueue(stopIfNarrating: Boolean = false) {
        while (narrationQueue.tryReceive().isSuccess) {
            // Drain stale queued status prompts immediately
        }
        if (stopIfNarrating && isNarrationPlaying.get()) {
            playbackEpoch.incrementAndGet()
            utteranceWaiters.values.forEach { it.complete(false) }
            utteranceWaiters.clear()
            runCatching { tts?.stop() }
            releaseTrackSafely(activeTrack)
            activeTrack = null
            isNarrationPlaying.set(false)
        }
    }

    private fun ensureNarrationWorkerRunning() {
        if (narrationWorkerJob?.isActive == true) return
        narrationWorkerJob = engineScope.launch {
            for ((text, allowFallback) in narrationQueue) {
                if (!isActiveOrReadyForNarration()) continue
                val myEpoch = playbackEpoch.get()
                try {
                    isNarrationPlaying.set(true)
                    var ticks = 0
                    while (!isTtsReady && ticks < 25 && playbackEpoch.get() == myEpoch) {
                        delay(80L)
                        ticks++
                    }
                    val engine = tts ?: continue
                    if (!isTtsReady || playbackEpoch.get() != myEpoch) continue

                    val preferredBt = bandManager.findAuthorizedBluetoothOutputDevice()
                    if (preferredBt != null) {
                        bandManager.stopBandScoMic()
                        speakChunkViaBandAudioTrack(
                            engine = engine,
                            messageId = -3L,
                            chunkText = text,
                            btDevice = preferredBt,
                            hardwareLocked = false,
                            myEpoch = myEpoch
                        )
                    } else if (allowFallback) {
                        speakChunkViaPhoneAndroidTts(
                            engine = engine,
                            messageId = -3L,
                            chunkText = text,
                            myEpoch = myEpoch,
                            allowDefaultFallbackVoice = true
                        )
                    }
                } catch (_: CancellationException) {
                    throw CancellationException()
                } catch (e: Throwable) {
                    Log.w(TAG, "Status narration warning: ${e.message}")
                } finally {
                    isNarrationPlaying.set(false)
                    releaseTrackSafely(activeTrack)
                    activeTrack = null
                    if (playbackEpoch.get() == myEpoch && _state.value.activeMessageId == -3L) {
                        _state.value = MaleVoicePlaybackState()
                    }
                }
            }
        }
    }

    private fun isActiveOrReadyForNarration(): Boolean {
        // Don't talk over a real AI message already playing
        return playbackJob?.isActive != true
    }

    private suspend fun speakChunkResilient(
        engine: TextToSpeech,
        messageId: Long,
        chunkText: String,
        liveBt: AudioDeviceInfo?,
        hardwareLocked: Boolean,
        allowDefaultFallbackVoice: Boolean,
        myEpoch: Int,
        splitDepth: Int = 0
    ): Boolean {
        val clean = chunkText.trim()
        if (clean.isBlank() || playbackEpoch.get() != myEpoch) return false
        val ok = if (liveBt != null) {
            speakChunkViaBandAudioTrack(
                engine = engine,
                messageId = messageId,
                chunkText = clean,
                btDevice = liveBt,
                hardwareLocked = hardwareLocked,
                myEpoch = myEpoch
            )
        } else {
            speakChunkViaPhoneAndroidTts(
                engine = engine,
                messageId = messageId,
                chunkText = clean,
                myEpoch = myEpoch,
                allowDefaultFallbackVoice = allowDefaultFallbackVoice
            )
        }
        if (ok) return true
        if (playbackEpoch.get() != myEpoch) return false

        // Self-healing retry: if Android TTS fails/times out on a chunk, split in half and speak both halves!
        if (splitDepth < 3 && clean.length >= 90) {
            val halves = splitChunkInHalf(clean)
            if (halves.size == 2) {
                var anyHalfOk = false
                for (half in halves) {
                    if (playbackEpoch.get() != myEpoch) return false
                    if (speakChunkResilient(
                            engine = engine,
                            messageId = messageId,
                            chunkText = half,
                            liveBt = liveBt,
                            hardwareLocked = hardwareLocked,
                            allowDefaultFallbackVoice = allowDefaultFallbackVoice,
                            myEpoch = myEpoch,
                            splitDepth = splitDepth + 1
                        )
                    ) {
                        anyHalfOk = true
                    }
                }
                return anyHalfOk
            }
        }
        return false
    }

    fun stopSpeaking() {
        clearStatusNarrationQueue(stopIfNarrating = false)
        isNarrationPlaying.set(false)
        playbackEpoch.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        utteranceWaiters.values.forEach { it.complete(false) }
        utteranceWaiters.clear()
        runCatching { tts?.stop() }
        releaseTrackSafely(activeTrack)
        activeTrack = null
        _state.value = MaleVoicePlaybackState()
    }

    private suspend fun speakChunkViaPhoneAndroidTts(
        engine: TextToSpeech,
        messageId: Long,
        chunkText: String,
        myEpoch: Int,
        allowDefaultFallbackVoice: Boolean = false
    ): Boolean {
        if (playbackEpoch.get() != myEpoch) return false
        var maleVoices = resolveStrictHindiMaleCandidates(engine)
        if (maleVoices.isEmpty()) {
            delay(200L)
            maleVoices = resolveStrictHindiMaleCandidates(engine)
        }
        if (maleVoices.isEmpty() && !allowDefaultFallbackVoice) {
            Log.w(TAG, "Blocked playback because NO strict Hindi Male voice is installed on device.")
            return false
        }

        val candidatesToTry: List<Voice?> = maleVoices.ifEmpty {
            listOf(null)
        }

        for (candidateVoice in candidatesToTry) {
            if (playbackEpoch.get() != myEpoch) return false
            if (candidateVoice != null) {
                if (!applyMaleVoice(engine, candidateVoice)) continue
            } else {
                runCatching {
                    val hiLang = Locale("hi", "IN")
                    if (engine.isLanguageAvailable(hiLang) >= TextToSpeech.LANG_AVAILABLE) {
                        engine.language = hiLang
                    }
                    engine.setPitch(0.92f)
                    engine.setSpeechRate(1.02f)
                }
            }

            val uttId = "phone_tts_${UUID.randomUUID()}"
            val deferred = CompletableDeferred<Boolean>()
            utteranceWaiters[uttId] = deferred

            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, uttId)
            }

            if (playbackEpoch.get() == myEpoch) {
                _state.value = MaleVoicePlaybackState(
                    activeMessageId = messageId,
                    isLoading = false,
                    isPlaying = true,
                    errorHint = ""
                )
            }

            val status = runCatching {
                engine.speak(chunkText, TextToSpeech.QUEUE_FLUSH, params, uttId)
            }.getOrDefault(TextToSpeech.ERROR)

            if (status == TextToSpeech.ERROR) {
                utteranceWaiters.remove(uttId)
                continue
            }

            val timeoutMs = (chunkText.length * 220L).coerceIn(12_000L, 120_000L)
            val ok = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
            utteranceWaiters.remove(uttId)
            if (ok && playbackEpoch.get() == myEpoch) {
                if (candidateVoice != null) {
                    selectedHindiMaleVoice = candidateVoice
                    selectedEnglishMaleVoice = candidateVoice
                }
                return true
            }
            if (playbackEpoch.get() != myEpoch) return false
        }
        return false
    }

    private suspend fun speakChunkViaBandAudioTrack(
        engine: TextToSpeech,
        messageId: Long,
        chunkText: String,
        btDevice: AudioDeviceInfo,
        hardwareLocked: Boolean,
        myEpoch: Int
    ): Boolean {
        if (playbackEpoch.get() != myEpoch) return false
        var maleVoices = resolveStrictHindiMaleCandidates(engine)
        if (maleVoices.isEmpty()) {
            delay(200L)
            maleVoices = resolveStrictHindiMaleCandidates(engine)
        }
        if (maleVoices.isEmpty()) {
            Log.w(TAG, "Blocked Band TTS synthesis because NO strict Hindi Male voice is installed on device.")
            return false
        }

        val tempWav = File(appContext.cacheDir, "listen_${UUID.randomUUID()}.wav")
        try {
            var synthSuccessVoice: Voice? = null
            for (maleVoice in maleVoices) {
                if (playbackEpoch.get() != myEpoch) return false
                if (!applyMaleVoice(engine, maleVoice)) continue
                runCatching { if (tempWav.exists()) tempWav.delete() }

                val uttId = "band_tts_${UUID.randomUUID()}"
                val synthDeferred = CompletableDeferred<Boolean>()
                utteranceWaiters[uttId] = synthDeferred

                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, uttId)
                }
                val status = runCatching {
                    engine.synthesizeToFile(chunkText, params, tempWav, uttId)
                }.getOrDefault(TextToSpeech.ERROR)

                if (status == TextToSpeech.ERROR) {
                    utteranceWaiters.remove(uttId)
                    continue
                }

                val synthTimeoutMs = (chunkText.length * 60L).coerceIn(18_000L, 60_000L)
                val synthOk = withTimeoutOrNull(synthTimeoutMs) { synthDeferred.await() } ?: false
                utteranceWaiters.remove(uttId)
                if (synthOk && tempWav.exists() && tempWav.length() >= 48L && playbackEpoch.get() == myEpoch) {
                    synthSuccessVoice = maleVoice
                    selectedHindiMaleVoice = maleVoice
                    selectedEnglishMaleVoice = maleVoice
                    break
                }
            }
            if (synthSuccessVoice == null || playbackEpoch.get() != myEpoch) {
                return false
            }

            val wavBytes = tempWav.readBytes()
            val wav = TapMindBandAudioEngine.parseWavHeader(wavBytes) ?: return false
            val liveBt = bandManager.findAuthorizedBluetoothOutputDevice() ?: btDevice
            val track = createAudioTrack(
                sampleRate = wav.sampleRate,
                channels = wav.channels,
                preferredBtDevice = liveBt,
                requireBtPin = hardwareLocked
            ) ?: return false

            activeTrack = track
            try {
                track.play()
                if (playbackEpoch.get() == myEpoch) {
                    _state.value = MaleVoicePlaybackState(
                        activeMessageId = messageId,
                        isLoading = false,
                        isPlaying = true,
                        errorHint = ""
                    )
                }
                writePcmInSmallSlices(
                    track = track,
                    pcmBytes = wavBytes,
                    startOffset = wav.dataOffset,
                    totalLength = wav.dataLength,
                    hardwareLocked = hardwareLocked,
                    myEpoch = myEpoch
                )
                // Wait properly until AudioTrack finishes draining all frames (never clip tail of long chunks!)
                val endOffset = (wav.dataOffset + wav.dataLength).coerceAtMost(wavBytes.size)
                val bytesPerFrame = (if (wav.channels >= 2) 2 else 1) * (if (wav.bitsPerSample == 8) 1 else 2)
                val totalFrames = ((endOffset - wav.dataOffset) / bytesPerFrame.coerceAtLeast(1)).coerceAtLeast(0)
                val drainStart = android.os.SystemClock.uptimeMillis()
                val maxDrainMs = ((totalFrames * 1000L) / wav.sampleRate.coerceAtLeast(8000) + 1_200L)
                    .coerceIn(350L, 120_000L)
                while (playbackEpoch.get() == myEpoch &&
                    (!hardwareLocked || bandManager.findAuthorizedBluetoothOutputDevice() != null) &&
                    (android.os.SystemClock.uptimeMillis() - drainStart) < maxDrainMs
                ) {
                    val playedFrames = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }
                        .getOrDefault(totalFrames.toLong())
                    if (playedFrames >= totalFrames.toLong()) break
                    delay(30L)
                }
                if (playbackEpoch.get() == myEpoch) {
                    delay(140L)
                }
                return playbackEpoch.get() == myEpoch
            } finally {
                releaseTrackSafely(track)
                if (activeTrack === track) activeTrack = null
            }
        } finally {
            runCatching { tempWav.delete() }
        }
    }

    private fun writePcmInSmallSlices(
        track: AudioTrack,
        pcmBytes: ByteArray,
        startOffset: Int,
        totalLength: Int,
        hardwareLocked: Boolean,
        myEpoch: Int
    ) {
        val endOffset = (startOffset + totalLength).coerceAtMost(pcmBytes.size)
        var cursor = startOffset
        val sliceSize = 4096
        while (cursor < endOffset) {
            if (playbackEpoch.get() != myEpoch) return
            if (hardwareLocked && bandManager.findAuthorizedBluetoothOutputDevice() == null) return
            val count = minOf(sliceSize, endOffset - cursor)
            val written = track.write(pcmBytes, cursor, count)
            if (written <= 0) return
            cursor += written
        }
    }

    private fun createAudioTrack(
        sampleRate: Int,
        channels: Int,
        preferredBtDevice: AudioDeviceInfo?,
        requireBtPin: Boolean
    ): AudioTrack? {
        val channelMask = if (channels >= 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val audioFormat = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(channelMask)
            .build()

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null

        if (preferredBtDevice != null) {
            val accepted = runCatching { track.setPreferredDevice(preferredBtDevice) }.getOrDefault(false)
            if (!accepted && requireBtPin) {
                releaseTrackSafely(track)
                return null
            }
        } else if (requireBtPin) {
            releaseTrackSafely(track)
            return null
        }

        return track
    }

    private fun releaseTrackSafely(track: AudioTrack?) {
        if (track == null) return
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
                track.flush()
                track.stop()
            }
            track.release()
        }
    }

    internal data class TtsVoiceDescriptor(
        val name: String,
        val language: String,
        val isNetworkRequired: Boolean,
        val featuresJoined: String = ""
    )

    companion object {
        private const val TAG = "AndroidMaleVoiceTTS"
        internal const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"
        private const val DEFAULT_PCM_SAMPLE_RATE = 24_000

        @Volatile
        private var instance: GeminiMaleVoiceTtsEngine? = null

        fun getInstance(context: Context): GeminiMaleVoiceTtsEngine {
            return instance ?: synchronized(this) {
                instance ?: GeminiMaleVoiceTtsEngine(context.applicationContext).also {
                    instance = it
                }
            }
        }

        private val KNOWN_FEMALE_VOICE_TOKENS = listOf(
            "female",
            "woman",
            "girl",
            "hi-in-language",
            "hi-in-x-hia",
            "hi-in-x-hib",
            "hi-in-x-hic",
            "hi-in-x-hif",
            "hi-in-x-cfn",
            "wavenet-a",
            "wavenet-d",
            "standard-a",
            "standard-d",
            "neural2-a",
            "neural2-d",
            "smtf",
            "kalpana",
            "heera",
            "swara",
            "lekha",
            "neerja",
            "aditi",
            "raveena",
            "kajal",
            "asha",
            "priya",
            "ananya",
            "kavya",
            "isha",
            "diya",
            "veena",
            "sangeeta"
        )

        private val MALE_GENDER_REGEX = Regex(
            "(^|[^a-z])male([^a-z]|$)|gender=male|wavenet-b|wavenet-c|standard-b|standard-c|neural2-b|neural2-c|\\bsmtm|\\bhemant\\b|\\bprabhat\\b|\\bmadhur\\b|\\barjun\\b|\\bkaran\\b|\\bkabir\\b|\\brohan\\b|\\braj\\b|\\bvikram\\b|\\brishi\\b"
        )

        internal fun isKnownFemaleTtsVoice(name: String, featuresJoined: String = ""): Boolean {
            val combined = "${name.lowercase()} ${featuresJoined.lowercase()}"
            return KNOWN_FEMALE_VOICE_TOKENS.any { token -> combined.contains(token) }
        }

        internal fun isKnownHindiMaleTtsVoice(name: String, featuresJoined: String = ""): Boolean {
            if (isKnownFemaleTtsVoice(name, featuresJoined)) return false
            val lower = name.lowercase()
            val featLower = featuresJoined.lowercase()
            if (lower.contains("hi-in-x-hid") || lower.contains("hi-in-x-hie")) return true
            return MALE_GENDER_REGEX.containsMatchIn("$lower $featLower")
        }

        internal fun rankStrictHindiMaleVoiceNames(candidates: List<TtsVoiceDescriptor>): List<String> {
            val strictHindiMale = candidates.filter { c ->
                c.language.equals("hi", ignoreCase = true) &&
                    isKnownHindiMaleTtsVoice(c.name, c.featuresJoined)
            }
            if (strictHindiMale.isEmpty()) return emptyList()

            val offline = strictHindiMale.filter { !it.isNetworkRequired }
            val network = strictHindiMale.filter { it.isNetworkRequired }

            return buildList {
                offline.filter { it.name.lowercase().contains("hi-in-x-hid") }.forEach { add(it.name) }
                offline.filter { it.name.lowercase().contains("hi-in-x-hie") }.forEach { add(it.name) }
                offline.forEach { add(it.name) }
                network.filter { it.name.lowercase().contains("hi-in-x-hid") }.forEach { add(it.name) }
                network.filter { it.name.lowercase().contains("hi-in-x-hie") }.forEach { add(it.name) }
                network.forEach { add(it.name) }
            }.distinct()
        }

        internal fun selectStrictHindiMaleVoiceName(candidates: List<TtsVoiceDescriptor>): String? {
            return rankStrictHindiMaleVoiceNames(candidates).firstOrNull()
        }

        internal fun findAllStrictHindiMaleVoices(voices: Set<Voice>): List<Voice> {
            if (voices.isEmpty()) return emptyList()
            val descriptors = voices.map { v ->
                val featuresStr = runCatching { v.features?.joinToString(" ").orEmpty() }.getOrDefault("")
                TtsVoiceDescriptor(
                    name = v.name.orEmpty(),
                    language = v.locale?.language.orEmpty(),
                    isNetworkRequired = v.isNetworkConnectionRequired,
                    featuresJoined = featuresStr
                )
            }
            val orderedNames = rankStrictHindiMaleVoiceNames(descriptors)
            if (orderedNames.isEmpty()) return emptyList()
            val byName = voices.associateBy { it.name }
            return orderedNames.mapNotNull { byName[it] }
        }

        internal fun findStrictHindiMaleVoice(voices: Set<Voice>): Voice? {
            return findAllStrictHindiMaleVoices(voices).firstOrNull()
        }

        internal fun parseSampleRateFromMime(mimeType: String): Int {
            val match = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE).find(mimeType)
            val rate = match?.groupValues?.getOrNull(1)?.toIntOrNull()
            return if (rate != null && rate in 8_000..48_000) rate else DEFAULT_PCM_SAMPLE_RATE
        }

        internal fun cleanTextForNaturalSpeech(raw: String): String {
            return com.example.ui.sanitizeTextForCleanSpeech(raw)
        }

        internal fun computeSafeMaxChunkChars(engine: TextToSpeech?, desired: Int): Int {
            val platformMax = runCatching {
                @Suppress("DEPRECATION")
                TextToSpeech.getMaxSpeechInputLength()
            }.getOrDefault(4_000)
            // Stay conservatively under Android TTS max input length so Devanagari/multi-byte synthesis never fails
            val safeCap = (platformMax - 200).coerceIn(220, 1_200)
            return desired.coerceIn(180, safeCap)
        }

        internal fun splitChunkInHalf(text: String): List<String> {
            val clean = text.trim()
            if (clean.length < 2) return listOf(clean)
            val mid = clean.length / 2
            val windowStart = (mid - clean.length / 4).coerceAtLeast(1)
            val windowEnd = (mid + clean.length / 4).coerceAtMost(clean.length - 1)
            var splitIdx = -1
            for (i in mid downTo windowStart) {
                if (clean[i] in charArrayOf('।', '.', '!', '?', '\n', ';', ':', ',')) {
                    splitIdx = i + 1
                    break
                }
            }
            if (splitIdx == -1) {
                for (i in mid..windowEnd) {
                    if (clean[i] in charArrayOf('।', '.', '!', '?', '\n', ';', ':', ',')) {
                        splitIdx = i + 1
                        break
                    }
                }
            }
            if (splitIdx == -1) {
                splitIdx = clean.lastIndexOf(' ', mid).takeIf { it > windowStart }
                    ?: clean.indexOf(' ', mid).takeIf { it in (mid + 1) until windowEnd }
                    ?: mid
            }
            val left = clean.substring(0, splitIdx).trim()
            val right = clean.substring(splitIdx).trim()
            return listOf(left, right).filter { it.isNotBlank() }
        }

        private fun splitOversizedSegmentByLimit(segment: String, limit: Int): List<String> {
            val trimmed = segment.trim()
            if (trimmed.isBlank()) return emptyList()
            if (trimmed.length <= limit) return listOf(trimmed)

            val out = mutableListOf<String>()
            val words = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
            var buf = StringBuilder()
            for (word in words) {
                if (word.length > limit) {
                    if (buf.isNotEmpty()) {
                        out.add(buf.toString().trim())
                        buf = StringBuilder()
                    }
                    var offset = 0
                    while (offset < word.length) {
                        val end = (offset + limit).coerceAtMost(word.length)
                        out.add(word.substring(offset, end))
                        offset = end
                    }
                } else if (buf.isEmpty()) {
                    buf.append(word)
                } else if (buf.length + 1 + word.length <= limit) {
                    buf.append(' ').append(word)
                } else {
                    out.add(buf.toString().trim())
                    buf = StringBuilder(word)
                }
            }
            if (buf.isNotEmpty()) {
                out.add(buf.toString().trim())
            }
            return out
        }

        internal fun chunkTextForSeamlessSpeech(
            text: String,
            firstChunkMaxChars: Int = 240,
            nextChunkMaxChars: Int = 420
        ): List<String> {
            val trimmed = text.trim()
            if (trimmed.isBlank()) return emptyList()
            val safeFirst = firstChunkMaxChars.coerceAtLeast(80)
            val safeNext = nextChunkMaxChars.coerceAtLeast(120)
            if (trimmed.length <= safeFirst) return listOf(trimmed)

            // First split by sentence/line boundaries, then split any still-oversized sentence by clause punctuation, then words/chars.
            val rawSentences = trimmed
                .split(Regex("(?<=[.!?।\\n])\\s+|\\r?\\n+"))
                .map { it.trim() }
                .filter { it.isNotBlank() }

            val atomicSegments = mutableListOf<String>()
            for (sentence in rawSentences) {
                val hardCap = if (atomicSegments.isEmpty()) safeFirst else safeNext
                if (sentence.length <= hardCap) {
                    atomicSegments.add(sentence)
                } else {
                    val clauses = sentence
                        .split(Regex("(?<=[,;:—–])\\s+"))
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                    for (clause in clauses) {
                        val activeCap = if (atomicSegments.isEmpty()) safeFirst else safeNext
                        atomicSegments.addAll(splitOversizedSegmentByLimit(clause, activeCap))
                    }
                }
            }

            val chunks = mutableListOf<String>()
            var current = StringBuilder()
            for (seg in atomicSegments) {
                val limit = if (chunks.isEmpty()) safeFirst else safeNext
                if (current.isEmpty()) {
                    if (seg.length <= limit) {
                        current.append(seg)
                    } else {
                        val parts = splitOversizedSegmentByLimit(seg, limit)
                        chunks.addAll(parts.dropLast(1))
                        current = StringBuilder(parts.lastOrNull().orEmpty())
                    }
                } else if (current.length + 1 + seg.length <= limit) {
                    current.append(' ').append(seg)
                } else {
                    chunks.add(current.toString().trim())
                    val newLimit = safeNext
                    if (seg.length <= newLimit) {
                        current = StringBuilder(seg)
                    } else {
                        val parts = splitOversizedSegmentByLimit(seg, newLimit)
                        chunks.addAll(parts.dropLast(1))
                        current = StringBuilder(parts.lastOrNull().orEmpty())
                    }
                }
            }
            if (current.isNotEmpty()) {
                chunks.add(current.toString().trim())
            }
            return chunks.filter { it.isNotBlank() }
        }
    }
}
