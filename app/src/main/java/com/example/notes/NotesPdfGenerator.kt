package com.example.notes

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.util.Log
import androidx.core.content.FileProvider
import com.example.data.LectureNoteEntity
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DynamicNoteSection(
    val heading: String,
    val points: List<String>
)

data class StructuredLectureNotes(
    val title: String,
    val subject: String,
    val summary: String,
    val sections: List<DynamicNoteSection> = emptyList(),
    // Backward-compatible legacy fields (populated automatically if legacy JSON is parsed or queried)
    val keyHighlights: List<String> = emptyList(),
    val bulletPoints: List<String> = emptyList(),
    val definitionsOrFormulas: List<String> = emptyList(),
    val revisionQa: List<String> = emptyList()
) {
    /**
     * Returns all active sections to render in PDF & preview.
     * Prefers 100% AI-chosen dynamic [sections]; gracefully falls back to legacy fields if present.
     */
    fun resolvedSections(): List<DynamicNoteSection> {
        if (sections.isNotEmpty()) {
            return sections.filter { it.heading.isNotBlank() || it.points.isNotEmpty() }
        }
        return buildList {
            if (keyHighlights.isNotEmpty()) add(DynamicNoteSection("Key Highlights", keyHighlights))
            if (bulletPoints.isNotEmpty()) add(DynamicNoteSection("Study Notes", bulletPoints))
            if (definitionsOrFormulas.isNotEmpty()) add(DynamicNoteSection("Important Terms & Formulas", definitionsOrFormulas))
            if (revisionQa.isNotEmpty()) add(DynamicNoteSection("Revision Questions", revisionQa))
        }
    }

    fun toReadableMarkdown(): String = toReadablePreview()

    fun toReadablePreview(): String = buildString {
        if (summary.isNotBlank()) {
            appendLine(summary)
            appendLine()
        }
        for (section in resolvedSections()) {
            if (section.heading.isNotBlank()) {
                appendLine(section.heading.uppercase(Locale.getDefault()))
            }
            section.points.forEach { point ->
                if (point.isNotBlank()) appendLine("• $point")
            }
            appendLine()
        }
    }.trim()
}

data class GeneratedNotesPdfResult(
    val notes: StructuredLectureNotes,
    val pdfFile: File,
    val modelUsed: String
)

/**
 * Generates clean, completely unconstrained AI-crafted Study Notes PDFs directly from recorded
 * audio (MP3/M4A/WAV) using Gemini multimodal audio understanding via Firebase AI Logic.
 *
 * ZERO fixed headings, ZERO word/bullet/sentence/token caps:
 * - AI listens to the full audio, preserves EVERY important concept/fact/formula/example
 *   (never over-compressing a rich explanation into 1-2 empty lines!),
 * - Filters out only genuine filler, silence, and irrelevant chatter,
 * - Dynamically invents natural headings & structure that best fit the actual topic!
 */
object NotesPdfGenerator {
    private const val TAG = "NotesPdfGenerator"

    private val candidateModels = listOf(
        "gemini-2.5-flash" to ThinkingLevel.LOW,
        "gemini-3.8-flash" to ThinkingLevel.LOW,
        "gemini-2.5-flash-lite" to ThinkingLevel.MINIMAL
    )

    suspend fun generateNotesAndPdfFromAudio(
        context: Context,
        recorded: RecordedLectureAudio
    ): LectureNoteEntity = withContext(Dispatchers.IO) {
        val generated = generateNotesPdfFromAudio(
            context = context,
            audioFile = recorded.audioFile,
            durationSeconds = recorded.durationSeconds
        )
        LectureNoteEntity(
            title = generated.notes.title,
            subject = generated.notes.subject,
            durationSeconds = recorded.durationSeconds,
            summaryMarkdown = generated.notes.toReadablePreview(),
            spokenSummaryHindi = generated.notes.summary.ifBlank {
                generated.notes.resolvedSections().firstOrNull()?.points?.firstOrNull().orEmpty()
            },
            pdfFilePath = generated.pdfFile.absolutePath
        )
    }

