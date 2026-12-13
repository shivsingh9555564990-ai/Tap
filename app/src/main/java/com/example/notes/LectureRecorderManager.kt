package com.example.notes

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import com.example.agent.AgentRuntimeState
import com.example.agent.LectureMicSource
import com.example.agent.PermissionUtils
import com.example.band.TapMindBluetoothBandManager
import java.io.File

data class RecordedLectureAudio(
    val audioFile: File,
    val durationSeconds: Int,
    val micSource: LectureMicSource
)

/**
 * Continuous background Classroom / Meeting Audio Recorder.
 * Records AAC M4A (16kHz, 24kbps mono) inside app-scoped filesDir so even 60-minute
 * lectures stay ~10.8 MB (well within Firebase AI inline audio upload limits) and require
 * zero external storage permissions.
 */
class LectureRecorderManager(
    private val context: Context,
    private val bandManager: TapMindBluetoothBandManager
) {
    private var mediaRecorder: MediaRecorder? = null
    private var currentFile: File? = null
    private var startedAtMs: Long = 0L
    private var activeMicSource: LectureMicSource = LectureMicSource.BAND_MIC

    @Volatile
    var isRecording: Boolean = false
        private set

    fun startRecording(micSource: LectureMicSource): Boolean {
        if (isRecording) return true
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            Log.w(TAG, "Cannot start lecture recording: RECORD_AUDIO permission missing")
            return false
        }

        val dir = File(context.filesDir, "tapmind_recordings").apply { mkdirs() }
        val outFile = File(dir, "lecture_${System.currentTimeMillis()}.m4a")
        activeMicSource = micSource

        if (micSource == LectureMicSource.BAND_MIC && bandManager.state.value.isAuthorizedBandConnected) {
            bandManager.startBandScoMic()
        } else {
            bandManager.stopBandScoMic()
        }

        val recorder = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context.applicationContext)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
        }.getOrNull() ?: return false

        return try {
            val audioSource = if (micSource == LectureMicSource.BAND_MIC &&
                bandManager.state.value.isAuthorizedBandConnected
            ) {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } else {
                MediaRecorder.AudioSource.MIC
            }
            recorder.setAudioSource(audioSource)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioChannels(1)
            recorder.setAudioSamplingRate(16_000)
            recorder.setAudioEncodingBitRate(24_000)
            recorder.setOutputFile(outFile.absolutePath)
            recorder.prepare()
            recorder.start()

            mediaRecorder = recorder
            currentFile = outFile
            startedAtMs = System.currentTimeMillis()
            isRecording = true
            AgentRuntimeState.update {
                it.copy(
                    isRecordingLecture = true,
                    lectureRecordingSeconds = 0,
                    lectureMicSource = micSource
                )
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start MediaRecorder: ${e.message}")
            runCatching { recorder.release() }
            runCatching { outFile.delete() }
            bandManager.stopBandScoMic()
            isRecording = false
            AgentRuntimeState.update { it.copy(isRecordingLecture = false, lectureRecordingSeconds = 0) }
            false
        }
    }

    fun getElapsedSeconds(): Int {
        if (!isRecording || startedAtMs <= 0L) return 0
        return ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt().coerceAtLeast(0)
    }

    fun stopRecording(): RecordedLectureAudio? {
        if (!isRecording) return null
        val elapsedSec = getElapsedSeconds().coerceAtLeast(1)
        val file = currentFile
        val source = activeMicSource

        runCatching { mediaRecorder?.stop() }
            .onFailure { Log.w(TAG, "MediaRecorder stop warning: ${it.message}") }
        runCatching { mediaRecorder?.reset() }
        runCatching { mediaRecorder?.release() }

        mediaRecorder = null
        currentFile = null
        isRecording = false
        bandManager.stopBandScoMic()
        AgentRuntimeState.update {
            it.copy(
                isRecordingLecture = false,
                lectureRecordingSeconds = 0
            )
        }

        if (file == null || !file.exists() || file.length() < 512L) {
            runCatching { file?.delete() }
            return null
        }
        return RecordedLectureAudio(
            audioFile = file,
            durationSeconds = elapsedSec,
            micSource = source
        )
    }

    fun cancelAndCleanup() {
        val result = stopRecording()
        runCatching { result?.audioFile?.delete() }
    }

    companion object {
        private const val TAG = "TapMindLectureRec"
    }
}
