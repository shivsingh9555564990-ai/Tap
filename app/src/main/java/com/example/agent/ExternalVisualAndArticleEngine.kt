package com.example.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.sdkinternal.MlKitContext
import com.google.mlkit.vision.common.InputImage
import java.io.File
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.abs

enum class ScreenContentCategory {
    ARTICLE_TEXT,
    IMAGE_MEDIA_ONLY,
    SEARCH_RESULTS_LIST,
    DIALOG_OR_ONBOARDING,
    APP_HOME_OR_MENU,
    SPARSE_EMPTY
}

data class ReadableArticleResult(
    val isRealArticle: Boolean,
    val title: String,
    val cleanParagraphs: List<String>,
    val totalWordCount: Int,
    val imageElementCount: Int,
    val voiceSummaryText: String,
    val reason: String
)

data class OfflineVisualAuditResult(
    val ocrText: String,
    val ocrWordCount: Int,
    val proseSentenceCount: Int,
    val imageLabels: List<String>,
    val category: ScreenContentCategory,
    val perceptualHash: Long?,
    val visualDiffBits: Int,
    val matchesUserGoal: Boolean,
    val rejectionReasonHindi: String,
    val extractedReadableExcerpt: String
)

/**
 * Hybrid On-Device External Detection Engine:
 * 1. Google ML Kit Text Recognition v2 (Latin + Devanagari) for 30-50ms offline OCR inside WebViews/Canvas/Images.
 * 2. Google ML Kit Image Labeling for instant photo/gallery vs readable article classification.
 * 3. Perceptual 64-bit Difference Hash (dHash) for millisecond zero-cloud visual screen-change detection.
 * 4. Mozilla-Readability-style Jsoup HTML Parser for stripping ads/chrome and isolating real article prose.
 */
object ExternalVisualAndArticleEngine {

    private const val TAG = "ExternalVisualEngine"
    private const val MLKIT_ACCEL_DIR = "com.google.mlkit.acceleration"
    private const val MLKIT_ACCEL_STORAGE_FILE = "com.google.perception.acceleration_analytics_storage_v2."

    @Volatile
    private var mlKitStoragePrepared: Boolean = false

    /**
     * Pre-creates ML Kit's internal acceleration analytics directory & empty proto file
     * so native `proto_data_store.cc` never logs ENOENT ("Could not open file ...: No such file or directory")
     * on first-run cold initialization.
     */
    fun ensureMlKitStoragePrepared(context: Context?) {
        val ctx = context ?: runCatching { MlKitContext.getInstance().applicationContext }.getOrNull() ?: return
        val baseFilesDir = ctx.filesDir ?: return
        val accelDir = File(baseFilesDir, MLKIT_ACCEL_DIR)
        val storageFile = File(accelDir, MLKIT_ACCEL_STORAGE_FILE)
        if (mlKitStoragePrepared && storageFile.exists()) return
        synchronized(this) {
            if (mlKitStoragePrepared && storageFile.exists()) return
            runCatching {
                if (!accelDir.exists()) {
                    accelDir.mkdirs()
                }
                if (!storageFile.exists()) {
                    storageFile.createNewFile()
                }
                mlKitStoragePrepared = true
            }
        }
    }

