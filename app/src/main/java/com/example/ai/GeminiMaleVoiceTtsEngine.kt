package com.example.ai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.example.band.TapMindBandAudioEngine
import com.example.band.TapMindBluetoothBandManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

data class MaleVoicePlaybackState(
    val activeMessageId: Long? = null,
    val isLoading: Boolean = false,
    val isPlaying: Boolean = false,
    val errorHint: String = ""
)

/**
 * Natural Human Male Voice Engine powered exclusively by `gemini-4-live` Bidirectional WebSocket
 * (`AUDIO` modality) using the user's Gemini API Key — ZERO Firebase, ZERO Groq, ZERO robotic TTS.
 */
class GeminiMaleVoiceTtsEngine private constructor(
    private val appContext: Context
) {
    private val bandManager = TapMindBluetoothBandManager.getInstance(appContext)
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(MaleVoicePlaybackState())
    val state: StateFlow<MaleVoicePlaybackState> = _state.asStateFlow()

    @Volatile
    private var playbackJob: Job? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    private val playbackEpoch = AtomicInteger(0)

    private val disconnectListener: () -> Unit = {
        if (bandManager.state.value.hardwareLockEnabled) {
            stopSpeaking()
        }
    }

    init {
        bandManager.registerDisconnectKillSwitch(disconnectListener)
    }

    fun toggleSpeakMessage(messageId: Long, rawText: String) {
        val current = _state.value
        if (current.activeMessageId == messageId && (current.isLoading || current.isPlaying)) {
            stopSpeaking()
            return
        }
        speakMessage(messageId, rawText)
    }

    fun speakMessage(messageId: Long, rawText: String) {
        val cleaned = cleanTextForNaturalSpeech(rawText)
        if (cleaned.isBlank()) return

        stopSpeaking()
        val myEpoch = playbackEpoch.incrementAndGet()

        val bandSnapshot = bandManager.refreshState()
        val preferredBtDevice = bandManager.findAuthorizedBluetoothOutputDevice()
        if (bandSnapshot.hardwareLockEnabled && preferredBtDevice == null) {
            _state.value = MaleVoicePlaybackState(
                activeMessageId = messageId,
                isLoading = false,
                isPlaying = false,
                errorHint = "🔒 Band Hardware Lock ON: Voice केवल आपके Authorized Smart Band पर चलेगी।"
            )
            return
        }

        if (!TapMindDirectAiFallback.hasUserDirectApiKey()) {
            _state.value = MaleVoicePlaybackState(
                activeMessageId = messageId,
                isLoading = false,
                isPlaying = false,
                errorHint = TapMindDirectAiFallback.missingSetupGuidanceHindi()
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
                if (preferredBtDevice != null) {
                    bandManager.stopBandScoMic()
                }
                val chunks = chunkTextForSeamlessSpeech(cleaned)
                var playedAnyChunk = false

                for (chunk in chunks) {
                    currentCoroutineContext().ensureActive()
                    if (playbackEpoch.get() != myEpoch) return@launch

                    val ok = streamChunkWithGemini4LiveMaleVoice(
                        messageId = messageId,
                        chunkText = chunk,
                        preferredBtDevice = preferredBtDevice,
                        hardwareLocked = bandSnapshot.hardwareLockEnabled,
                        myEpoch = myEpoch
                    )
                    if (ok) {
                        playedAnyChunk = true
                    } else if (playbackEpoch.get() != myEpoch) {
                        return@launch
                    }
                }

                if (playbackEpoch.get() == myEpoch) {
                    _state.value = MaleVoicePlaybackState(
                        activeMessageId = if (playedAnyChunk) null else messageId,
                        isLoading = false,
                        isPlaying = false,
                        errorHint = if (playedAnyChunk) "" else "आवाज़ प्ले नहीं हो सकी — Gemini API Key और इंटरनेट चेक करें।"
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Gemini 4 Live Male Voice playback failed: ${t.message}")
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

    fun stopSpeaking() {
        playbackEpoch.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        releaseTrackSafely(activeTrack)
        activeTrack = null
        _state.value = MaleVoicePlaybackState()
    }

    private suspend fun streamChunkWithGemini4LiveMaleVoice(
        messageId: Long,
        chunkText: String,
        preferredBtDevice: AudioDeviceInfo?,
        hardwareLocked: Boolean,
        myEpoch: Int
    ): Boolean {
        val readPrompt = "Read the following message aloud naturally, clearly, and warmly in a human male voice (preserving the exact language, Hindi/Hinglish/English words, and tone without adding any extra commentary):\n\n$chunkText"

        for (voiceName in listOf("Charon", "Fenrir")) {
            currentCoroutineContext().ensureActive()
            if (playbackEpoch.get() != myEpoch) return false

            val directAudio = TapMindDirectAiFallback.generateMaleVoiceAudioWithUserKey(
                promptText = readPrompt,
                voiceName = voiceName
            ) ?: continue

            val (rawBytes, mimeType) = directAudio
            val decoded = decodeAudioPayload(rawBytes, mimeType)
            if (decoded.length <= 0) continue

            val liveBt = bandManager.findAuthorizedBluetoothOutputDevice() ?: preferredBtDevice
            val track = createAudioTrack(
                sampleRate = decoded.sampleRate,
                channels = decoded.channels,
                preferredBtDevice = liveBt,
                requireBtPin = hardwareLocked
            ) ?: continue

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
                    pcmBytes = decoded.bytes,
                    startOffset = decoded.offset,
                    totalLength = decoded.length,
                    hardwareLocked = hardwareLocked,
                    myEpoch = myEpoch
                )
                if (playbackEpoch.get() == myEpoch) {
                    runCatching { Thread.sleep(120L) }
                }
                return true
            } finally {
                releaseTrackSafely(track)
                if (activeTrack === track) activeTrack = null
            }
        }
        return false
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

    private data class DecodedPcm(
        val bytes: ByteArray,
        val offset: Int,
        val length: Int,
        val sampleRate: Int,
        val channels: Int
    )

    private fun decodeAudioPayload(bytes: ByteArray, mimeType: String): DecodedPcm {
        val wav = TapMindBandAudioEngine.parseWavHeader(bytes)
        if (wav != null) {
            return DecodedPcm(
                bytes = bytes,
                offset = wav.dataOffset,
                length = wav.dataLength,
                sampleRate = wav.sampleRate,
                channels = wav.channels
            )
        }
        val parsedRate = parseSampleRateFromMime(mimeType)
        return DecodedPcm(
            bytes = bytes,
            offset = 0,
            length = bytes.size,
            sampleRate = parsedRate,
            channels = 1
        )
    }

    companion object {
        private const val TAG = "GeminiMaleVoiceTTS"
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

        internal fun parseSampleRateFromMime(mimeType: String): Int {
            val match = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE).find(mimeType)
            val rate = match?.groupValues?.getOrNull(1)?.toIntOrNull()
            return if (rate != null && rate in 8_000..48_000) rate else DEFAULT_PCM_SAMPLE_RATE
        }

        internal fun cleanTextForNaturalSpeech(raw: String): String {
            return raw
                .replace(Regex("```[\\s\\S]*?```"), " ")
                .replace(Regex("[*_`#~]+"), "")
                .replace(Regex("^[\\s•\\-]+", RegexOption.MULTILINE), "")
                .replace(Regex("[ \\t]+"), " ")
                .replace(Regex("\\n{3,}"), "\n\n")
                .trim()
        }

        internal fun chunkTextForSeamlessSpeech(
            text: String,
            firstChunkMaxChars: Int = 320,
            nextChunkMaxChars: Int = 850
        ): List<String> {
            val trimmed = text.trim()
            if (trimmed.isBlank()) return emptyList()
            if (trimmed.length <= firstChunkMaxChars) return listOf(trimmed)

            val chunks = mutableListOf<String>()
            val sentences = trimmed
                .split(Regex("(?<=[.!?।\\n])\\s+"))
                .map { it.trim() }
                .filter { it.isNotBlank() }

            var current = StringBuilder()
            for (sentence in sentences) {
                val limit = if (chunks.isEmpty()) firstChunkMaxChars else nextChunkMaxChars
                if (current.isEmpty()) {
                    if (sentence.length <= limit) {
                        current.append(sentence)
                    } else {
                        var wordBuf = StringBuilder()
                        for (word in sentence.split(Regex("\\s+"))) {
                            val activeLimit = if (chunks.isEmpty()) firstChunkMaxChars else nextChunkMaxChars
                            if (wordBuf.isNotEmpty() && wordBuf.length + 1 + word.length > activeLimit) {
                                chunks.add(wordBuf.toString().trim())
                                wordBuf = StringBuilder(word)
                            } else {
                                if (wordBuf.isNotEmpty()) wordBuf.append(' ')
                                wordBuf.append(word)
                            }
                        }
                        if (wordBuf.isNotEmpty()) {
                            current = wordBuf
                        }
                    }
                } else if (current.length + 1 + sentence.length <= limit) {
                    current.append(' ').append(sentence)
                } else {
                    chunks.add(current.toString().trim())
                    current = StringBuilder(sentence)
                }
            }
            if (current.isNotEmpty()) {
                chunks.add(current.toString().trim())
            }
            return chunks
        }
    }
}
