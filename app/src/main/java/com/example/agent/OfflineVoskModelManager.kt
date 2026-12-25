package com.example.agent

import android.content.Context
import android.util.Log
import com.example.band.TapMindUtilityEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Manages on-device offline Vosk speech recognition models (Hindi Devanagari + Indian English)
 * stored permanently in app internal storage (`filesDir/tapmind_vosk_models/`).
 *
 * Once downloaded a single time (~36-42 MB), voice wake-word ("Hey Mind") and 1st-click dictation
 * execute 100% offline at zero latency with zero cloud audio uploads.
 */
object OfflineVoskModelManager {

    private const val TAG = "OfflineVoskMgr"
    private const val MODELS_ROOT_DIR = "tapmind_vosk_models"

    const val HINDI_MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip"
    const val ENGLISH_IN_MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"

    const val ENGLISH_WAKE_GRAMMAR_JSON =
        """["hey mind", "hey tapmind", "hey tap mind", "he mind", "hi mind", "ok mind", "hay mind", "oye mind", "[unk]"]"""
    const val HINDI_WAKE_GRAMMAR_JSON =
        """["हे माइंड", "हे टैपमाइंड", "हे टैप माइंड", "ओके माइंड", "हाय माइंड", "अरे माइंड", "[unk]"]"""

    private val jsonParser = Json { ignoreUnknownKeys = true }
    private val provisionMutex = Mutex()
    private val loadedModels = ConcurrentHashMap<OfflineVoiceLanguage, Model>()

    @Volatile
    private var logLevelConfigured = false

    private val downloadClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun modelUrlFor(lang: OfflineVoiceLanguage): String = when (lang) {
        OfflineVoiceLanguage.HINDI -> HINDI_MODEL_URL
        OfflineVoiceLanguage.ENGLISH_IN -> ENGLISH_IN_MODEL_URL
    }

    fun wakeGrammarFor(lang: OfflineVoiceLanguage): String = when (lang) {
        OfflineVoiceLanguage.HINDI -> HINDI_WAKE_GRAMMAR_JSON
        OfflineVoiceLanguage.ENGLISH_IN -> ENGLISH_WAKE_GRAMMAR_JSON
    }

    fun getModelDir(context: Context, lang: OfflineVoiceLanguage): File {
        val root = File(context.applicationContext.filesDir, MODELS_ROOT_DIR)
        return File(root, lang.code)
    }

    fun isModelInstalledOnDisk(context: Context, lang: OfflineVoiceLanguage): Boolean {
        return isValidExtractedModelDir(getModelDir(context, lang))
    }

    fun isValidExtractedModelDir(dir: File): Boolean {
        if (!dir.exists() || !dir.isDirectory) return false
        val hasConf = File(dir, "conf/mfcc.conf").exists() || File(dir, "conf/model.conf").exists()
        val hasAm = File(dir, "am/final.mdl").exists() || File(dir, "final.mdl").exists()
        val hasGraph = File(dir, "graph").isDirectory || File(dir, "ivector").isDirectory
        return hasConf && hasAm && hasGraph
    }

    fun getLoadedModelOrNull(lang: OfflineVoiceLanguage): Model? = loadedModels[lang]

    fun getBestLoadedWakeModel(): Pair<OfflineVoiceLanguage, Model>? {
        loadedModels[OfflineVoiceLanguage.ENGLISH_IN]?.let {
            return OfflineVoiceLanguage.ENGLISH_IN to it
        }
        loadedModels[OfflineVoiceLanguage.HINDI]?.let {
            return OfflineVoiceLanguage.HINDI to it
        }
        return null
    }

    fun getBestLoadedDictationModel(preferred: OfflineVoiceLanguage): Pair<OfflineVoiceLanguage, Model>? {
        loadedModels[preferred]?.let { return preferred to it }
        val alternate = if (preferred == OfflineVoiceLanguage.HINDI) {
            OfflineVoiceLanguage.ENGLISH_IN
        } else {
            OfflineVoiceLanguage.HINDI
        }
        loadedModels[alternate]?.let { return alternate to it }
        return null
    }

    fun hasAnyLoadedModel(): Boolean = loadedModels.isNotEmpty()

    /**
     * Synchronously loads any already-installed models on disk into memory (no network needed).
     */
    fun loadInstalledModelsFromDiskSync(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (!logLevelConfigured) {
            runCatching { LibVosk.setLogLevel(LogLevel.WARNINGS) }
            logLevelConfigured = true
        }
        var loadedAny = false
        for (lang in OfflineVoiceLanguage.entries) {
            if (loadedModels.containsKey(lang)) {
                loadedAny = true
                continue
            }
            val dir = getModelDir(appCtx, lang)
            if (isValidExtractedModelDir(dir)) {
                val model = runCatching { Model(dir.absolutePath) }
                    .onFailure { err ->
                        Log.w(TAG, "Failed to open cached Vosk model (${lang.code}): ${err.message}")
                    }
                    .getOrNull()
                if (model != null) {
                    loadedModels[lang] = model
                    loadedAny = true
                }
            }
        }
        refreshRuntimeModelStatus(appCtx)
        return loadedAny
    }