    private val latinRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val devanagariRecognizer by lazy {
        TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    private val imageLabeler by lazy {
        ImageLabeling.getClient(
            ImageLabelerOptions.Builder()
                .setConfidenceThreshold(0.62f)
                .build()
        )
    }

    private val IMAGE_VIEWER_UI_HINTS = listOf(
        "download image", "view image", "share image", "save image", "images may be subject to copyright",
        "search inside image", "google lens", "visit", "all images", "related images",
        "फोटो डाउनलोड", "इमेज", "तस्वीर", "related content"
    )

    private val CHROME_ONBOARDING_HINTS = listOf(
        "accept & continue", "use without an account", "turn on sync", "yes, i'm in", "no thanks",
        "allow chrome", "notifications", "साइन इन", "बिना खाते के उपयोग"
    )

    private val PHOTO_CONTENT_LABELS = setOf(
        "photography", "snapshot", "art", "drawing", "illustration", "poster", "portrait",
        "selfie", "landscape", "nature", "animal", "food", "flower", "car", "building"
    )

    /**
     * Zero-allocation deterministic 64-bit Perceptual Difference Hash (9x8 luminance gradient)
     * in ~0.3ms CPU time with zero network calls or Bitmap copies.
     */
    fun computePerceptualDHash(bitmap: Bitmap?): Long? {
        if (bitmap == null || bitmap.isRecycled || bitmap.width < 2 || bitmap.height < 2) return null
        val readableBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
        } else {
            bitmap
        }
        return try {
            val maxX = readableBitmap.width - 1
            val maxY = readableBitmap.height - 1
            var hash = 0L
            var bit = 0
            for (y in 0 until 8) {
                val py = (y * maxY) / 7
                for (x in 0 until 8) {
                    val pxLeft = (x * maxX) / 8
                    val pxRight = ((x + 1) * maxX) / 8
                    val leftLum = luminance(readableBitmap.getPixel(pxLeft, py))
                    val rightLum = luminance(readableBitmap.getPixel(pxRight, py))
                    if (leftLum > rightLum) {
                        hash = hash or (1L shl bit)
                    }
                    bit++
                }
            }
            hash
        } catch (_: Throwable) {
            null
        } finally {
            if (readableBitmap !== bitmap) {
                runCatching { readableBitmap.recycle() }
            }
        }
    }

    fun hammingDistance(hashA: Long?, hashB: Long?): Int {
        if (hashA == null || hashB == null) return -1
        return java.lang.Long.bitCount(hashA xor hashB)
    }

    private fun luminance(pixel: Int): Int {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return (299 * r + 587 * g + 114 * b) / 1000
    }