    suspend fun generateNotesPdfFromAudio(
        context: Context,
        audioFile: File,
        durationSeconds: Int
    ): GeneratedNotesPdfResult = withContext(Dispatchers.IO) {
        val (notes, modelUsed) = analyzeAudioIntoStructuredNotes(audioFile, durationSeconds)
        val pdfFile = createStyledPdfFile(context, notes, durationSeconds)
        GeneratedNotesPdfResult(
            notes = notes,
            pdfFile = pdfFile,
            modelUsed = modelUsed
        )
    }

    fun buildOpenPdfIntent(context: Context, pdfFilePath: String): Intent? {
        val file = File(pdfFilePath)
        if (!file.exists()) return null
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull() ?: return null
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildSharePdfIntent(context: Context, pdfFilePath: String, title: String): Intent? {
        val file = File(pdfFilePath)
        if (!file.exists()) return null
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull() ?: return null
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, "TapMind Smart Notes PDF: $title")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(shareIntent, "Share Notes PDF").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    suspend fun analyzeAudioIntoStructuredNotes(
        audioFile: File,
        durationSeconds: Int
    ): Pair<StructuredLectureNotes, String> = withContext(Dispatchers.IO) {
        val audioBytes = audioFile.readBytes()
        require(audioBytes.isNotEmpty()) { "Audio recording is empty." }

        val mimeType = when (audioFile.extension.lowercase()) {
            "mp3" -> "audio/mp3"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            else -> "audio/mp4"
        }

        val prompt = """
You are an expert, deeply intelligent academic and personal note-maker.
Listen carefully to the ENTIRE audio recording (duration: ${durationSeconds}s) and craft complete, clear, well-organized, high-value notes.

CRITICAL QUALITY RULES (ZERO ARTIFICIAL LIMITS!):
1. DO NOT OVER-COMPRESS OR STRIP IMPORTANT INFORMATION:
   - Never shrink a detailed explanation (for example, 50+ words of real teaching/facts) down into 1-2 vague lines!
   - Keep EVERY meaningful concept, fact, step, date, name, formula, definition, comparison, example, exception, and takeaway mentioned in the recording.
   - Remove ONLY genuine filler ("umm", "haan", silence, repeated throat clearing, off-topic background chatter).
2. ZERO FIXED HEADINGS — CHOOSE YOUR OWN DYNAMIC SECTIONS:
   - Do NOT force fixed headings like "Key Highlights" or "Quick Revision Q&A" unless they truly fit the content!
   - Invent as many natural, meaningful section headings as the topic genuinely calls for (e.g., "Overview", "Core Mechanism", "Important Dates & People", "Step-by-Step Process", "Formulas & Calculations", "Examples Discussed", "Action Items", etc. — whatever fits THIS exact recording best!).
3. ZERO LENGTH, BULLET, SENTENCE, OR TOKEN LIMITS:
   - Write as many sections and as many detailed points per section as needed to capture 100% of the useful substance cleanly and accurately.
   - Use the same natural language spoken in the audio (Hindi Devanagari, Hinglish, or English — or clean mixed Hindi/English for technical terms).
4. Return ONLY a valid JSON object (no markdown fences) with this flexible schema:
{
  "title": "Clear, descriptive title matching the actual lecture/recording",
  "subject": "Detected subject or topic category",
  "summary": "Clear overview of what the recording covers (as long as needed, no arbitrary sentence cap)",
  "sections": [
    {
      "heading": "Dynamic AI-chosen section heading #1",
      "points": [
        "Detailed, crystal-clear point capturing complete useful knowledge...",
        "Another complete point with exact facts/formulas/examples..."
      ]
    }
  ]
}
        """.trimIndent()

        if (com.example.ai.TapMindDirectAiFallback.shouldPreferDirectUserKey()) {
            if (com.example.ai.TapMindDirectAiFallback.hasUserDirectApiKey()) {
                val (rawText, usedModel) = com.example.ai.TapMindDirectAiFallback.analyzeAudioWithUserKey(
                    audioBytes = audioBytes,
                    mimeType = mimeType,
                    prompt = prompt
                )
                return@withContext parseStructuredNotesJson(rawText) to usedModel
            }
            if (!com.example.ai.TapMindDirectAiFallback.isFirebaseReady()) {
                throw IllegalStateException(com.example.ai.TapMindDirectAiFallback.missingSetupGuidanceHindi())
            }
        }

        var lastErr: Throwable? = null
        for ((modelName, thinkingLvl) in candidateModels) {
            try {
                val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
                    modelName = modelName,
                    generationConfig = generationConfig {
                        temperature = 0.25f
                        thinkingConfig = thinkingConfig {
                            thinkingLevel = thinkingLvl
                        }
                    }
                )

                val input = content {
                    inlineData(audioBytes, mimeType)
                    text(prompt)
                }

                val rawText = withTimeout(120_000L) {
                    val sb = StringBuilder()
                    model.generateContentStream(input).collect { chunk ->
                        chunk.text?.let { sb.append(it) }
                    }
                    sb.toString().trim()
                }

                if (rawText.isNotBlank()) {
                    val parsed = parseStructuredNotesJson(rawText)
                    return@withContext parsed to modelName
                }
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "Notes generation failed on $modelName: ${t.message}")
            }
        }

