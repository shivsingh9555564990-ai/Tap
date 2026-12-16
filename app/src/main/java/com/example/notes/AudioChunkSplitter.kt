package com.example.notes

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

data class AudioChunkSplitResult(
    val chunkFiles: List<File>,
    val mimeType: String,
    val isTemporary: Boolean
) {
    fun cleanupTemporaryChunks() {
        if (!isTemporary) return
        for (f in chunkFiles) {
            runCatching { f.delete() }
        }
    }
}

/**
 * Lossless on-device MP4/M4A audio splitter powered by Android's native [MediaExtractor] and [MediaMuxer].
 *
 * Allows arbitrarily long lecture recordings (1 hour, 3 hours, 6+ hours) to be transcribed cleanly
 * via Groq Whisper without EVER hitting Groq's 25 MB per-upload HTTP 413 limit or running out of RAM.
 */
object AudioChunkSplitter {
    private const val TAG = "AudioChunkSplitter"

    // Stay safely below Groq Whisper's 25 MB hard upload cap and keep each chunk snappy (<12 min)
    const val MAX_SINGLE_UPLOAD_BYTES: Long = 14L * 1024L * 1024L
    const val MAX_CHUNK_DURATION_US: Long = 12L * 60L * 1_000_000L
    private const val SINGLE_PASS_MAX_DURATION_US: Long = 15L * 60L * 1_000_000L
    private const val READ_BUFFER_BYTES: Int = 256 * 1024

    fun detectMimeType(file: File): String = when (file.extension.lowercase()) {
        "mp3" -> "audio/mp3"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "3gp" -> "audio/3gpp"
        "amr" -> "audio/amr"
        "aac" -> "audio/aac"
        else -> "audio/mp4"
    }

    /**
     * Splits [audioFile] into sequential <=14 MB / <=12-minute `.m4a` chunks inside [tempDir]
     * whenever the recording is large or long. Short recordings (<=14 MB and <=15 min) pass
     * straight through with zero copying overhead.
     */
    fun splitAudioFileForWhisper(
        audioFile: File,
        tempDir: File
    ): AudioChunkSplitResult {
        val origMime = detectMimeType(audioFile)
        val fileBytes = audioFile.length()

        // Inspect actual duration via MediaExtractor when possible
        val extractor = MediaExtractor()
        var audioTrackIndex = -1
        var audioFormat: MediaFormat? = null
        var durationUs = 0L

        try {
            extractor.setDataSource(audioFile.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/", ignoreCase = true)) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        durationUs = runCatching { fmt.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
                    }
                    break
                }
            }

            // Short & compact recordings need zero splitting
            if (fileBytes <= MAX_SINGLE_UPLOAD_BYTES &&
                (durationUs <= 0L || durationUs <= SINGLE_PASS_MAX_DURATION_US)
            ) {
                return AudioChunkSplitResult(
                    chunkFiles = listOf(audioFile),
                    mimeType = origMime,
                    isTemporary = false
                )
            }

            // Can only losslessly remux MP4-compatible codecs (AAC / MP4A) via MUXER_OUTPUT_MPEG_4
            val trackMime = audioFormat?.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()
            val canMuxMp4 = audioTrackIndex >= 0 && audioFormat != null &&
                (trackMime.contains("mp4a") || trackMime.contains("aac") || audioFile.extension.equals("m4a", ignoreCase = true))

            if (!canMuxMp4) {
                Log.w(TAG, "Audio track mime='$trackMime' cannot be remuxed into MP4 chunks; passing original file")
                return AudioChunkSplitResult(
                    chunkFiles = listOf(audioFile),
                    mimeType = origMime,
                    isTemporary = false
                )
            }

            tempDir.mkdirs()
            extractor.selectTrack(audioTrackIndex)

            val createdChunks = mutableListOf<File>()
            val bufferSize = runCatching {
                audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(64 * 1024, 1024 * 1024)
            }.getOrDefault(READ_BUFFER_BYTES)
            val byteBuffer = ByteBuffer.allocate(bufferSize)
            val bufferInfo = MediaCodec.BufferInfo()