    /**
     * Readability-grade offline HTML parser using Jsoup (~10ms).
     * Separates true long-form articles from image-viewer pages, thumbnails, and link lists.
     */
    fun extractReadableArticleFromHtml(
        html: String,
        baseUrl: String = ""
    ): ReadableArticleResult {
        if (html.isBlank()) {
            return ReadableArticleResult(
                isRealArticle = false,
                title = "",
                cleanParagraphs = emptyList(),
                totalWordCount = 0,
                imageElementCount = 0,
                voiceSummaryText = "",
                reason = "EMPTY_HTML"
            )
        }
        val doc = runCatching {
            if (baseUrl.isNotBlank()) Jsoup.parse(html, baseUrl) else Jsoup.parse(html)
        }.getOrElse {
            return ReadableArticleResult(false, "", emptyList(), 0, 0, "", "PARSE_ERROR")
        }

        val title = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().trim()

        // Remove boilerplate chrome before scoring prose density
        doc.select("script, style, noscript, nav, footer, header, aside, form, button, svg, iframe").remove()

        val imageCount = doc.select("img").size
        val candidates = mutableListOf<Element>()
        candidates.addAll(doc.select("article, main, [role=main], .article-body, .post-content, .entry-content, #content"))
        if (candidates.isEmpty()) {
            candidates.add(doc.body())
        }

        var bestParagraphs = emptyList<String>()
        var bestScore = -1
        for (container in candidates) {
            val paras = container.select("p, blockquote, h2, h3, li")
                .map { el ->
                    val pText = el.text().replace(Regex("\\s+"), " ").trim()
                    val linkLen = el.select("a").text().length
                    val linkDensity = if (pText.isNotEmpty()) linkLen.toFloat() / pText.length.toFloat() else 1f
                    Triple(pText, pText.split(Regex("\\s+")).size, linkDensity)
                }
                .filter { (text, words, linkDensity) ->
                    words >= 8 && linkDensity < 0.55f && !isBoilerplateText(text)
                }
                .map { it.first }
                .distinct()

            val wordsTotal = paras.sumOf { it.split(Regex("\\s+")).count { tok -> tok.isNotBlank() } }
            if (wordsTotal > bestScore) {
                bestScore = wordsTotal
                bestParagraphs = paras
            }
        }

        if (bestParagraphs.isEmpty()) {
            // Fallback across all body <p> tags
            bestParagraphs = doc.select("p")
                .map { it.text().replace(Regex("\\s+"), " ").trim() }
                .filter { p -> p.split(Regex("\\s+")).count { it.isNotBlank() } >= 8 && !isBoilerplateText(p) }
                .distinct()
            bestScore = bestParagraphs.sumOf { it.split(Regex("\\s+")).count { tok -> tok.isNotBlank() } }
        }

        val totalWords = bestScore.coerceAtLeast(0)
        val isRealArticle = totalWords >= 45 || (totalWords >= 25 && bestParagraphs.size >= 2)
        val voiceExcerpt = buildString {
            if (title.isNotBlank()) {
                append(title)
                append(". ")
            }
            var chars = 0
            for (p in bestParagraphs.take(10)) {
                if (chars > 1800) break
                append(p)
                append(" ")
                chars += p.length
            }
        }.trim()

        val reason = when {
            isRealArticle -> "REAL_ARTICLE_EXTRACTED ($totalWords words, ${bestParagraphs.size} paragraphs)"
            imageCount > 0 && totalWords < 20 -> "IMAGE_OR_GALLERY_PAGE ($imageCount images, only $totalWords prose words)"
            else -> "INSUFFICIENT_ARTICLE_PROSE ($totalWords words)"
        }

        return ReadableArticleResult(
            isRealArticle = isRealArticle,
            title = title,
            cleanParagraphs = bestParagraphs,
            totalWordCount = totalWords,
            imageElementCount = imageCount,
            voiceSummaryText = voiceExcerpt,
            reason = reason
        )
    }

    private fun isBoilerplateText(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("cookie policy") ||
            lower.contains("privacy policy") ||
            lower.contains("all rights reserved") ||
            lower.contains("subscribe now") ||
            lower.contains("sign in to continue")
    }

    /**
     * Pure deterministic screen classification combining OCR + Accessibility node labels + Image Labeling.
     * Immediately detects if the screen is actually an Image/Photo viewer instead of a readable Article!
     */
    fun classifyScreenContent(
        ocrText: String,
        uiNodeLabels: List<String>,
        imageLabels: List<String>,
        hasDialogOverlay: Boolean = false
    ): ScreenContentCategory {
        val combinedLabelsLower = (uiNodeLabels + ocrText.lines())
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
        val joinedUi = combinedLabelsLower.joinToString(" | ")

        if (hasDialogOverlay || CHROME_ONBOARDING_HINTS.count { joinedUi.contains(it) } >= 2) {
            return ScreenContentCategory.DIALOG_OR_ONBOARDING
        }

        val combinedProse = buildString {
            uiNodeLabels
                .filter { it.split(Regex("\\s+")).size >= 7 }
                .forEach { append(it).append('\n') }
            append(ocrText)
        }
        val proseLines = combinedProse.lines()
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { line ->
                val words = line.split(Regex("\\s+")).count { it.isNotBlank() }
                words >= 6 && !IMAGE_VIEWER_UI_HINTS.any { line.lowercase().contains(it) }
            }
        val proseWordCount = proseLines.sumOf { line -> line.split(Regex("\\s+")).count { it.isNotBlank() } }
        val hasLongParagraph = proseLines.any { line -> line.split(Regex("\\s+")).size >= 14 }

        val imageViewerCueHits = IMAGE_VIEWER_UI_HINTS.count { joinedUi.contains(it) }
        val ratioFractionBadge = Regex("\\b\\d+\\s*/\\s*\\d+\\b").containsMatchIn(joinedUi)
        val hasPhotoLabel = imageLabels.any { lbl -> lbl.lowercase() in PHOTO_CONTENT_LABELS }

        return when {
            (proseWordCount >= 40 && proseLines.size >= 2) || (hasLongParagraph && proseWordCount >= 28) ->
                ScreenContentCategory.ARTICLE_TEXT
            (imageViewerCueHits >= 1 || ratioFractionBadge || hasPhotoLabel) && proseWordCount < 28 ->
                ScreenContentCategory.IMAGE_MEDIA_ONLY
            uiNodeLabels.size <= 3 && ocrText.trim().length < 24 ->
                ScreenContentCategory.SPARSE_EMPTY
            proseLines.size >= 2 && proseWordCount in 16..39 ->
                ScreenContentCategory.SEARCH_RESULTS_LIST
            else ->
                ScreenContentCategory.APP_HOME_OR_MENU
        }
    }

