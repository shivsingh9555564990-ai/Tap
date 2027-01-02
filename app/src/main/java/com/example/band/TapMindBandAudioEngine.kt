package com.example.band

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.example.agent.AgentRuntimeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

enum class BandCueTone {
    /** Distinct smooth ascending chime ("झुन्न / टू") played strictly on BT when mic opens. */
    MIC_START_CHIME,
    /** Crisp tactile confirmation click ("टुक") played strictly on BT when command is sent. */
    SENT_CLICK_TONE,
    /** Urgent triple alert pulse for 2-tap Emergency SOS on BT speaker. */
    SOS_ALERT_CHIME,
    /** Soft single ding before 3-tap offline battery/time/status readout. */
    STATUS_INFO_CHIME
}

data class ParsedWavPcm(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val dataOffset: Int,
    val dataLength: Int
)

private data class BandSpeechRequest(
    val id: String,
    val text: String,
    val languageTag: String,
    val tone: BandCueTone? = null,
    val completion: CompletableDeferred<Boolean>
)

/**
 * STRICT BLUETOOTH-BAND-ONLY AUDIO OUTPUT ENGINE.
 *
 * Guarantees ZERO phone speaker output under ALL conditions:
 * 1. NEVER calls TextToSpeech.speak() directly (which could leak to the phone speaker).
 * 2. Synthesizes voice to an off-speaker WAV file via TextToSpeech.synthesizeToFile(...)
 *    and streams raw PCM through an AudioTrack strictly pinned via `setPreferredDevice(btDevice)`.
 * 3. Refuses playback completely if no authorized Bluetooth Smart Band (e.g. M3) is connected.
 * 4. Re-verifies Bluetooth Band connection every ~60ms chunk AND hooks TapMindBluetoothBandManager's
 *    instant disconnect kill-switch to stop & release AudioTrack immediately on disconnect.
 */
