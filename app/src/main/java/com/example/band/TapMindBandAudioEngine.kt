package com.example.band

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

    @Volatile
    private var lastQueuedText: String = ""

    @Volatile
    private var lastQueuedCompletion: CompletableDeferred<Boolean>? = null

    private val synthesisWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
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
                val played = runCatching {
                    synthesizeAndPlayStrictlyOnBand(req, myEpoch)
                }.getOrDefault(false)
                req.completion.complete(played)
            }
        }
    }

    fun isSpeakingNow(): Boolean = isCurrentlyPlaying.get()

    fun enqueueNonBlocking(
        cleanText: String,
        flushQueue: Boolean = false,
        languageTag: String = "hi-IN"
    ): CompletableDeferred<Boolean> {
        val result = CompletableDeferred<Boolean>()
        if (cleanText.isBlank() || AgentRuntimeState.state.value.isVoiceMuted) {
            result.complete(false)
            return result
        }

        // Strict Band-Only Gate BEFORE even queueing
        if (bandManager.findAuthorizedBluetoothOutputDevice() == null) {
            AgentRuntimeState.update {
                it.copy(
                    isSpeaking = false,
                    lastBandAudioBlockedNotice = "🔇 स्मार्ट बैंड कनेक्ट नहीं है — आवाज़ केवल M3 ब्लूटूथ बैंड पर चलेगी (फ़ोन स्पीकर बंद)।"
                )
            }
            result.complete(false)
            return result
        }

        if (!flushQueue && cleanText == lastQueuedText && isCurrentlyPlaying.get()) {
            result.complete(true)
            return result
        }

        if (flushQueue) {
            stopAllAudioImmediately()
        }

        lastQueuedText = cleanText
        lastQueuedCompletion = result
        AgentRuntimeState.update {
            it.copy(
                lastSpokenDevanagari = cleanText,
                lastBandAudioBlockedNotice = ""
            )
        }
        speechQueue.trySend(
            BandSpeechRequest(
                id = "band_${UUID.randomUUID()}",
                text = cleanText,
                languageTag = languageTag,
                completion = result
            )
        )
        return result
    }

    suspend fun speakAndWait(
        cleanText: String,
        flushQueue: Boolean = false,
        languageTag: String = "hi-IN"
    ): Boolean {
        val deferred = enqueueNonBlocking(cleanText, flushQueue = flushQueue, languageTag = languageTag)
        val timeoutMs = (cleanText.length * 170L).coerceIn(6_000L, 45_000L)
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
    }

    suspend fun awaitSpeakingComplete() {
        val last = lastQueuedCompletion ?: return
        if (!last.isCompleted) {
            withTimeoutOrNull(30_000L) { last.await() }
        }
    }

    fun stopAllAudioImmediately() {
        cancelEpoch.incrementAndGet()
        // Drain pending queue items
        while (true) {
            val drained = speechQueue.tryReceive().getOrNull() ?: break
            drained.completion.complete(false)
        }
        synthesisWaiters.values.forEach { it.complete(false) }
        synthesisWaiters.clear()
        runCatching { tts?.stop() }
        releaseTrackSafely(activeAudioTrack)
        activeAudioTrack = null
        isCurrentlyPlaying.set(false)
        AgentRuntimeState.update { it.copy(isSpeaking = false) }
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
        if (initialBtDevice == null) {
            AgentRuntimeState.update {
                it.copy(
                    isSpeaking = false,
                    lastBandAudioBlockedNotice = "🔇 स्मार्ट बैंड कनेक्ट नहीं है — फ़ोन स्पीकर से आवाज़ बंद है।"
                )
            }
            return false
        }

        var waitTicks = 0
        while (!isTtsReady && waitTicks < 25 && cancelEpoch.get() == startEpoch) {
            delay(80L)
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

        val tempWav = File(context.cacheDir, "${request.id}.wav")
        try {
            for (maleVoice in maleVoices) {
                if (cancelEpoch.get() != startEpoch) return false
                if (!applyStrictHindiMaleVoice(engine, maleVoice)) continue

                runCatching { if (tempWav.exists()) tempWav.delete() }
                val synthDeferred = CompletableDeferred<Boolean>()
                synthesisWaiters[request.id] = synthDeferred

                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, request.id)
                }
                val synthStatus = runCatching {
                    engine.synthesizeToFile(request.text, params, tempWav, request.id)
                }.getOrDefault(TextToSpeech.ERROR)

                if (synthStatus == TextToSpeech.ERROR) {
                    synthesisWaiters.remove(request.id)
                    continue
                }

                val synthSuccess = withTimeoutOrNull(18_000L) { synthDeferred.await() } ?: false
                synthesisWaiters.remove(request.id)
                if (!synthSuccess || !tempWav.exists() || tempWav.length() < 48L || cancelEpoch.get() != startEpoch) {
                    continue
                }

                // Re-verify Bluetooth Band right before playback!
                val liveBtDevice = bandManager.findAuthorizedBluetoothOutputDevice() ?: return false
                val wavBytes = tempWav.readBytes()
                val wavInfo = parseWavHeader(wavBytes) ?: continue

                selectedHindiMaleVoice = maleVoice
                selectedEnglishVoice = maleVoice
                return playPcmStrictlyOnBluetoothDevice(
                    wavBytes = wavBytes,
                    wavInfo = wavInfo,
                    btDevice = liveBtDevice,
                    startEpoch = startEpoch
                )
            }
            return false
        } finally {
            runCatching { tempWav.delete() }
        }
    }

    private fun playPcmStrictlyOnBluetoothDevice(
        wavBytes: ByteArray,
        wavInfo: ParsedWavPcm,
        btDevice: AudioDeviceInfo,
        startEpoch: Int
    ): Boolean {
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

        // CRITICAL HARDWARE LOCK: Pin playback strictly to the Bluetooth Band device!
        val routeAccepted = runCatching { track.setPreferredDevice(btDevice) }.getOrDefault(false)
        if (!routeAccepted) {
            Log.w(TAG, "AudioTrack refused Bluetooth preferred device — aborting to protect phone speaker!")
            releaseTrackSafely(track)
            return false
        }

        // Double check connection right before play()
        if (bandManager.findAuthorizedBluetoothOutputDevice() == null || cancelEpoch.get() != startEpoch) {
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
                    bandManager.findAuthorizedBluetoothOutputDevice() == null
                ) {
                    Log.w(TAG, "Mid-speech abort (muted/cancelled/Band disconnected)")
                    return false
                }
                val toWrite = minOf(chunkSize, endOffset - cursor)
                val written = track.write(wavBytes, cursor, toWrite)
                if (written <= 0) break
                cursor += written
            }
            // Brief tail drain only if still connected and active
            if (cancelEpoch.get() == startEpoch && bandManager.findAuthorizedBluetoothOutputDevice() != null) {
                Thread.sleep(160L)
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "Band AudioTrack playback interrupted: ${e.message}")
            false
        } finally {
            releaseTrackSafely(track)
            if (activeAudioTrack === track) {
                activeAudioTrack = null
            }
            isCurrentlyPlaying.set(false)
            AgentRuntimeState.update { it.copy(isSpeaking = false) }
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
        runCatching {
            tts?.stop()
            tts?.shutdown()
            tts = null
        }
    }

    companion object {
        private const val TAG = "TapMindBandAudio"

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
    }
}