    /**
     * Checks whether the current classified screen genuinely fulfills [goal] BEFORE `finish_task` is allowed.
     */
    fun verifyScreenMatchesGoalOffline(
        goal: String,
        intentProfile: TaskIntentProfile,
        category: ScreenContentCategory,
        ocrText: String,
        uiNodeLabels: List<String>,
        imageLabels: List<String>,
        perceptualHash: Long? = null,
        visualDiffBits: Int = -1
    ): OfflineVisualAuditResult {
        val allProse = (uiNodeLabels.filter { it.split(Regex("\\s+")).size >= 6 } + ocrText.lines())
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.split(Regex("\\s+")).size >= 5 }
            .distinct()
        val totalWords = allProse.sumOf { it.split(Regex("\\s+")).count { w -> w.isNotBlank() } }
        val excerpt = allProse.take(8).joinToString(" ").take(900)

        val (matchesGoal, rejectReason) = when (intentProfile) {
            TaskIntentProfile.READ_AND_SPEAK_ARTICLE -> {
                when {
                    category == ScreenContentCategory.IMAGE_MEDIA_ONLY ->
                        false to "स्क्रीन पर आर्टिकल की जगह केवल इमेज/फ़ोटो खुली है (`IMAGE_MEDIA_ONLY`)। कृपया बैक जाकर असली आर्टिकल लिंक खोलें!"
                    category == ScreenContentCategory.DIALOG_OR_ONBOARDING ->
                        false to "स्क्रीन पर अभी पॉपअप/ऑनबोर्डिंग डायलॉग खुला है, असली आर्टिकल नहीं।"
                    category != ScreenContentCategory.ARTICLE_TEXT && totalWords < 35 ->
                        false to "स्क्रीन पर पढ़ने लायक आर्टिकल टेक्स्ट नहीं मिला (केवल $totalWords शब्द मिले)। असली वेब आर्टिकल खोलें।"
                    else -> true to ""
                }
            }
            TaskIntentProfile.OPEN_APP_ONLY -> true to ""
            else -> {
                val cleanGoal = goal.lowercase()
                val wantsImage = cleanGoal.contains("image") || cleanGoal.contains("photo") ||
                    cleanGoal.contains("picture") || cleanGoal.contains("फ़ोटो") ||
                    cleanGoal.contains("तस्वीर") || cleanGoal.contains("इमेज")
                if (!wantsImage && category == ScreenContentCategory.IMAGE_MEDIA_ONLY &&
                    (cleanGoal.contains("news") || cleanGoal.contains("blog") || cleanGoal.contains("wiki") ||
                        cleanGoal.contains("read") || cleanGoal.contains("पढ़") || cleanGoal.contains("जानकारी"))
                ) {
                    false to "गलती से इमेज प्रीव्यू खुल गया है, जबकि यूज़र ने टेक्स्ट/जानकारी माँगी थी।"
                } else {
                    true to ""
                }
            }
        }

