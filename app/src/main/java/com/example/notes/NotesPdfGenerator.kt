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
import com.example.ai.TapMindDirectAiFallback
import com.example.data.LectureNoteEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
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
 * audio (MP3/M4A/WAV) using 100% Groq API (Groq Whisper transcription + user's selected Groq chat model).
 */
object NotesPdfGenerator {
    private const val TAG = "NotesPdfGenerator"
    internal const val DEFAULT_TRANSCRIPT_CHUNK_MAX_CHARS = 9_500

    suspend fun generateNotesAndPdfFromAudio(
        context: Context,
        recorded: RecordedLectureAudio,
        onProgress: ((String) -> Unit)? = null
    ): LectureNoteEntity = withContext(Dispatchers.IO) {
        val generated = generateNotesPdfFromAudio(
            context = context,
            audioFile = recorded.audioFile,
            durationSeconds = recorded.durationSeconds,
            onProgress = onProgress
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
        durationSeconds: Int,
        onProgress: ((String) -> Unit)? = null
    ): GeneratedNotesPdfResult = withContext(Dispatchers.IO) {
        val (notes, modelUsed) = analyzeAudioIntoStructuredNotes(
            context = context,
            audioFile = audioFile,
            durationSeconds = durationSeconds,
            onProgress = onProgress
        )
        onProgress?.invoke("📄 Multi-page Notes PDF तैयार हो रही है...")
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
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return Intent.createChooser(viewIntent, "Open Notes PDF").apply {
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
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    suspend fun analyzeAudioIntoStructuredNotes(
        audioFile: File,
        durationSeconds: Int,
        context: Context? = null,
        onProgress: ((String) -> Unit)? = null
    ): Pair<StructuredLectureNotes, String> = withContext(Dispatchers.IO) {
        require(audioFile.exists() && audioFile.length() > 0L) { "Audio recording is empty." }

        if (!TapMindDirectAiFallback.hasUserDirectApiKey()) {
            throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
        }

        val tempDir = File(context?.cacheDir ?: audioFile.parentFile ?: File("/tmp"), "tapmind_audio_chunks")
        onProgress?.invoke("🎧 लंबी ऑडियो रिकॉर्डिंग तैयार हो रही है...")
        val splitResult = AudioChunkSplitter.splitAudioFileForWhisper(audioFile, tempDir)

        val fullTranscript = try {
            val totalParts = splitResult.chunkFiles.size
            val transcriptParts = mutableListOf<String>()
            splitResult.chunkFiles.forEachIndexed { idx, chunkFile ->
                val partNo = idx + 1
                if (totalParts > 1) {
                    onProgress?.invoke("🎙️ ऑडियो ट्रांसक्राइब हो रहा है (Part $partNo/$totalParts)...")
                } else {
                    onProgress?.invoke("🎙️ ऑडियो ट्रांसक्राइब हो रहा है...")
                }
                val (partText, _) = try {
                    TapMindDirectAiFallback.transcribeAudioFileWithUserKey(
                        audioFile = chunkFile,
                        mimeType = splitResult.mimeType
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (totalParts == 1) throw t
                    Log.w(TAG, "Audio chunk $partNo/$totalParts transcription warning: ${t.message}")
                    "" to "Groq Whisper"
                }
                if (partText.isNotBlank()) {
                    transcriptParts.add(partText.trim())
                }
                if (totalParts > 1 && partNo < totalParts) {
                    delay(250L)
                }
            }
            transcriptParts.joinToString("\n\n").trim()
        } finally {
            splitResult.cleanupTemporaryChunks()
        }

        if (fullTranscript.isBlank()) {
            throw IllegalStateException("ऑडियो में स्पष्ट आवाज़ नहीं मिल सकी। कृपया माइक के पास बोलकर पुनः रिकॉर्ड करें।")
        }

        val basePrompt = buildNotesSystemPrompt(durationSeconds)
        val transcriptChunks = splitTranscriptIntoChunks(fullTranscript, DEFAULT_TRANSCRIPT_CHUNK_MAX_CHARS)
        val totalSections = transcriptChunks.size
        val partNotesList = mutableListOf<StructuredLectureNotes>()
        var lastUsedModel = "Groq Whisper + Notes AI"

        transcriptChunks.forEachIndexed { idx, chunkText ->
            val partNo = idx + 1
            if (totalSections > 1) {
                onProgress?.invoke("📝 स्मार्ट नोट्स बन रहे हैं (Section $partNo/$totalSections)...")
            } else {
                onProgress?.invoke("📝 AI स्मार्ट नोट्स बना रहा है...")
            }

            val (chunkNotes, modelLabel) = synthesizeTranscriptSegmentWithAutoSplit(
                basePrompt = basePrompt,
                segmentText = chunkText,
                partIndex = partNo,
                totalParts = totalSections
            )
            partNotesList.add(chunkNotes)
            if (modelLabel.isNotBlank()) {
                lastUsedModel = modelLabel
            }
            if (totalSections > 1 && partNo < totalSections) {
                delay(450L)
            }
        }

        val mergedNotes = if (partNotesList.size == 1) {
            partNotesList.first()
        } else {
            mergeChunkedStructuredNotes(partNotesList)
        }
        return@withContext mergedNotes to lastUsedModel
    }

    private suspend fun synthesizeTranscriptSegmentWithAutoSplit(
        basePrompt: String,
        segmentText: String,
        partIndex: Int,
        totalParts: Int,
        depth: Int = 0
    ): Pair<StructuredLectureNotes, String> {
        val partHeader = if (totalParts > 1) {
            "LECTURE PART $partIndex OF $totalParts — VERBATIM TRANSCRIPT:\n\n"
        } else {
            "FULL VERBATIM AUDIO TRANSCRIPT:\n\n"
        }
        val userContent = "${partHeader}$segmentText\n\nReturn ONLY the valid JSON object with complete, high-value notes for this transcript."

        return try {
            val (rawText, modelUsed) = TapMindDirectAiFallback.synthesizeNotesChunkWithUserKey(
                systemPrompt = basePrompt,
                userContent = userContent
            )
            parseStructuredNotesJson(rawText) to modelUsed
        } catch (ce: CancellationException) {
            throw ce
        } catch (httpErr: TapMindDirectAiFallback.GroqHttpException) {
            // If a Groq model has a strict TPM/request-size cap (HTTP 413 or 400 context length),
            // automatically bisect this segment and synthesize both halves cleanly!
            val isTooLarge = httpErr.statusCode == 413 ||
                httpErr.rawBody.contains("context_length", ignoreCase = true) ||
                httpErr.rawBody.contains("Request too large", ignoreCase = true) ||
                httpErr.rawBody.contains("tokens per minute", ignoreCase = true)
            if (isTooLarge && depth < 3 && segmentText.length > 1_800) {
                val subChunks = splitTranscriptIntoChunks(segmentText, (segmentText.length / 2).coerceAtLeast(1_500))
                if (subChunks.size > 1) {
                    val subNotes = mutableListOf<StructuredLectureNotes>()
                    var subModel = ""
                    for (sub in subChunks) {
                        val (n, m) = synthesizeTranscriptSegmentWithAutoSplit(
                            basePrompt = basePrompt,
                            segmentText = sub,
                            partIndex = partIndex,
                            totalParts = totalParts,
                            depth = depth + 1
                        )
                        subNotes.add(n)
                        if (m.isNotBlank()) subModel = m
                        delay(350L)
                    }
                    return mergeChunkedStructuredNotes(subNotes) to subModel
                }
            }
            Log.w(TAG, "Chunk $partIndex/$totalParts synthesis failed (${httpErr.message}); using direct transcript fallback")
            buildTranscriptFallbackNotes(segmentText, partIndex, totalParts) to "Groq Whisper (Direct Notes)"
        } catch (t: Throwable) {
            Log.w(TAG, "Chunk $partIndex/$totalParts synthesis failed (${t.message}); using direct transcript fallback")
            buildTranscriptFallbackNotes(segmentText, partIndex, totalParts) to "Groq Whisper (Direct Notes)"
        }
    }

    private fun buildNotesSystemPrompt(durationSeconds: Int): String = """
You are an expert, deeply intelligent academic and personal note-maker.
Analyze the lecture transcript (total recording duration: ${formatDurationLabel(durationSeconds)}) and craft complete, clear, well-organized, high-value notes.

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
  "summary": "Clear overview of what this part/recording covers",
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

    /**
     * Pure-Kotlin sentence/paragraph boundary splitter so multi-hour lecture transcripts never
     * overflow Groq TPM or context limits.
     */
    internal fun splitTranscriptIntoChunks(
        transcript: String,
        maxChars: Int = DEFAULT_TRANSCRIPT_CHUNK_MAX_CHARS
    ): List<String> {
        val cleaned = transcript.trim()
        if (cleaned.isEmpty()) return emptyList()
        val safeMax = maxChars.coerceAtLeast(800)
        if (cleaned.length <= safeMax) return listOf(cleaned)

        val chunks = mutableListOf<String>()
        var cursor = 0
        val totalLen = cleaned.length
        while (cursor < totalLen) {
            val remaining = totalLen - cursor
            if (remaining <= safeMax) {
                val tail = cleaned.substring(cursor).trim()
                if (tail.isNotEmpty()) chunks.add(tail)
                break
            }
            val windowEnd = (cursor + safeMax).coerceAtMost(totalLen)
            val minBreak = cursor + (safeMax * 6 / 10)
            var breakIdx = -1

            // Prefer paragraph break, then sentence punctuation (. ! ? । \n), then whitespace
            val paraIdx = cleaned.lastIndexOf("\n\n", windowEnd)
            if (paraIdx >= minBreak) {
                breakIdx = paraIdx + 2
            } else {
                for (i in windowEnd downTo minBreak) {
                    val ch = cleaned[i - 1]
                    if (ch == '\n' || ch == '.' || ch == '!' || ch == '?' || ch == '।') {
                        breakIdx = i
                        break
                    }
                }
                if (breakIdx < 0) {
                    val spaceIdx = cleaned.lastIndexOf(' ', windowEnd)
                    breakIdx = if (spaceIdx >= minBreak) spaceIdx + 1 else windowEnd
                }
            }

            val piece = cleaned.substring(cursor, breakIdx).trim()
            if (piece.isNotEmpty()) chunks.add(piece)
            cursor = breakIdx
            while (cursor < totalLen && cleaned[cursor].isWhitespace()) cursor++
        }
        return chunks
    }

    /**
     * Pure-Kotlin map-reduce merger that combines multiple chronological chunk notes into one
     * unified, coherent [StructuredLectureNotes] document without losing any sections or points.
     */
    internal fun mergeChunkedStructuredNotes(parts: List<StructuredLectureNotes>): StructuredLectureNotes {
        if (parts.isEmpty()) {
            return StructuredLectureNotes(
                title = "Smart Study Notes",
                subject = "General",
                summary = ""
            )
        }
        if (parts.size == 1) return parts.first()

        val title = parts.firstOrNull {
            it.title.isNotBlank() && !it.title.equals("Smart Study Notes", ignoreCase = true)
        }?.title ?: parts.first().title.ifBlank { "Smart Study Notes" }

        val subject = parts.firstOrNull {
            it.subject.isNotBlank() &&
                !it.subject.equals("General", ignoreCase = true) &&
                !it.subject.equals("Audio Notes", ignoreCase = true)
        }?.subject ?: parts.first().subject.ifBlank { "General" }

        val summary = parts.mapNotNull { it.summary.trim().takeIf { s -> s.isNotBlank() } }
            .distinct()
            .take(4)
            .joinToString(" ")

        val mergedSections = mutableListOf<DynamicNoteSection>()
        for (part in parts) {
            for (sec in part.resolvedSections()) {
                val cleanPoints = sec.points.map { it.trim() }.filter { it.isNotBlank() }
                if (sec.heading.isBlank() && cleanPoints.isEmpty()) continue
                val existingIdx = if (sec.heading.isNotBlank()) {
                    mergedSections.indexOfFirst { it.heading.equals(sec.heading, ignoreCase = true) }
                } else {
                    -1
                }
                if (existingIdx >= 0) {
                    val existing = mergedSections[existingIdx]
                    mergedSections[existingIdx] = existing.copy(
                        points = (existing.points + cleanPoints).distinct()
                    )
                } else {
                    mergedSections.add(DynamicNoteSection(heading = sec.heading, points = cleanPoints))
                }
            }
        }

        return StructuredLectureNotes(
            title = title,
            subject = subject,
            summary = summary,
            sections = mergedSections
        )
    }

    internal fun buildTranscriptFallbackNotes(
        transcript: String,
        partIndex: Int,
        totalParts: Int
    ): StructuredLectureNotes {
        val rawSentences = transcript
            .replace("\r\n", "\n")
            .split(Regex("(?<=[.!?।])\\s+|\\n+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        val points = if (rawSentences.isNotEmpty()) rawSentences else listOf(transcript.trim())
        val heading = if (totalParts > 1) "Lecture Notes (Part $partIndex)" else "Recorded Lecture Notes"
        return StructuredLectureNotes(
            title = "Smart Study Notes",
            subject = "Lecture Recording",
            summary = points.take(2).joinToString(" ").take(320),
            sections = listOf(DynamicNoteSection(heading = heading, points = points))
        )
    }

    internal fun formatDurationLabel(durationSeconds: Int): String {
        val safeSec = durationSeconds.coerceAtLeast(0)
        val hours = safeSec / 3600
        val mins = (safeSec % 3600) / 60
        val secs = safeSec % 60
        return if (hours > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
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
        val durFormatted = formatDurationLabel(durationSeconds)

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