class TapMindBandAudioEngine(
    private val context: Context,
    private val bandManager: TapMindBluetoothBandManager
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val speechQueue = Channel<BandSpeechRequest>(Channel.UNLIMITED)

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isTtsReady = false

    @Volatile
    private var selectedHindiMaleVoice: Voice? = null

    @Volatile
    private var selectedEnglishVoice: Voice? = null

    @Volatile
    private var activeAudioTrack: AudioTrack? = null

    private class LiveStreamChannel(
        val isNormalMode: Boolean,
        threadName: String
    ) {
        val lock = Any()

        @Volatile
        var track: AudioTrack? = null

        @Volatile
        var sampleRate: Int = 24_000

        @Volatile
        var framesWritten: Long = 0L

        val epoch = AtomicInteger(0)
        val pendingWriteCount = AtomicInteger(0)
        val writerExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, threadName).apply { isDaemon = true }
        }
    }

    private val normalLiveChannel = LiveStreamChannel(
        isNormalMode = true,
        threadName = "TapMindNormalLiveAudioWriter"
    )
    private val taskLiveChannel = LiveStreamChannel(
        isNormalMode = false,
        threadName = "TapMindTaskLiveAudioWriter"
    )

    @Volatile
    private var liveStreamForNormalMode: Boolean = false

    private fun channelFor(isNormalMode: Boolean): LiveStreamChannel {
        return if (isNormalMode) normalLiveChannel else taskLiveChannel
    }

    private fun hasAnyLiveTrackActive(): Boolean {
        val hasNormal = synchronized(normalLiveChannel.lock) { normalLiveChannel.track != null }
        val hasTask = synchronized(taskLiveChannel.lock) { taskLiveChannel.track != null }
        return hasNormal || hasTask
    }

    @Volatile
    private var lastQueuedText: String = ""

    @Volatile
    private var lastQueuedCompletion: CompletableDeferred<Boolean>? = null

    private val synthesisWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val staticCueWavCache = ConcurrentHashMap<String, Pair<ByteArray, ParsedWavPcm>>()
    private val cancelEpoch = AtomicInteger(0)
    private val isCurrentlyPlaying = AtomicBoolean(false)

    private val disconnectKillSwitch: () -> Unit = {
        stopAllAudioImmediately()
    }

    init {
        bandManager.registerDisconnectKillSwitch(disconnectKillSwitch)
        initOffSpeakerTtsSynthesizer()
        startQueueWorker()
    }

    private fun initOffSpeakerTtsSynthesizer(preferredPackage: String? = null) {
        engineScope.launch {
            runCatching {
                val ttsListener = object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId != null) {
                            synthesisWaiters.remove(utteranceId)?.complete(true)
                        }
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId != null) {
                            synthesisWaiters.remove(utteranceId)?.complete(false)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId != null) {
                            synthesisWaiters.remove(utteranceId)?.complete(false)
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId != null) {
                            synthesisWaiters.remove(utteranceId)?.complete(false)
                        }
                    }
                }
                val initCallback = TextToSpeech.OnInitListener { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val engine = tts ?: return@OnInitListener
                        engineScope.launch {
                            runCatching {
                                var voices = runCatching { engine.voices ?: emptySet() }.getOrDefault(emptySet())
                                var maleList = com.example.ai.GeminiMaleVoiceTtsEngine.findAllStrictHindiMaleVoices(voices)
                                if (maleList.isEmpty()) {
                                    delay(250L)
                                    voices = runCatching { engine.voices ?: emptySet() }.getOrDefault(emptySet())
                                    maleList = com.example.ai.GeminiMaleVoiceTtsEngine.findAllStrictHindiMaleVoices(voices)
                                }

                                val currentPkg = runCatching { engine.defaultEngine }.getOrDefault("")
                                val googlePkg = com.example.ai.GeminiMaleVoiceTtsEngine.GOOGLE_TTS_PACKAGE
                                val hasGoogleTts = runCatching {
                                    engine.engines?.any { it.name == googlePkg } == true
                                }.getOrDefault(false)
                                if (maleList.isEmpty() &&
                                    preferredPackage == null &&
                                    hasGoogleTts &&
                                    !currentPkg.equals(googlePkg, ignoreCase = true)
                                ) {
                                    runCatching { engine.shutdown() }
                                    tts = null
                                    isTtsReady = false
                                    initOffSpeakerTtsSynthesizer(preferredPackage = googlePkg)
                                    return@runCatching
                                }

                                configureVoices(engine)
                                engine.setOnUtteranceProgressListener(ttsListener)
                                isTtsReady = true
                                prewarmStaticCueCache(engine)
                            }
                        }
                    } else if (preferredPackage != null) {
                        initOffSpeakerTtsSynthesizer(preferredPackage = null)
                    } else {
                        Log.w(TAG, "Off-speaker TTS init failed with status=$status")
                    }
                }
                tts = if (preferredPackage.isNullOrBlank()) {
                    TextToSpeech(context.applicationContext, initCallback)
                } else {
                    TextToSpeech(context.applicationContext, initCallback, preferredPackage)
                }
            }.onFailure { e ->
                Log.e(TAG, "Off-speaker TTS creation error: ${e.message}")
            }
        }
    }

    private fun configureVoices(engine: TextToSpeech) {
        val voices = runCatching { engine.voices ?: emptySet() }.getOrDefault(emptySet())
        val resolvedHindiMale = com.example.ai.GeminiMaleVoiceTtsEngine.findStrictHindiMaleVoice(voices)
        selectedHindiMaleVoice = resolvedHindiMale
        selectedEnglishVoice = resolvedHindiMale

        if (resolvedHindiMale != null) {
            runCatching { engine.voice = resolvedHindiMale }
        }
        engine.setPitch(0.88f)
        engine.setSpeechRate(1.06f)
    }

    private suspend fun prewarmStaticCueCache(engine: TextToSpeech) {
        val maleVoice = resolveStrictHindiMaleCandidates(engine).firstOrNull() ?: return
        for (phrase in STATIC_PREWARM_CUES) {
            if (staticCueWavCache.containsKey(phrase) || !isTtsReady) continue
            runCatching {
                if (!applyStrictHindiMaleVoice(engine, maleVoice)) return@runCatching
                val id = "prewarm_${UUID.randomUUID()}"
                val tempWav = File(context.cacheDir, "$id.wav")
                try {
                    val synthDeferred = CompletableDeferred<Boolean>()
                    synthesisWaiters[id] = synthDeferred
                    val params = Bundle().apply {
                        putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id)
                    }
                    val status = engine.synthesizeToFile(phrase, params, tempWav, id)
                    if (status == TextToSpeech.ERROR) {
                        synthesisWaiters.remove(id)
                        return@runCatching
                    }
                    val ok = withTimeoutOrNull(8_000L) { synthDeferred.await() } ?: false
                    synthesisWaiters.remove(id)
                    if (ok && tempWav.exists() && tempWav.length() >= 48L) {
                        val bytes = tempWav.readBytes()
                        val info = parseWavHeader(bytes)
                        if (info != null) {
                            staticCueWavCache[phrase] = bytes to info
                        }
                    }
                } finally {
                    runCatching { tempWav.delete() }
                }
            }
        }
    }

    private fun resolveStrictHindiMaleCandidates(engine: TextToSpeech): List<Voice> {
        val voices = runCatching { engine.voices ?: emptySet() }.getOrDefault(emptySet())
        val all = com.example.ai.GeminiMaleVoiceTtsEngine.findAllStrictHindiMaleVoices(voices)
        val cached = selectedHindiMaleVoice
        return if (all.isNotEmpty()) {
            selectedHindiMaleVoice = all.first()
            selectedEnglishVoice = all.first()
            if (cached != null && all.any { it.name == cached.name }) {
                listOf(cached) + all.filterNot { it.name == cached.name }
            } else {
                all
            }
        } else {
            listOfNotNull(
                cached?.takeIf {
                    !com.example.ai.GeminiMaleVoiceTtsEngine.isKnownFemaleTtsVoice(it.name.orEmpty())
                }
            )
        }
    }

    private fun applyStrictHindiMaleVoice(engine: TextToSpeech, maleVoice: Voice): Boolean {
        return runCatching {
            engine.voice = maleVoice
            val activeName = engine.voice?.name.orEmpty()
            if (activeName.isNotBlank() &&
                com.example.ai.GeminiMaleVoiceTtsEngine.isKnownFemaleTtsVoice(activeName)
            ) {
                return@runCatching false
            }
            engine.setPitch(0.88f)
            engine.setSpeechRate(1.06f)
            true
        }.getOrDefault(false)
    }

    private fun startQueueWorker() {
        engineScope.launch {
            for (req in speechQueue) {
                val myEpoch = cancelEpoch.get()
                runCatching {
                    com.example.music.TapMindMusicPlayerManager
                        .getInstance(context)
                        .pauseForVoiceInteraction()
                }
                val played = runCatching {
                    synthesizeAndPlayStrictlyOnBand(req, myEpoch)
                }.getOrDefault(false)
                req.completion.complete(played)
                if (speechQueue.isEmpty &&
                    !AgentRuntimeState.state.value.isListeningVoice &&
                    !isCurrentlyPlaying.get()
                ) {
                    runCatching {
                        com.example.music.TapMindMusicPlayerManager
                            .getInstance(context)
                            .resumeAfterVoiceInteractionIfAutoPaused()
                    }
                }
            }
        }
    }

    fun isSpeakingNow(): Boolean = isCurrentlyPlaying.get()

    fun enqueueNonBlocking(
        cleanText: String,
        flushQueue: Boolean = false,
        languageTag: String = "hi-IN",
        leadingTone: BandCueTone? = null
    ): CompletableDeferred<Boolean> {
        val result = CompletableDeferred<Boolean>()
        if ((cleanText.isBlank() && leadingTone == null) || AgentRuntimeState.state.value.isVoiceMuted) {
            result.complete(false)
            return result
        }

        // Strict Band-Only Gate BEFORE even queueing (Preview Emulator allowed for testing)
        if (!bandManager.isOutputAudioPermittedNow()) {
            AgentRuntimeState.update {
                it.copy(
                    isSpeaking = false,
                    lastBandAudioBlockedNotice = "🔇 स्मार्ट बैंड कनेक्ट नहीं है — आवाज़ केवल ब्लूटूथ स्पीकर पर चलेगी (फ़ोन स्पीकर बंद)।"
                )
            }
            result.complete(false)
            return result
        }

        if (!flushQueue && leadingTone == null && cleanText.isNotBlank() &&
            cleanText == lastQueuedText && isCurrentlyPlaying.get()
        ) {
            result.complete(true)
            return result
        }

        if (flushQueue) {
            stopAllAudioImmediately()
        }

        if (cleanText.isNotBlank()) {
            lastQueuedText = cleanText
            AgentRuntimeState.update {
                it.copy(
                    lastSpokenDevanagari = cleanText,
                    lastBandAudioBlockedNotice = ""
                )
            }
        }
        lastQueuedCompletion = result
        speechQueue.trySend(
            BandSpeechRequest(
                id = "band_${UUID.randomUUID()}",
                text = cleanText,
                languageTag = languageTag,
                tone = leadingTone,
                completion = result
            )
        )
        return result
    }

    fun enqueueToneNonBlocking(
        tone: BandCueTone,
        flushQueue: Boolean = false
    ): CompletableDeferred<Boolean> {
        return enqueueNonBlocking(
            cleanText = "",
            flushQueue = flushQueue,
            languageTag = "hi-IN",
            leadingTone = tone
        )
    }

    suspend fun playToneAndWait(
        tone: BandCueTone,
        flushQueue: Boolean = false
    ): Boolean {
        val deferred = enqueueToneNonBlocking(tone, flushQueue = flushQueue)
        return withTimeoutOrNull(4_000L) { deferred.await() } ?: false
    }

    suspend fun speakAndWait(
        cleanText: String,
        flushQueue: Boolean = false,
        languageTag: String = "hi-IN",
        leadingTone: BandCueTone? = null
    ): Boolean {
        val deferred = enqueueNonBlocking(
            cleanText = cleanText,
            flushQueue = flushQueue,
            languageTag = languageTag,
            leadingTone = leadingTone
        )
        val timeoutMs = ((cleanText.length * 240L) + 15_000L + if (leadingTone != null) 1_000L else 0L)
            .coerceIn(10_000L, 600_000L)
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
    }

    suspend fun awaitSpeakingComplete() {
        val last = lastQueuedCompletion ?: return
        if (!last.isCompleted) {
            withTimeoutOrNull(600_000L) { last.await() }
        }
    }

    fun stopLiveAudioStreamImmediately(isNormalMode: Boolean? = null) {
        if (isNormalMode == null) {
            normalLiveChannel.epoch.incrementAndGet()
            taskLiveChannel.epoch.incrementAndGet()
            val normalTrack = synchronized(normalLiveChannel.lock) {
                val t = normalLiveChannel.track
                normalLiveChannel.track = null
                normalLiveChannel.framesWritten = 0L
                t
            }
            val taskTrack = synchronized(taskLiveChannel.lock) {
                val t = taskLiveChannel.track
                taskLiveChannel.track = null
                taskLiveChannel.framesWritten = 0L
                t
            }
            releaseTrackSafely(normalTrack)
            releaseTrackSafely(taskTrack)
            val localActive = activeAudioTrack != null
            if (!localActive) {
                isCurrentlyPlaying.set(false)
            }
            AgentRuntimeState.update {
                it.copy(
                    isSpeaking = localActive,
                    isNormalLiveAiStreamingAudio = false,
                    isTaskLiveAiStreamingAudio = false
                )
            }
            return
        }

        val channel = channelFor(isNormalMode)
        channel.epoch.incrementAndGet()
        val trackToRelease = synchronized(channel.lock) {
            val t = channel.track
            channel.track = null
            channel.framesWritten = 0L
            t
        }
        releaseTrackSafely(trackToRelease)
        val otherChannel = channelFor(!isNormalMode)
        val otherHasTrack = synchronized(otherChannel.lock) { otherChannel.track != null }
        val localActive = activeAudioTrack != null
        if (!localActive && !otherHasTrack) {
            isCurrentlyPlaying.set(false)
        }
        AgentRuntimeState.update {
            if (isNormalMode) {
                it.copy(
                    isSpeaking = localActive || otherHasTrack || it.isTaskLiveAiStreamingAudio,
                    isNormalLiveAiStreamingAudio = false
                )
            } else {
                it.copy(
                    isSpeaking = localActive || otherHasTrack || it.isNormalLiveAiStreamingAudio,
                    isTaskLiveAiStreamingAudio = false
                )
            }
        }
    }

    /**
     * Streams a real-time PCM-16 mono audio chunk from Gemini 4 Live WebSocket
     * strictly through the connected Bluetooth Smart Band speaker (`setPreferredDevice`) or Preview Emulator.
     * Serializes AudioTrack writes on a per-mode dedicated writer thread so Normal and Task streams never collide
     * and OkHttp's WebSocket reader never stalls.
     */
    fun writeLiveStreamPcmChunk(
        pcmBytes: ByteArray,
        sampleRate: Int = 24_000,
        isNormalMode: Boolean = false
    ): Boolean {
        if (pcmBytes.isEmpty() || AgentRuntimeState.state.value.isVoiceMuted) {
            return false
        }
        val isPreviewEmu = TapMindBluetoothBandManager.isPreviewEmulatorEnvironment()
        val btDevice = bandManager.findAuthorizedBluetoothOutputDevice()
        if (btDevice == null && !isPreviewEmu) {
            stopLiveAudioStreamImmediately(isNormalMode = isNormalMode)
            AgentRuntimeState.update {
                it.copy(lastBandAudioBlockedNotice = "🔇 स्मार्ट बैंड कनेक्ट नहीं है — फ़ोन स्पीकर से आवाज़ बंद है।")
            }
            return false
        }

        val chunkCopy = pcmBytes.copyOf()
        val safeRate = sampleRate.coerceIn(8_000, 48_000)
        liveStreamForNormalMode = isNormalMode
        val channel = channelFor(isNormalMode)
        val startEpoch = channel.epoch.get()
        isCurrentlyPlaying.set(true)
        AgentRuntimeState.update {
            val updated = it.copy(
                isSpeaking = true,
                lastBandAudioBlockedNotice = ""
            )
            if (isNormalMode) updated.copy(isNormalLiveAiStreamingAudio = true) else updated.copy(isTaskLiveAiStreamingAudio = true)
        }
        channel.pendingWriteCount.incrementAndGet()
        channel.writerExecutor.execute {
            try {
                writeLiveStreamPcmChunkOnWorker(channel, chunkCopy, safeRate, startEpoch)
            } finally {
                channel.pendingWriteCount.decrementAndGet()
            }
        }
        return true
    }

    private fun writeLiveStreamPcmChunkOnWorker(
        channel: LiveStreamChannel,
        pcmBytes: ByteArray,
        safeRate: Int,
        startEpoch: Int
    ): Boolean {
        if (channel.epoch.get() != startEpoch || AgentRuntimeState.state.value.isVoiceMuted) {
            return false
        }
        val isPreviewEmu = TapMindBluetoothBandManager.isPreviewEmulatorEnvironment()
        val btDevice = bandManager.findAuthorizedBluetoothOutputDevice()
        if (btDevice == null && !isPreviewEmu) {
            stopLiveAudioStreamImmediately(isNormalMode = channel.isNormalMode)
            return false
        }

        val track = synchronized(channel.lock) {
            var existing = channel.track
            if (existing != null &&
                (existing.state != AudioTrack.STATE_INITIALIZED || channel.sampleRate != safeRate)
            ) {
                releaseTrackSafely(existing)
                channel.track = null
                channel.framesWritten = 0L
                existing = null
            }
            if (existing == null) {
                if (btDevice != null) {
                    bandManager.stopBandScoMic()
                }
                // Ensure AudioManager isn't left in MODE_IN_COMMUNICATION which can mute USAGE_MEDIA on speakers/BT A2DP
                runCatching {
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    if (am != null && am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        am.mode = AudioManager.MODE_NORMAL
                    }
                }
                val minBuf = AudioTrack.getMinBufferSize(
                    safeRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)
                val built = runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(safeRate)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes((minBuf * 2).coerceAtLeast(8_192))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                }.getOrNull()
                if (built == null) return false
                if (btDevice != null) {
                    val routeAccepted = runCatching { built.setPreferredDevice(btDevice) }.getOrDefault(false)
                    if (!routeAccepted) {
                        Log.w(TAG, "Live stream AudioTrack refused Bluetooth preferred device — aborting!")
                        releaseTrackSafely(built)
                        return false
                    }
                }
                if (!bandManager.isOutputAudioPermittedNow() ||
                    channel.epoch.get() != startEpoch ||
                    AgentRuntimeState.state.value.isVoiceMuted
                ) {
                    releaseTrackSafely(built)
                    return false
                }
                // Zero-delay instant play so first streamed PCM syllable starts immediately with 0ms artificial lag
                runCatching { built.play() }.onFailure {
                    releaseTrackSafely(built)
                    return false
                }
                channel.track = built
                channel.sampleRate = safeRate
                channel.framesWritten = 0L
                built
            } else {
                if (btDevice != null) {
                    runCatching { existing.setPreferredDevice(btDevice) }
                }
                if (existing.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    runCatching { existing.play() }
                }
                existing
            }
        }

        var cursor = 0
        val subChunk = 3200
        while (cursor < pcmBytes.size) {
            if (channel.epoch.get() != startEpoch ||
                AgentRuntimeState.state.value.isVoiceMuted ||
                !bandManager.isOutputAudioPermittedNow()
            ) {
                stopLiveAudioStreamImmediately(isNormalMode = channel.isNormalMode)
                return false
            }
            val toWrite = minOf(subChunk, pcmBytes.size - cursor)
            val written = runCatching { track.write(pcmBytes, cursor, toWrite) }.getOrDefault(-1)
            if (written <= 0) {
                stopLiveAudioStreamImmediately(isNormalMode = channel.isNormalMode)
                return false
            }
            synchronized(channel.lock) {
                channel.framesWritten += (written / 2L)
            }
            cursor += written
        }
        return true
    }

    internal fun computeLiveDrainTimeoutMs(totalFrames: Long, sampleRate: Int, minCeilingMs: Long = 35_000L): Long {
        val safeRate = sampleRate.coerceAtLeast(8_000)
        val estimatedAudioMs = (totalFrames.coerceAtLeast(0L) * 1000L) / safeRate + 2_500L
        return maxOf(minCeilingMs, estimatedAudioMs).coerceIn(300L, 600_000L)
    }

    /**
     * Waits for queued PCM writes & streamed PCM frames in the current live audio turn to finish playing
     * on the Bluetooth Smart Band (or Preview Emulator) before releasing the AudioTrack and reopening the mic.
     * Dynamically scales timeout for arbitrarily long spoken responses without premature cutoff.
     */
    fun finishLiveStreamTurnAndDrain(
        maxWaitMs: Long = 35_000L,
        isNormalMode: Boolean? = null
    ): Boolean {
        val wasNormal = isNormalMode ?: liveStreamForNormalMode
        val channel = channelFor(wasNormal)
        val otherChannel = channelFor(!wasNormal)
        val startEpoch = channel.epoch.get()
        val queueWaitStart = android.os.SystemClock.uptimeMillis()
        while (channel.pendingWriteCount.get() > 0 &&
            channel.epoch.get() == startEpoch &&
            (android.os.SystemClock.uptimeMillis() - queueWaitStart) < 4_000L
        ) {
            Thread.sleep(15L)
        }
        val track = synchronized(channel.lock) { channel.track } ?: run {
            val otherHasTrack = synchronized(otherChannel.lock) { otherChannel.track != null }
            val localActive = activeAudioTrack != null
            AgentRuntimeState.update {
                if (wasNormal) {
                    it.copy(
                        isNormalLiveAiStreamingAudio = false,
                        isSpeaking = localActive || otherHasTrack || it.isTaskLiveAiStreamingAudio
                    )
                } else {
                    it.copy(
                        isTaskLiveAiStreamingAudio = false,
                        isSpeaking = localActive || otherHasTrack || it.isNormalLiveAiStreamingAudio
                    )
                }
            }
            return false
        }
        val sampleRate = channel.sampleRate.coerceAtLeast(8_000)
        val startMs = android.os.SystemClock.uptimeMillis()
        var lastHeadPos = -1L
        var lastHeadAdvanceMs = startMs
        var aborted = false
        try {
            while (channel.epoch.get() == startEpoch &&
                !AgentRuntimeState.state.value.isVoiceMuted &&
                bandManager.isOutputAudioPermittedNow()
            ) {
                val nowMs = android.os.SystemClock.uptimeMillis()
                val framesNow = synchronized(channel.lock) { channel.framesWritten }
                val effectiveWaitCap = computeLiveDrainTimeoutMs(framesNow, sampleRate, maxWaitMs)
                if ((nowMs - startMs) >= effectiveWaitCap) {
                    break
                }
                val played = runCatching {
                    track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                }.getOrDefault(framesNow)
                if (played >= framesNow && channel.pendingWriteCount.get() <= 0) {
                    break
                }
                if (played != lastHeadPos || channel.pendingWriteCount.get() > 0) {
                    lastHeadPos = played
                    lastHeadAdvanceMs = nowMs
                } else if ((nowMs - lastHeadAdvanceMs) >= 3_500L) {
                    Log.w(TAG, "Live AudioTrack playback head stalled for >3.5s; closing drain cleanly")
                    break
                }
                Thread.sleep(25L)
            }
            if (channel.epoch.get() != startEpoch ||
                AgentRuntimeState.state.value.isVoiceMuted ||
                !bandManager.isOutputAudioPermittedNow()
            ) {
                aborted = true
            } else {
                Thread.sleep(40L)
            }
        } catch (_: Throwable) {
            aborted = true
        } finally {
            synchronized(channel.lock) {
                if (channel.track === track) {
                    channel.track = null
                    channel.framesWritten = 0L
                }
            }
            releaseTrackSafely(track)
            val otherHasTrack = synchronized(otherChannel.lock) { otherChannel.track != null }
            val localActive = activeAudioTrack != null
            if (!localActive && !otherHasTrack) {
                isCurrentlyPlaying.set(false)
            }
            AgentRuntimeState.update {
                if (wasNormal) {
                    it.copy(
                        isSpeaking = localActive || otherHasTrack || it.isTaskLiveAiStreamingAudio,
                        isNormalLiveAiStreamingAudio = false
                    )
                } else {
                    it.copy(
                        isSpeaking = localActive || otherHasTrack || it.isNormalLiveAiStreamingAudio,
                        isTaskLiveAiStreamingAudio = false
                    )
                }
            }
        }
        return !aborted
    }

    /**
     * Stops only queued local TTS / WAV synthesis playback while preserving any active WebSocket
     * server PCM AudioTrack in either Normal or Task channel.
     */
    fun stopLocalTtsOnly() {
        cancelEpoch.incrementAndGet()
        while (true) {
            val drained = speechQueue.tryReceive().getOrNull() ?: break
            drained.completion.complete(false)
        }
        synthesisWaiters.values.forEach { it.complete(false) }
        synthesisWaiters.clear()
        runCatching { tts?.stop() }
        releaseTrackSafely(activeAudioTrack)
        activeAudioTrack = null
        val liveStillActive = hasAnyLiveTrackActive()
        if (!liveStillActive) {
            isCurrentlyPlaying.set(false)
            AgentRuntimeState.update { it.copy(isSpeaking = false) }
        }
    }

    fun stopAllAudioImmediately() {
        stopLiveAudioStreamImmediately()
        stopLocalTtsOnly()
        AgentRuntimeState.update {
            it.copy(
                isSpeaking = false,
                isTaskLiveAiStreamingAudio = false,
                isNormalLiveAiStreamingAudio = false
            )
        }
        if (!AgentRuntimeState.state.value.isListeningVoice) {
            runCatching {
                com.example.music.TapMindMusicPlayerManager
                    .getInstance(context)
                    .resumeAfterVoiceInteractionIfAutoPaused()
            }
        }
    }

    private suspend fun synthesizeAndPlayStrictlyOnBand(
        request: BandSpeechRequest,
        startEpoch: Int
    ): Boolean {
        if (AgentRuntimeState.state.value.isVoiceMuted || cancelEpoch.get() != startEpoch) {
            return false
        }

        // Release SCO mic before A2DP speaker playback so M3 speaker sounds loud & crystal clear
        bandManager.stopBandScoMic()

        val initialBtDevice = bandManager.findAuthorizedBluetoothOutputDevice()
        if (initialBtDevice == null && !TapMindBluetoothBandManager.isPreviewEmulatorEnvironment()) {
            AgentRuntimeState.update {
                it.copy(
                    isSpeaking = false,
                    lastBandAudioBlockedNotice = "🔇 स्मार्ट बैंड कनेक्ट नहीं है — फ़ोन स्पीकर से आवाज़ बंद है।"
                )
            }
            return false
        }

        // Play optional synthesized cue chime strictly on Bluetooth before speech (never phone speaker on real device!)
        val tone = request.tone
        var tonePlayed = false
        if (tone != null) {
            val toneSampleRate = 24000
            val tonePcm = generateTonePcm16(tone, sampleRate = toneSampleRate)
            val toneInfo = ParsedWavPcm(
                sampleRate = toneSampleRate,
                channels = 1,
                bitsPerSample = 16,
                dataOffset = 0,
                dataLength = tonePcm.size
            )
            tonePlayed = playPcmStrictlyOnBluetoothDevice(
                wavBytes = tonePcm,
                wavInfo = toneInfo,
                btDevice = initialBtDevice,
                startEpoch = startEpoch
            )
            if (cancelEpoch.get() != startEpoch) return false
        }

        if (request.text.isBlank()) {
            return tonePlayed
        }

        // Fast 0ms RAM cache hit for static Push-to-Talk cues
        val cachedCue = staticCueWavCache[request.text]
        if (cachedCue != null) {
            val liveBtDevice = bandManager.findAuthorizedBluetoothOutputDevice()
            if (liveBtDevice == null && !TapMindBluetoothBandManager.isPreviewEmulatorEnvironment()) return false
            return playPcmStrictlyOnBluetoothDevice(
                wavBytes = cachedCue.first,
                wavInfo = cachedCue.second,
                btDevice = liveBtDevice,
                startEpoch = startEpoch
            )
        }

        var waitTicks = 0
        while (!isTtsReady && waitTicks < 25 && cancelEpoch.get() == startEpoch) {
            delay(60L)
            waitTicks++
        }
        val engine = tts
        if (!isTtsReady || engine == null || cancelEpoch.get() != startEpoch) {
            return false
        }

        var maleVoices = resolveStrictHindiMaleCandidates(engine)
        if (maleVoices.isEmpty()) {
            delay(200L)
            maleVoices = resolveStrictHindiMaleCandidates(engine)
        }
        if (maleVoices.isEmpty()) {
            AgentRuntimeState.update {
                it.copy(
                    isSpeaking = false,
                    lastBandAudioBlockedNotice = "🔇 केवल हिंदी Male Voice उपलब्ध है — फ़ोन TTS Settings में Google Hindi Male voice ऑन करें।"
                )
            }
            return false
        }

        val firstCap = com.example.ai.GeminiMaleVoiceTtsEngine.computeSafeMaxChunkChars(engine, desired = 220)
        val nextCap = com.example.ai.GeminiMaleVoiceTtsEngine.computeSafeMaxChunkChars(engine, desired = 420)
        val chunks = com.example.ai.GeminiMaleVoiceTtsEngine.chunkTextForSeamlessSpeech(
            text = request.text,
            firstChunkMaxChars = firstCap,
            nextChunkMaxChars = nextCap
        )
        if (chunks.isEmpty()) return tonePlayed

        var playedAnyChunk = tonePlayed
        for (chunk in chunks) {
            if (cancelEpoch.get() != startEpoch || AgentRuntimeState.state.value.isVoiceMuted) {
                break
            }
            val chunkOk = synthesizeAndPlayChunkResilient(
                engine = engine,
                maleVoices = maleVoices,
                chunkText = chunk,
                utIdBase = "${request.id}_${UUID.randomUUID().toString().take(8)}",
                startEpoch = startEpoch,
                allowCacheSave = (chunks.size == 1)
            )
            if (chunkOk) {
                playedAnyChunk = true
            } else if (cancelEpoch.get() != startEpoch || !bandManager.isOutputAudioPermittedNow()) {
                break
            }
        }
        return playedAnyChunk
    }

    private suspend fun synthesizeAndPlayChunkResilient(
        engine: TextToSpeech,
        maleVoices: List<Voice>,
        chunkText: String,
        utIdBase: String,
        startEpoch: Int,
        allowCacheSave: Boolean,
        splitDepth: Int = 0
    ): Boolean {
        val clean = chunkText.trim()
        if (clean.isBlank() || cancelEpoch.get() != startEpoch) return false

        val tempWav = File(context.cacheDir, "$utIdBase.wav")
        try {
            for (maleVoice in maleVoices) {
                if (cancelEpoch.get() != startEpoch) return false
                if (!applyStrictHindiMaleVoice(engine, maleVoice)) continue

                runCatching { if (tempWav.exists()) tempWav.delete() }
                val uttId = "${utIdBase}_${UUID.randomUUID().toString().take(6)}"
                val synthDeferred = CompletableDeferred<Boolean>()
                synthesisWaiters[uttId] = synthDeferred

                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, uttId)
                }
                val synthStatus = runCatching {
                    engine.synthesizeToFile(clean, params, tempWav, uttId)
                }.getOrDefault(TextToSpeech.ERROR)

                if (synthStatus == TextToSpeech.ERROR) {
                    synthesisWaiters.remove(uttId)
                    continue
                }

                val synthTimeoutMs = (clean.length * 60L).coerceIn(18_000L, 60_000L)
                val synthSuccess = withTimeoutOrNull(synthTimeoutMs) { synthDeferred.await() } ?: false
                synthesisWaiters.remove(uttId)
                if (!synthSuccess || !tempWav.exists() || tempWav.length() < 48L || cancelEpoch.get() != startEpoch) {
                    continue
                }

                // Re-verify Bluetooth Band (or Preview Emulator) right before playback!
                val liveBtDevice = bandManager.findAuthorizedBluetoothOutputDevice()
                if (liveBtDevice == null && !TapMindBluetoothBandManager.isPreviewEmulatorEnvironment()) return false
                val wavBytes = tempWav.readBytes()
                val wavInfo = parseWavHeader(wavBytes) ?: continue

                if (allowCacheSave && clean in STATIC_PREWARM_CUES) {
                    staticCueWavCache[clean] = wavBytes to wavInfo
                }

                selectedHindiMaleVoice = maleVoice
                selectedEnglishVoice = maleVoice
                return playPcmStrictlyOnBluetoothDevice(
                    wavBytes = wavBytes,
                    wavInfo = wavInfo,
                    btDevice = liveBtDevice,
                    startEpoch = startEpoch
                )
            }
        } finally {
            runCatching { tempWav.delete() }
        }

        // Self-healing fallback: split failed chunk in half and retry up to 3 levels so long replies never die silently!
        if (cancelEpoch.get() == startEpoch && splitDepth < 3 && clean.length >= 90) {
            val halves = com.example.ai.GeminiMaleVoiceTtsEngine.splitChunkInHalf(clean)
            if (halves.size == 2) {
                var anyHalfOk = false
                for ((idx, half) in halves.withIndex()) {
                    if (cancelEpoch.get() != startEpoch || !bandManager.isOutputAudioPermittedNow()) {
                        return false
                    }
                    if (synthesizeAndPlayChunkResilient(
                            engine = engine,
                            maleVoices = maleVoices,
                            chunkText = half,
                            utIdBase = "${utIdBase}_h$idx",
                            startEpoch = startEpoch,
                            allowCacheSave = false,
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

    private fun playPcmStrictlyOnBluetoothDevice(
        wavBytes: ByteArray,
        wavInfo: ParsedWavPcm,
        btDevice: AudioDeviceInfo?,
        startEpoch: Int
    ): Boolean {
        if (btDevice == null && !TapMindBluetoothBandManager.isPreviewEmulatorEnvironment()) {
            return false
        }
        val channelMask = if (wavInfo.channels >= 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val encoding = when (wavInfo.bitsPerSample) {
            8 -> AudioFormat.ENCODING_PCM_8BIT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }

        val minBuf = AudioTrack.getMinBufferSize(wavInfo.sampleRate, channelMask, encoding)
            .coerceAtLeast(4096)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val audioFormat = AudioFormat.Builder()
            .setSampleRate(wavInfo.sampleRate)
            .setEncoding(encoding)
            .setChannelMask(channelMask)
            .build()

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return false

        // CRITICAL HARDWARE LOCK: Pin playback strictly to the Bluetooth Band device on real physical devices!
        if (btDevice != null) {
            val routeAccepted = runCatching { track.setPreferredDevice(btDevice) }.getOrDefault(false)
            if (!routeAccepted) {
                Log.w(TAG, "AudioTrack refused Bluetooth preferred device — aborting to protect phone speaker!")
                releaseTrackSafely(track)
                return false
            }
        }

        // Double check connection right before play()
        if (!bandManager.isOutputAudioPermittedNow() || cancelEpoch.get() != startEpoch) {
            releaseTrackSafely(track)
            return false
        }

        activeAudioTrack = track
        isCurrentlyPlaying.set(true)
        AgentRuntimeState.update { it.copy(isSpeaking = true) }

        return try {
            track.play()
            val endOffset = (wavInfo.dataOffset + wavInfo.dataLength).coerceAtMost(wavBytes.size)
            var cursor = wavInfo.dataOffset
            val chunkSize = 3200 // ~60–100ms chunks for rapid disconnect checking

            while (cursor < endOffset) {
                if (cancelEpoch.get() != startEpoch ||
                    AgentRuntimeState.state.value.isVoiceMuted ||
                    !bandManager.isOutputAudioPermittedNow()
                ) {
                    Log.w(TAG, "Mid-speech abort (muted/cancelled/Band disconnected)")
                    return false
                }
                val toWrite = minOf(chunkSize, endOffset - cursor)
                val written = track.write(wavBytes, cursor, toWrite)
                if (written <= 0) break
                cursor += written
            }
            // Wait cleanly until AudioTrack finishes playing all written frames (abort immediately on cancel/mute/disconnect).
            val bytesPerFrame = (if (wavInfo.channels >= 2) 2 else 1) * (if (wavInfo.bitsPerSample == 8) 1 else 2)
            val totalFramesWritten = ((endOffset - wavInfo.dataOffset) / bytesPerFrame.coerceAtLeast(1)).coerceAtLeast(0)
            val drainStartMs = android.os.SystemClock.uptimeMillis()
            val maxDrainMs = ((totalFramesWritten * 1000L) / wavInfo.sampleRate.coerceAtLeast(8000) + 1_200L)
                .coerceIn(350L, 120_000L)
            var abortedMidDrain = false
            while (cancelEpoch.get() == startEpoch &&
                !AgentRuntimeState.state.value.isVoiceMuted &&
                bandManager.isOutputAudioPermittedNow() &&
                (android.os.SystemClock.uptimeMillis() - drainStartMs) < maxDrainMs
            ) {
                val playedFrames = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(totalFramesWritten.toLong())
                if (playedFrames >= totalFramesWritten.toLong()) {
                    break
                }
                Thread.sleep(30L)
            }
            if (cancelEpoch.get() != startEpoch ||
                AgentRuntimeState.state.value.isVoiceMuted ||
                !bandManager.isOutputAudioPermittedNow()
            ) {
                abortedMidDrain = true
            } else {
                // Brief Bluetooth A2DP tail settle so last syllable is never clipped
                Thread.sleep(160L)
            }
            if (!abortedMidDrain) {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.stop()
                    }
                }
            }
            !abortedMidDrain
        } catch (e: Throwable) {
            Log.w(TAG, "Band AudioTrack playback interrupted: ${e.message}")
            false
        } finally {
            releaseTrackSafely(track)
            if (activeAudioTrack === track) {
                activeAudioTrack = null
            }
            val anyLiveActive = hasAnyLiveTrackActive()
            isCurrentlyPlaying.set(anyLiveActive)
            AgentRuntimeState.update {
                it.copy(
                    isSpeaking = anyLiveActive ||
                        it.isNormalLiveAiStreamingAudio ||
                        it.isTaskLiveAiStreamingAudio
                )
            }
        }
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

    fun shutdown() {
        bandManager.unregisterDisconnectKillSwitch(disconnectKillSwitch)
        stopAllAudioImmediately()
        runCatching { normalLiveChannel.writerExecutor.shutdownNow() }
        runCatching { taskLiveChannel.writerExecutor.shutdownNow() }
        runCatching {
            tts?.stop()
            tts?.shutdown()
            tts = null
        }
    }

    companion object {
        private const val TAG = "TapMindBandAudio"
        private val STATIC_PREWARM_CUES = setOf(
            "मैं सुन रहा हूँ।",
            "हाँ, मैं सुन रहा हूँ, बोलिए।",
            "मैंने भेज दिया है, आपका काम चल रहा है।"
        )

        /**
         * Parses a standard RIFF/WAVE header (even with extra metadata chunks before 'data')
         * to extract PCM format parameters and exact raw audio data offset/length.
         */
        fun parseWavHeader(bytes: ByteArray): ParsedWavPcm? {
            if (bytes.size < 44) return null
            val riff = String(bytes, 0, 4, Charsets.US_ASCII)
            val wave = String(bytes, 8, 4, Charsets.US_ASCII)
            if (riff != "RIFF" || wave != "WAVE") return null

            var sampleRate = 22050
            var channels = 1
            var bitsPerSample = 16
            var dataOffset = -1
            var dataLength = 0

            var offset = 12
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            while (offset + 8 <= bytes.size) {
                val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
                val chunkSize = bb.getInt(offset + 4)
                val payloadStart = offset + 8
                if (chunkSize < 0) break

                when (chunkId) {
                    "fmt " -> {
                        if (payloadStart + 16 <= bytes.size) {
                            channels = bb.getShort(payloadStart + 2).toInt().coerceAtLeast(1)
                            sampleRate = bb.getInt(payloadStart + 4).coerceAtLeast(8000)
                            bitsPerSample = bb.getShort(payloadStart + 14).toInt().coerceAtLeast(8)
                        }
                    }
                    "data" -> {
                        dataOffset = payloadStart
                        dataLength = chunkSize.coerceAtMost(bytes.size - payloadStart)
                        break
                    }
                }
                val paddedSize = chunkSize + (chunkSize and 1)
                val nextOffset = payloadStart + paddedSize
                if (nextOffset <= offset) break
                offset = nextOffset
            }

            if (dataOffset < 0 || dataLength <= 0) return null
            return ParsedWavPcm(
                sampleRate = sampleRate,
                channels = channels,
                bitsPerSample = bitsPerSample,
                dataOffset = dataOffset,
                dataLength = dataLength
            )
        }

        /**
         * Pure-Kotlin PCM-16 mono waveform generator for Bluetooth cue chimes.
         */
        fun generateTonePcm16(tone: BandCueTone, sampleRate: Int = 24000): ByteArray {
            data class ToneSegment(
                val startFreqHz: Double,
                val endFreqHz: Double,
                val durationMs: Int,
                val amplitude: Double,
                val gapAfterMs: Int = 0
            )

            val segments = when (tone) {
                BandCueTone.MIC_START_CHIME -> listOf(
                    ToneSegment(startFreqHz = 520.0, endFreqHz = 690.0, durationMs = 85, amplitude = 0.55, gapAfterMs = 20),
                    ToneSegment(startFreqHz = 690.0, endFreqHz = 960.0, durationMs = 110, amplitude = 0.62, gapAfterMs = 30)
                )
                BandCueTone.SENT_CLICK_TONE -> listOf(
                    ToneSegment(startFreqHz = 820.0, endFreqHz = 460.0, durationMs = 68, amplitude = 0.65, gapAfterMs = 25)
                )
                BandCueTone.SOS_ALERT_CHIME -> listOf(
                    ToneSegment(startFreqHz = 980.0, endFreqHz = 980.0, durationMs = 70, amplitude = 0.72, gapAfterMs = 45),
                    ToneSegment(startFreqHz = 980.0, endFreqHz = 980.0, durationMs = 70, amplitude = 0.72, gapAfterMs = 45),
                    ToneSegment(startFreqHz = 1160.0, endFreqHz = 880.0, durationMs = 100, amplitude = 0.75, gapAfterMs = 25)
                )
                BandCueTone.STATUS_INFO_CHIME -> listOf(
                    ToneSegment(startFreqHz = 660.0, endFreqHz = 660.0, durationMs = 95, amplitude = 0.50, gapAfterMs = 25)
                )
            }

            val totalSamples = segments.sumOf { ((it.durationMs + it.gapAfterMs) * sampleRate) / 1000 }
            val out = ByteArray(totalSamples * 2)
            val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            var phase = 0.0

            for (seg in segments) {
                val segSamples = (seg.durationMs * sampleRate) / 1000
                val gapSamples = (seg.gapAfterMs * sampleRate) / 1000
                val fadeSamples = (segSamples / 8).coerceAtLeast(1)

                for (i in 0 until segSamples) {
                    val progress = i.toDouble() / segSamples.coerceAtLeast(1)
                    val freq = seg.startFreqHz + (seg.endFreqHz - seg.startFreqHz) * progress
                    phase += 2.0 * PI * freq / sampleRate
                    val attack = if (i < fadeSamples) i.toDouble() / fadeSamples else 1.0
                    val decay = exp(-2.8 * progress)
                    val tailFade = if (i > segSamples - fadeSamples) {
                        (segSamples - i).toDouble() / fadeSamples
                    } else 1.0
                    val env = attack * decay * tailFade
                    val wave = sin(phase) + 0.18 * sin(phase * 2.0)
                    val sample = (wave * env * seg.amplitude * 28000.0)
                        .toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    bb.putShort(sample.toShort())
                }
                repeat(gapSamples) {
                    bb.putShort(0)
                }
                phase = 0.0
            }
            return out
        }
    }
}