        throw IllegalStateException(
            "Notes analysis failed: ${lastErr?.message ?: "Please check internet connection and try again."}"
        )
    }

    internal fun parseStructuredNotesJson(raw: String): StructuredLectureNotes {
        val cleaned = raw
            .replace(Regex("```json\\s*", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()
        val firstBrace = cleaned.indexOf('{')
        val lastBrace = cleaned.lastIndexOf('}')
        val jsonSlice = if (firstBrace >= 0 && lastBrace > firstBrace) {
            cleaned.substring(firstBrace, lastBrace + 1)
        } else {
            cleaned
        }

        return runCatching {
            val rootObj = Json.parseToJsonElement(jsonSlice).jsonObject

            fun JsonObject.str(key: String): String =
                (this[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }).orEmpty().trim()

            fun JsonObject.strList(key: String): List<String> {
                val arr = this[key] as? JsonArray ?: return emptyList()
                return arr.mapNotNull { el ->
                    runCatching { el.jsonPrimitive.contentOrNull?.trim() }.getOrNull()?.takeIf { it.isNotBlank() }
                }
            }

            val dynamicSections = mutableListOf<DynamicNoteSection>()
            val sectionsArr = rootObj["sections"] as? JsonArray
            if (sectionsArr != null) {
                for (el in sectionsArr) {
                    val secObj = el as? JsonObject ?: continue
                    val heading = secObj.str("heading")
                    val points = secObj.strList("points")
                        .ifEmpty { secObj.strList("items") }
                        .ifEmpty { secObj.strList("bullets") }
                    val singleContent = secObj.str("content")
                    val finalPoints = if (points.isNotEmpty()) points else listOfNotNull(singleContent.takeIf { it.isNotBlank() })
                    if (heading.isNotBlank() || finalPoints.isNotEmpty()) {
                        dynamicSections.add(DynamicNoteSection(heading = heading, points = finalPoints))
                    }
                }
            }

            // Support legacy keys seamlessly if a model ever returns them
            val legacyHighlights = rootObj.strList("keyHighlights")
            val legacyBullets = rootObj.strList("bulletPoints")
            val legacyDefs = rootObj.strList("definitionsOrFormulas")
            val legacyQa = rootObj.strList("revisionQa")

            if (dynamicSections.isEmpty()) {
                if (legacyHighlights.isNotEmpty()) dynamicSections.add(DynamicNoteSection("Key Highlights", legacyHighlights))
                if (legacyBullets.isNotEmpty()) dynamicSections.add(DynamicNoteSection("Study Notes", legacyBullets))
                if (legacyDefs.isNotEmpty()) dynamicSections.add(DynamicNoteSection("Important Terms & Formulas", legacyDefs))
                if (legacyQa.isNotEmpty()) dynamicSections.add(DynamicNoteSection("Revision Q&A", legacyQa))
            }

            StructuredLectureNotes(
                title = rootObj.str("title").ifBlank { "Smart Study Notes" },
                subject = rootObj.str("subject").ifBlank { "General" },
                summary = rootObj.str("summary"),
                sections = dynamicSections,
                keyHighlights = legacyHighlights,
                bulletPoints = legacyBullets,
                definitionsOrFormulas = legacyDefs,
                revisionQa = legacyQa
            )
        }.getOrElse {
            val lines = cleaned.lines().map { it.trim().trimStart('-', '*', '•', ' ') }.filter { it.isNotBlank() }
            StructuredLectureNotes(
                title = "Smart Study Notes",
                subject = "Audio Notes",
                summary = lines.firstOrNull().orEmpty(),
                sections = if (lines.isNotEmpty()) {
                    listOf(DynamicNoteSection(heading = "Notes", points = lines))
                } else {
                    emptyList()
                },
                bulletPoints = lines
            )
        }
    }

    /**
     * Renders a crisp, clean, unlimited multi-page A4 PDF with fully dynamic AI-chosen sections
     * and zero artificial text truncation.
     */
    fun createStyledPdfFile(
        context: Context,
        notes: StructuredLectureNotes,
        durationSeconds: Int
    ): File {
        val dir = File(context.filesDir, "notes_pdfs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeTitle = notes.title
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(40)
            .ifBlank { "study_notes" }
        val outFile = File(dir, "TapMind_${safeTitle}_$stamp.pdf")

        val pageWidth = 595 // A4 width at 72 dpi
        val pageHeight = 842 // A4 height at 72 dpi
        val marginX = 42f
        val contentWidth = pageWidth - (marginX * 2f)
        val bottomMargin = 52f

        val headerBgPaint = Paint().apply {
            color = Color.parseColor("#0B1F3A")
            style = Paint.Style.FILL
        }
        val accentStripePaint = Paint().apply {
            color = Color.parseColor("#00C8FF")
            style = Paint.Style.FILL
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 18f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B8E3FF")
            textSize = 10.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val sectionTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0B4F8A")
            textSize = 12.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val sectionDividerPaint = Paint().apply {
            color = Color.parseColor("#D5E7F7")
            strokeWidth = 1f
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1D2430")
            textSize = 11f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val bulletDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0095D9")
            textSize = 11.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val summaryBgPaint = Paint().apply {
            color = Color.parseColor("#F1F8FF")
            style = Paint.Style.FILL
        }
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#6E7B8B")
            textSize = 9f
        }

        val pdf = PdfDocument()
        var pageNumber = 1
        var currentPage = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
        var canvas: Canvas = currentPage.canvas
        var y = 0f

        val dateLabel = SimpleDateFormat("dd MMM yyyy • hh:mm a", Locale.getDefault()).format(Date())
        val durFormatted = String.format(Locale.US, "%02d:%02d", durationSeconds / 60, durationSeconds % 60)

        fun drawFooter(c: Canvas, pageNum: Int) {
            c.drawText(
                "TapMind Smart Notes  •  $dateLabel  •  Audio $durFormatted",
                marginX,
                pageHeight - 24f,
                footerPaint
            )
            val pageText = "Page $pageNum"
            val tw = footerPaint.measureText(pageText)
            c.drawText(pageText, pageWidth - marginX - tw, pageHeight - 24f, footerPaint)
        }

        fun startNewPage() {
            drawFooter(canvas, pageNumber)
            pdf.finishPage(currentPage)
            pageNumber++
            currentPage = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
            canvas = currentPage.canvas
            canvas.drawRect(0f, 0f, pageWidth.toFloat(), 6f, accentStripePaint)
            y = 44f
        }

        fun ensureSpace(neededHeight: Float) {
            if (y + neededHeight > pageHeight - bottomMargin) {
                startNewPage()
            }
        }

        // Dynamic multi-line header banner (NEVER truncates title!)
        val wrappedTitleLines = wrapText(notes.title, titlePaint, contentWidth)
        val headerHeight = (54f + wrappedTitleLines.size * 22f).coerceAtLeast(88f)
        canvas.drawRect(0f, 0f, pageWidth.toFloat(), headerHeight, headerBgPaint)
        canvas.drawRect(0f, headerHeight - 4f, pageWidth.toFloat(), headerHeight, accentStripePaint)

        var titleY = 32f
        for (line in wrappedTitleLines) {
            canvas.drawText(line, marginX, titleY, titlePaint)
            titleY += 22f
        }
        canvas.drawText(
            "${notes.subject}  •  Duration $durFormatted  •  $dateLabel",
            marginX,
            headerHeight - 14f,
            subtitlePaint
        )
        y = headerHeight + 22f

        // Overview / Summary box (auto-paginated if long)
        if (notes.summary.isNotBlank()) {
            val summaryLines = wrapText(notes.summary, bodyPaint, contentWidth - 22f)
            val boxHeight = (summaryLines.size * 15.5f) + 20f
            if (y + boxHeight <= pageHeight - bottomMargin) {
                val rect = RectF(marginX, y - 6f, pageWidth - marginX, y - 6f + boxHeight)
                canvas.drawRoundRect(rect, 8f, 8f, summaryBgPaint)
                canvas.drawRect(marginX, y - 6f, marginX + 4f, y - 6f + boxHeight, accentStripePaint)
                var sy = y + 10f
                for (line in summaryLines) {
                    canvas.drawText(line, marginX + 12f, sy, bodyPaint)
                    sy += 15.5f
                }
                y = rect.bottom + 18f
            } else {
                for (line in summaryLines) {
                    ensureSpace(16f)
                    canvas.drawText(line, marginX, y, bodyPaint)
                    y += 15.5f
                }
                y += 12f
            }
        }

        fun drawDynamicSection(heading: String, items: List<String>) {
            if (heading.isBlank() && items.isEmpty()) return
            if (heading.isNotBlank()) {
                val headingLines = wrapText(heading, sectionTitlePaint, contentWidth)
                ensureSpace(headingLines.size * 17f + 26f)
                for (hLine in headingLines) {
                    canvas.drawText(hLine, marginX, y, sectionTitlePaint)
                    y += 16.5f
                }
                y -= 10f
                canvas.drawLine(marginX, y, pageWidth - marginX, y, sectionDividerPaint)
                y += 16f
            }
            for (item in items) {
                val wrapped = wrapText(item, bodyPaint, contentWidth - 18f)
                if (wrapped.isEmpty()) continue
                // Paginate line-by-line cleanly so even very long detailed points NEVER get clipped!
                wrapped.forEachIndexed { idx, line ->
                    ensureSpace(17f)
                    if (idx == 0) {
                        canvas.drawText("•", marginX + 2f, y, bulletDotPaint)
                    }
                    canvas.drawText(line, marginX + 16f, y, bodyPaint)
                    y += 15.5f
                }
                y += 5f
            }
            y += 10f
        }

        val activeSections = notes.resolvedSections()
        for (section in activeSections) {
            drawDynamicSection(section.heading, section.points)
        }

        drawFooter(canvas, pageNumber)
        pdf.finishPage(currentPage)

        FileOutputStream(outFile).use { fos ->
            pdf.writeTo(fos)
        }
        pdf.close()
        return outFile
    }

    internal fun wrapText(text: String, paint: Paint, maxWidth: Float): List<String> {
        val result = mutableListOf<String>()
        val paragraphs = text.replace("\r\n", "\n").split("\n")
        for (para in paragraphs) {
            val words = para.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (words.isEmpty()) continue
            var currentLine = StringBuilder()
            for (word in words) {
                val candidate = if (currentLine.isEmpty()) word else "$currentLine $word"
                if (paint.measureText(candidate) <= maxWidth) {
                    currentLine = StringBuilder(candidate)
                } else {
                    if (currentLine.isNotEmpty()) {
                        result.add(currentLine.toString())
                        currentLine = StringBuilder()
                    }
                    if (paint.measureText(word) <= maxWidth) {
                        currentLine.append(word)
                    } else {
                        // Break extra-long unspaced tokens safely across lines
                        var chunk = StringBuilder()
                        for (ch in word) {
                            val test = chunk.toString() + ch
                            if (paint.measureText(test) <= maxWidth || chunk.isEmpty()) {
                                chunk.append(ch)
                            } else {
                                result.add(chunk.toString())
                                chunk = StringBuilder().append(ch)
                            }
                        }
                        if (chunk.isNotEmpty()) {
                            currentLine = chunk
                        }
                    }
                }
            }
            if (currentLine.isNotEmpty()) {
                result.add(currentLine.toString())
            }
        }
        return result
    }
}