            var chunkIndex = 0
            var muxer: MediaMuxer? = null
            var muxTrackIndex = -1
            var currentChunkFile: File? = null
            var chunkStartPtsUs = -1L
            var chunkLastPtsUs = 0L
            var chunkBytesWritten = 0L
            var chunkSampleCount = 0

            fun finishCurrentChunk() {
                val activeMuxer = muxer ?: return
                val activeFile = currentChunkFile
                runCatching { activeMuxer.stop() }
                runCatching { activeMuxer.release() }
                muxer = null
                muxTrackIndex = -1
                currentChunkFile = null
                if (activeFile != null && activeFile.exists() && activeFile.length() > 512L && chunkSampleCount > 0) {
                    createdChunks.add(activeFile)
                } else {
                    runCatching { activeFile?.delete() }
                }
            }

            fun openNextChunk(firstSamplePtsUs: Long) {
                chunkIndex++
                val file = File(tempDir, "tapmind_chunk_${System.currentTimeMillis()}_$chunkIndex.m4a")
                val newMuxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val newTrackIdx = newMuxer.addTrack(audioFormat)
                newMuxer.start()
                muxer = newMuxer
                muxTrackIndex = newTrackIdx
                currentChunkFile = file
                chunkStartPtsUs = firstSamplePtsUs
                chunkLastPtsUs = 0L
                chunkBytesWritten = 0L
                chunkSampleCount = 0
            }

            try {
                while (true) {
                    byteBuffer.clear()
                    val sampleSize = extractor.readSampleData(byteBuffer, 0)
                    if (sampleSize < 0) break

                    val sampleTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                    if (muxer == null) {
                        openNextChunk(sampleTimeUs)
                    }

                    val elapsedUs = (sampleTimeUs - chunkStartPtsUs).coerceAtLeast(0L)
                    if (chunkSampleCount > 0 &&
                        (elapsedUs >= MAX_CHUNK_DURATION_US || chunkBytesWritten + sampleSize >= MAX_SINGLE_UPLOAD_BYTES)
                    ) {
                        finishCurrentChunk()
                        openNextChunk(sampleTimeUs)
                    }

                    val rebasedPtsUs = (sampleTimeUs - chunkStartPtsUs).coerceAtLeast(chunkLastPtsUs)
                    chunkLastPtsUs = rebasedPtsUs

                    bufferInfo.offset = 0
                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = rebasedPtsUs
                    bufferInfo.flags = mapExtractorFlagsToCodecFlags(extractor.sampleFlags)

                    byteBuffer.position(0)
                    byteBuffer.limit(sampleSize)
                    muxer?.writeSampleData(muxTrackIndex, byteBuffer, bufferInfo)
                    chunkBytesWritten += sampleSize
                    chunkSampleCount++

                    if (!extractor.advance()) break
                }
                finishCurrentChunk()
            } catch (e: Throwable) {
                Log.w(TAG, "MP4 chunk splitting failed mid-stream: ${e.message}")
                runCatching { muxer?.stop() }
                runCatching { muxer?.release() }
                createdChunks.forEach { runCatching { it.delete() } }
                runCatching { currentChunkFile?.delete() }
                return AudioChunkSplitResult(
                    chunkFiles = listOf(audioFile),
                    mimeType = origMime,
                    isTemporary = false
                )
            }

            if (createdChunks.isEmpty()) {
                return AudioChunkSplitResult(
                    chunkFiles = listOf(audioFile),
                    mimeType = origMime,
                    isTemporary = false
                )
            }

            Log.i(
                TAG,
                "Split ${audioFile.name} (${fileBytes / 1024} KB) into ${createdChunks.size} lossless .m4a chunks for Whisper"
            )
            return AudioChunkSplitResult(
                chunkFiles = createdChunks,
                mimeType = "audio/mp4",
                isTemporary = true
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Audio inspection/splitting skipped (${t.message}); using original file")
            return AudioChunkSplitResult(
                chunkFiles = listOf(audioFile),
                mimeType = origMime,
                isTemporary = false
            )
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun mapExtractorFlagsToCodecFlags(sampleFlags: Int): Int {
        var flags = 0
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        return flags
    }
}