    fun refreshRuntimeModelStatus(context: Context) {
        val appCtx = context.applicationContext
        val hiReady = loadedModels.containsKey(OfflineVoiceLanguage.HINDI) || isModelInstalledOnDisk(appCtx, OfflineVoiceLanguage.HINDI)
        val enReady = loadedModels.containsKey(OfflineVoiceLanguage.ENGLISH_IN) || isModelInstalledOnDisk(appCtx, OfflineVoiceLanguage.ENGLISH_IN)
        val cur = AgentRuntimeState.state.value
        if (cur.offlineSpeechStatus == OfflineSpeechEngineStatus.DOWNLOADING) {
            return
        }
        when {
            hiReady || enReady -> {
                val installedLabels = buildList {
                    if (hiReady) add("Hindi")
                    if (enReady) add("English-IN")
                }.joinToString(" + ")
                AgentRuntimeState.update {
                    it.copy(
                        offlineSpeechStatus = OfflineSpeechEngineStatus.READY,
                        offlineSpeechDownloadPct = 100,
                        offlineSpeechStatusText = "✅ Offline Vosk Ready ($installedLabels)"
                    )
                }
            }
            else -> {
                AgentRuntimeState.update {
                    it.copy(
                        offlineSpeechStatus = OfflineSpeechEngineStatus.NOT_INSTALLED,
                        offlineSpeechDownloadPct = 0,
                        offlineSpeechStatusText = "Offline model download pending (~36-42 MB, 1-time only)"
                    )
                }
            }
        }
    }

    /**
     * Loads already-cached models immediately and downloads missing offline models once in background.
     * Priority: if Wake Word is enabled, provisions English-IN first for snappy "Hey Mind" grammar,
     * otherwise provisions the user's selected [OfflineVoiceLanguage] first, followed by the second language.
     */
    suspend fun ensureModelsProvisioned(
        context: Context,
        forceRetryDownload: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        provisionMutex.withLock {
            loadInstalledModelsFromDiskSync(appCtx)
            val stNow = AgentRuntimeState.state.value
            val preferred = stNow.offlineSpeechActiveLang
            val second = if (preferred == OfflineVoiceLanguage.HINDI) {
                OfflineVoiceLanguage.ENGLISH_IN
            } else {
                OfflineVoiceLanguage.HINDI
            }
            val order = if (stNow.isHeyMindWakeWordEnabled &&
                !isModelInstalledOnDisk(appCtx, OfflineVoiceLanguage.ENGLISH_IN)
            ) {
                listOf(OfflineVoiceLanguage.ENGLISH_IN, OfflineVoiceLanguage.HINDI)
            } else {
                listOf(preferred, second)
            }

            var anyReady = hasAnyLoadedModel()
            for (lang in order) {
                if (loadedModels.containsKey(lang)) {
                    anyReady = true
                    continue
                }
                if (isModelInstalledOnDisk(appCtx, lang)) {
                    if (loadInstalledModelsFromDiskSync(appCtx)) {
                        anyReady = true
                    }
                    continue
                }
                if (!TapMindUtilityEngine.isNetworkOnline(appCtx)) {
                    if (!anyReady) {
                        AgentRuntimeState.update {
                            it.copy(
                                offlineSpeechStatus = if (forceRetryDownload) {
                                    OfflineSpeechEngineStatus.ERROR
                                } else {
                                    OfflineSpeechEngineStatus.NOT_INSTALLED
                                },
                                offlineSpeechStatusText = "इंटरनेट ऑन होने पर Offline Voice model अपने आप डाउनलोड हो जाएगा।"
                            )
                        }
                    }
                    continue
                }

                val ok = downloadAndInstallModel(appCtx, lang)
                if (ok) {
                    loadInstalledModelsFromDiskSync(appCtx)
                    anyReady = hasAnyLoadedModel()
                }
            }
            refreshRuntimeModelStatus(appCtx)
            anyReady
        }
    }