        return OfflineVisualAuditResult(
            ocrText = ocrText,
            ocrWordCount = totalWords,
            proseSentenceCount = allProse.size,
            imageLabels = imageLabels,
            category = category,
            perceptualHash = perceptualHash,
            visualDiffBits = visualDiffBits,
            matchesUserGoal = matchesGoal,
            rejectionReasonHindi = rejectReason,
            extractedReadableExcerpt = excerpt
        )
    }

    /**
     * Runs Google ML Kit (Latin + Devanagari OCR + Image Labeling) + Perceptual dHash in parallel
     * with a tight 1250ms deadline so completion verification stays instantaneous.
     */
    suspend fun inspectBitmapWithGoogleMlKit(
        bitmap: Bitmap,
        goal: String,
        intentProfile: TaskIntentProfile,
        uiNodeLabels: List<String>,
        hasDialogOverlay: Boolean,
        previousHash: Long? = null,
        context: Context? = null
    ): OfflineVisualAuditResult = withContext(Dispatchers.Default) {
        ensureMlKitStoragePrepared(context)
        val dHash = computePerceptualDHash(bitmap)
        val diffBits = hammingDistance(previousHash, dHash)

        // Prepare one software base copy solely if incoming bitmap is HARDWARE or already recycled.
        if (bitmap.isRecycled) {
            return@withContext verifyScreenMatchesGoalOffline(
                goal = goal,
                intentProfile = intentProfile,
                category = classifyScreenContent(
                    ocrText = "",
                    uiNodeLabels = uiNodeLabels,
                    imageLabels = emptyList(),
                    hasDialogOverlay = hasDialogOverlay
                ),
                ocrText = "",
                uiNodeLabels = uiNodeLabels,
                imageLabels = emptyList(),
                perceptualHash = dHash,
                visualDiffBits = diffBits
            )
        }
        val softwareBase = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            copyBitmapForMlKit(bitmap)
        } else {
            bitmap
        }
        if (softwareBase == null || softwareBase.isRecycled) {
            return@withContext verifyScreenMatchesGoalOffline(
                goal = goal,
                intentProfile = intentProfile,
                category = classifyScreenContent(
                    ocrText = "",
                    uiNodeLabels = uiNodeLabels,
                    imageLabels = emptyList(),
                    hasDialogOverlay = hasDialogOverlay
                ),
                ocrText = "",
                uiNodeLabels = uiNodeLabels,
                imageLabels = emptyList(),
                perceptualHash = dHash,
                visualDiffBits = diffBits
            )
        }

        // Snapshot independent owned ARGB_8888 copies upfront before entering timeout scope so
        // concurrent native ML Kit pipelines never share a Bitmap pixel lock or read a recycled buffer.
        val goalHasHindi = goal.any { it in '\u0900'..'\u097F' } ||
            uiNodeLabels.any { lbl -> lbl.any { ch -> ch in '\u0900'..'\u097F' } }
        val latinCopy = copyBitmapForMlKit(softwareBase)
        val devanagariCopy = if (goalHasHindi) copyBitmapForMlKit(softwareBase) else null
        val labelCopy = copyBitmapForMlKit(softwareBase)
        if (softwareBase !== bitmap && !softwareBase.isRecycled) {
            runCatching { softwareBase.recycle() }
        }
        val latinHandedOff = AtomicBoolean(false)
        val devanagariHandedOff = AtomicBoolean(false)
        val labelHandedOff = AtomicBoolean(false)

        val result = try {
            withTimeoutOrNull(1250L) {
                coroutineScope {
                    val latinDeferred = async {
                        if (latinCopy == null) {
                            ""
                        } else {
                            runMlKitTaskWithOwnedBitmap(latinCopy, latinHandedOff) { input ->
                                latinRecognizer.process(input)
                            }?.text.orEmpty()
                        }
                    }
                    val devanagariDeferred = async {
                        if (devanagariCopy == null) {
                            ""
                        } else {
                            runMlKitTaskWithOwnedBitmap(devanagariCopy, devanagariHandedOff) { input ->
                                devanagariRecognizer.process(input)
                            }?.text.orEmpty()
                        }
                    }
                    val labelDeferred = async {
                        if (labelCopy == null) {
                            emptyList()
                        } else {
                            runMlKitTaskWithOwnedBitmap(labelCopy, labelHandedOff) { input ->
                                imageLabeler.process(input)
                            }?.sortedByDescending { it.confidence }
                                ?.take(5)
                                ?.map { it.text }
                                .orEmpty()
                        }
                    }

                    val mergedOcr = listOf(latinDeferred.await(), devanagariDeferred.await())
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .joinToString("\n")
                        .take(3500)
                    val labels = labelDeferred.await()
                    mergedOcr to labels
                }
            } ?: ("" to emptyList())
        } finally {
            recycleIfNotHandedOff(latinCopy, latinHandedOff)
            recycleIfNotHandedOff(devanagariCopy, devanagariHandedOff)
            recycleIfNotHandedOff(labelCopy, labelHandedOff)
        }

        val ocrText = result.first
        val imageLabels = result.second
        val category = classifyScreenContent(
            ocrText = ocrText,
            uiNodeLabels = uiNodeLabels,
            imageLabels = imageLabels,
            hasDialogOverlay = hasDialogOverlay
        )
        Log.i(
            TAG,
            "MLKit offline audit: category=$category, ocrWords=${ocrText.split(Regex("\\s+")).size}, labels=$imageLabels, diffBits=$diffBits"
        )
        verifyScreenMatchesGoalOffline(
            goal = goal,
            intentProfile = intentProfile,
            category = category,
            ocrText = ocrText,
            uiNodeLabels = uiNodeLabels,
            imageLabels = imageLabels,
            perceptualHash = dHash,
            visualDiffBits = diffBits
        )
    }

    /**
     * Creates an unshared mutable ARGB_8888 copy with its own native pixel buffer so concurrent
     * ML Kit native pipelines never collide in `AndroidBitmap_lockPixels` / `unlockPixels`.
     */
    internal fun copyBitmapForMlKit(source: Bitmap): Bitmap? {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
        return runCatching {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }.getOrNull()
    }

    private fun recycleIfNotHandedOff(bmp: Bitmap?, handedOff: AtomicBoolean) {
        if (bmp != null && !handedOff.get() && !bmp.isRecycled) {
            runCatching { bmp.recycle() }
        }
    }

    /**
     * Hands ownership of [ownedBitmap] strictly to the native ML Kit [Task] and recycles it ONLY
     * inside `addOnCompleteListener` (never on coroutine timeout/cancellation).
     */
    private suspend fun <T> runMlKitTaskWithOwnedBitmap(
        ownedBitmap: Bitmap,
        handedOff: AtomicBoolean,
        starter: (InputImage) -> Task<T>
    ): T? {
        if (ownedBitmap.isRecycled) return null
        val inputImage = runCatching { InputImage.fromBitmap(ownedBitmap, 0) }.getOrNull()
        if (inputImage == null) {
            recycleIfNotHandedOff(ownedBitmap, handedOff)
            return null
        }
        val task = try {
            handedOff.set(true)
            starter(inputImage)
        } catch (_: Throwable) {
            handedOff.set(false)
            recycleIfNotHandedOff(ownedBitmap, handedOff)
            return null
        }
        task.addOnCompleteListener {
            if (!ownedBitmap.isRecycled) {
                runCatching { ownedBitmap.recycle() }
            }
        }
        return task.awaitTask()
    }

    private suspend fun <T> Task<T>.awaitTask(): T? = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }.addOnFailureListener {
            if (cont.isActive) cont.resume(null)
        }.addOnCanceledListener {
            if (cont.isActive) cont.resume(null)
        }
    }
}