    private fun downloadAndInstallModel(context: Context, lang: OfflineVoiceLanguage): Boolean {
        val targetDir = getModelDir(context, lang)
        val tmpZip = File(context.cacheDir, "vosk_${lang.code}.zip.tmp")
        val stagingDir = File(context.cacheDir, "vosk_stage_${lang.code}").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        return try {
            AgentRuntimeState.update {
                it.copy(
                    offlineSpeechStatus = OfflineSpeechEngineStatus.DOWNLOADING,
                    offlineSpeechDownloadPct = 1,
                    offlineSpeechStatusText = "Downloading Offline ${lang.label} (1-time)..."
                )
            }
            val request = Request.Builder().url(modelUrlFor(lang)).build()
            downloadClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}")
                }
                val body = resp.body ?: throw IllegalStateException("Empty model response")
                val totalBytes = body.contentLength().coerceAtLeast(1L)
                var downloaded = 0L
                var lastPct = -1

                BufferedInputStream(body.byteStream(), 32 * 1024).use { input ->
                    FileOutputStream(tmpZip).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            downloaded += read
                            if (body.contentLength() > 0L) {
                                val pct = ((downloaded * 90L) / totalBytes).toInt().coerceIn(1, 90)
                                if (pct >= lastPct + 3) {
                                    lastPct = pct
                                    val mbDone = String.format(java.util.Locale.US, "%.1f", downloaded / (1024f * 1024f))
                                    val mbTotal = String.format(java.util.Locale.US, "%.1f", totalBytes / (1024f * 1024f))
                                    AgentRuntimeState.update {
                                        it.copy(
                                            offlineSpeechStatus = OfflineSpeechEngineStatus.DOWNLOADING,
                                            offlineSpeechDownloadPct = pct,
                                            offlineSpeechStatusText = "Offline ${lang.code.uppercase()} (${mbDone}/${mbTotal} MB)..."
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            AgentRuntimeState.update {
                it.copy(
                    offlineSpeechStatus = OfflineSpeechEngineStatus.DOWNLOADING,
                    offlineSpeechDownloadPct = 94,
                    offlineSpeechStatusText = "Extracting Offline ${lang.label}..."
                )
            }
            unzipToModelDirectory(zipFile = tmpZip, stagingDir = stagingDir, finalTargetDir = targetDir)
            if (!isValidExtractedModelDir(targetDir)) {
                throw IllegalStateException("Extracted Vosk model directory incomplete")
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Offline Vosk download failed (${lang.code}): ${t.message}")
            runCatching { targetDir.deleteRecursively() }
            if (!hasAnyLoadedModel()) {
                AgentRuntimeState.update {
                    it.copy(
                        offlineSpeechStatus = OfflineSpeechEngineStatus.ERROR,
                        offlineSpeechDownloadPct = 0,
                        offlineSpeechStatusText = "Offline model error: ${t.message?.take(60) ?: "Retry"}"
                    )
                }
            }
            false
        } finally {
            runCatching { tmpZip.delete() }
            runCatching { stagingDir.deleteRecursively() }
        }
    }

    private fun unzipToModelDirectory(
        zipFile: File,
        stagingDir: File,
        finalTargetDir: File
    ) {
        val stagingCanonical = stagingDir.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(zipFile.inputStream(), 32 * 1024)).use { zis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(stagingDir, entry.name)
                if (!outFile.canonicalPath.startsWith(stagingCanonical)) {
                    throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val r = zis.read(buf)
                            if (r <= 0) break
                            fos.write(buf, 0, r)
                        }
                    }
                }
                zis.closeEntry()
            }
        }

        // Most Vosk zips wrap files inside a single top-level directory (e.g. vosk-model-small-hi-0.22/)
        val topChildren = stagingDir.listFiles().orEmpty().filter { it.name != "__MACOSX" }
        val modelSourceDir = if (isValidExtractedModelDir(stagingDir)) {
            stagingDir
        } else {
            topChildren.firstOrNull { it.isDirectory && isValidExtractedModelDir(it) }
                ?: throw IllegalStateException("No valid Vosk model folder inside archive")
        }

        finalTargetDir.parentFile?.mkdirs()
        if (finalTargetDir.exists()) {
            finalTargetDir.deleteRecursively()
        }
        if (!modelSourceDir.renameTo(finalTargetDir)) {
            modelSourceDir.copyRecursively(finalTargetDir, overwrite = true)
        }
    }

    fun extractVoskText(rawJson: String?): String {
        if (rawJson.isNullOrBlank()) return ""
        return runCatching {
            val obj = jsonParser.parseToJsonElement(rawJson) as? JsonObject ?: return ""
            (obj["text"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        }.getOrDefault("")
    }

    fun extractVoskPartial(rawJson: String?): String {
        if (rawJson.isNullOrBlank()) return ""
        return runCatching {
            val obj = jsonParser.parseToJsonElement(rawJson) as? JsonObject ?: return ""
            (obj["partial"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        }.getOrDefault("")
    }
}
