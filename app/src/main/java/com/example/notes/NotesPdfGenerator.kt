package com.example.notes

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import com.example.ai.AiProviderConfigStore
import com.example.ai.AiProviderMode
import com.example.ai.TapMindDirectAiFallback
import com.example.ai.TapMindLiveGoogleSearchEngine
import com.example.data.LectureNoteEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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

    suspend fun generateNotesAndPdfFromAudio(
        context: Context,
        recorded: RecordedLectureAudio,
        onProgress: (suspend (String) -> Unit)? = null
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
        onProgress: (suspend (String) -> Unit)? = null
    ): GeneratedNotesPdfResult = withContext(Dispatchers.IO) {
        val (notes, modelUsed) = analyzeAudioIntoStructuredNotes(
            context = context,
            audioFile = audioFile,
            durationSeconds = durationSeconds,
            onProgress = onProgress
        )
        onProgress?.invoke("📄 Multi-page PDF तैयार हो रहा है...")
        val pdfFile = createStyledPdfFile(context, notes, durationSeconds)
        GeneratedNotesPdfResult(
            notes = notes,
            pdfFile = pdfFile,
            modelUsed = modelUsed
        )
    }

    /**
     * Generates a deeply researched, colorful heading-to-heading PDF for any user topic
     * using STRICTLY the currently selected Normal Mode AI provider and model.
     * Saved inside the same `notes_pdfs` library as recorded lecture notes.
     */
    suspend fun generateTopicNoteEntityWithNormalAi(
        context: Context,
        topicPrompt: String,
        onProgress: (suspend (String) -> Unit)? = null
    ): Pair<LectureNoteEntity, GeneratedNotesPdfResult> = withContext(Dispatchers.IO) {
        val generated = generateNotesPdfFromTopicWithNormalAi(
            context = context,
            topicPrompt = topicPrompt,
            onProgress = onProgress
        )
        val entity = LectureNoteEntity(
            title = generated.notes.title,
            subject = generated.notes.subject.ifBlank { "AI Research PDF" },
            durationSeconds = 0,
            summaryMarkdown = generated.notes.toReadablePreview(),
            spokenSummaryHindi = generated.notes.summary.ifBlank {
                "${generated.notes.title} का डिटेल्ड पीडीएफ तैयार होकर Notes PDF में सेव हो गया है।"
            },
            pdfFilePath = generated.pdfFile.absolutePath
        )
        entity to generated
    }

    suspend fun generateNotesPdfFromTopicWithNormalAi(
        context: Context,
        topicPrompt: String,
        onProgress: (suspend (String) -> Unit)? = null
    ): GeneratedNotesPdfResult = withContext(Dispatchers.IO) {
        val cleanTopic = topicPrompt.trim()
        require(cleanTopic.isNotBlank()) { "Please enter a topic to generate a PDF." }

        val activeModeLabel = when (AiProviderConfigStore.resolveEndpoint().mode) {
            AiProviderMode.GEMINI_API -> "Gemini"
            AiProviderMode.GEMINI_NORMAL_LIVE -> "Gemini 4 Live"
            AiProviderMode.CUSTOM_BASE_URL -> "SuperAvon"
            AiProviderMode.GROQ_API -> "Groq"
            else -> "Normal AI"
        }

        onProgress?.invoke("🔎 '$cleanTopic' पर डिटेल्ड रिसर्च कर रहा हूँ...")
        val researchDigest = runCatching {
            TapMindLiveGoogleSearchEngine.searchLiveGoogle(cleanTopic).toToolPayloadText()
        }.getOrDefault("").trim().take(6_500)

        onProgress?.invoke("🧠 $activeModeLabel से डिटेल्ड हेडिंग-टू-हेडिंग नोट्स बना रहा हूँ...")
        val systemPrompt = buildTopicResearchPdfSystemPrompt()
        val userPayload = buildString {
            appendLine("USER TOPIC / PDF REQUEST:")
            appendLine(cleanTopic)
            if (researchDigest.isNotBlank()) {
                appendLine()
                appendLine("LIVE WEB RESEARCH CONTEXT (verify & weave relevant facts accurately):")
                appendLine(researchDigest)
            }
            appendLine()
            appendLine("Return ONLY the valid JSON object with thorough, heading-to-heading, strictly relevant content.")
        }

        val (rawReply, usedModel) = TapMindDirectAiFallback.generateTextWithUserKey(
            systemPrompt = systemPrompt,
            userPrompt = userPayload,
            enableGoogleSearch = true,
            temperature = 0.25
        )
        val parsedNotes = parseStructuredNotesJson(rawReply).let { parsed ->
            val cleanTitle = parsed.title.takeIf {
                it.isNotBlank() && !it.equals("Smart Study Notes", ignoreCase = true)
            } ?: cleanTopic.take(80)
            parsed.copy(
                title = cleanTitle,
                subject = parsed.subject.ifBlank { "AI Research PDF" }
            )
        }

        onProgress?.invoke("🎨 कलरफुल हेडिंग-टू-हेडिंग PDF तैयार हो रहा है...")
        val pdfFile = createStyledPdfFile(
            context = context,
            notes = parsedNotes,
            durationSeconds = 0,
            sourceLabel = "AI PDF • $activeModeLabel"
        )
        GeneratedNotesPdfResult(
            notes = parsedNotes,
            pdfFile = pdfFile,
            modelUsed = usedModel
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

    internal const val MAX_TRANSCRIPT_CHUNK_CHARS = 9_000
    internal const val TRANSCRIPT_CHUNK_OVERLAP_CHARS = 300

    private fun mimeTypeForAudioFile(audioFile: File): String = when (audioFile.extension.lowercase()) {
        "mp3" -> "audio/mp3"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "3gp" -> "audio/3gpp"
        "amr" -> "audio/amr"
        "aac" -> "audio/aac"
        else -> "audio/mp4"
    }

    suspend fun analyzeAudioIntoStructuredNotes(
        audioFile: File,
        durationSeconds: Int
    ): Pair<StructuredLectureNotes, String> {
        throw IllegalStateException("Use analyzeAudioIntoStructuredNotes(context, audioFile, durationSeconds)")
    }

    suspend fun analyzeAudioIntoStructuredNotes(
        context: Context,
        audioFile: File,
        durationSeconds: Int,
        onProgress: (suspend (String) -> Unit)? = null
    ): Pair<StructuredLectureNotes, String> = withContext(Dispatchers.IO) {
        require(audioFile.exists() && audioFile.length() > 0L) { "Audio recording is empty." }

        if (!TapMindDirectAiFallback.hasAnyAudioTranscriptionKey()) {
            throw IllegalStateException(TapMindDirectAiFallback.missingSetupGuidanceHindi())
        }

        val chunks = AudioChunkSplitter.prepareAudioChunks(
            context = context,
            sourceFile = audioFile,
            totalDurationSeconds = durationSeconds
        )
        if (chunks.isEmpty()) {
            throw IllegalStateException("Audio recording could not be prepared.")
        }

        val combinedTranscriptParts = mutableListOf<String>()
        var whisperLabel = "whisper"
        try {
            chunks.forEachIndexed { idx, chunk ->
                val partNum = idx + 1
                if (chunks.size > 1) {
                    onProgress?.invoke("🎙️ ऑडियो ट्रांसक्रिप्शन: भाग $partNum/${chunks.size}...")
                } else {
                    onProgress?.invoke("🎙️ ऑडियो ट्रांसक्रिप्शन हो रहा है...")
                }
                val chunkMime = mimeTypeForAudioFile(chunk.file)
                val (transcriptText, usedWhisper) = TapMindDirectAiFallback.transcribePushToTalkAudioFile(
                    audioFile = chunk.file,
                    mimeType = chunkMime,
                    languageTag = "hi-IN"
                )
                whisperLabel = usedWhisper
                if (transcriptText.isNotBlank()) {
                    combinedTranscriptParts.add(transcriptText.trim())
                }
            }
        } finally {
            AudioChunkSplitter.cleanupChunks(chunks)
        }

        val fullTranscript = combinedTranscriptParts.joinToString("\n\n").trim()
        require(fullTranscript.isNotBlank()) { "Audio transcription returned empty text." }

        val systemPrompt = buildNotesSystemPrompt(durationSeconds)
        val transcriptChunks = splitTranscriptIntoChunks(
            transcript = fullTranscript,
            maxChunkChars = MAX_TRANSCRIPT_CHUNK_CHARS,
            overlapChars = TRANSCRIPT_CHUNK_OVERLAP_CHARS
        )

        val partialNotes = mutableListOf<StructuredLectureNotes>()
        var modelUsed = "Groq $whisperLabel"

        transcriptChunks.forEachIndexed { idx, chunkText ->
            val partNum = idx + 1
            if (transcriptChunks.size > 1) {
                onProgress?.invoke("📝 स्मार्ट नोट्स बना रहा हूँ: सेक्शन $partNum/${transcriptChunks.size}...")
            } else {
                onProgress?.invoke("📝 स्मार्ट नोट्स और संरचना बना रहा हूँ...")
            }
            val partHeader = if (transcriptChunks.size > 1) {
                "LECTURE TRANSCRIPT SEGMENT $partNum OF ${transcriptChunks.size}:\n\n"
            } else {
                "FULL VERBATIM AUDIO TRANSCRIPT:\n\n"
            }
            val (parsedSegment, used) = synthesizeTranscriptWithBisection(
                systemPrompt = systemPrompt,
                segmentPrefix = partHeader,
                transcriptSegment = chunkText,
                durationSeconds = durationSeconds,
                partLabel = if (transcriptChunks.size > 1) "Part $partNum/${transcriptChunks.size}" else ""
            )
            partialNotes.add(parsedSegment)
            modelUsed = used
        }

        val finalNotes = mergeChunkedStructuredNotes(partialNotes)
        return@withContext finalNotes to modelUsed
    }

    private suspend fun synthesizeTranscriptWithBisection(
        systemPrompt: String,
        segmentPrefix: String,
        transcriptSegment: String,
        durationSeconds: Int,
        partLabel: String,
        depth: Int = 0
    ): Pair<StructuredLectureNotes, String> {
        val clean = transcriptSegment.trim()
        if (clean.isBlank()) {
            return buildTranscriptFallbackNotes("", durationSeconds, partLabel) to "Transcript"
        }
        return try {
            val activeEndpoint = AiProviderConfigStore.resolveEndpoint()
            val (rawText, usedModel) = if (activeEndpoint.mode == AiProviderMode.GROQ_API && activeEndpoint.apiKeys.isNotEmpty()) {
                TapMindDirectAiFallback.synthesizeNotesChunkWithUserKey(
                    systemPrompt = systemPrompt,
                    userContent = "${segmentPrefix}${clean}\n\nReturn ONLY the valid JSON object containing strictly what was spoken, organized heading-to-heading in detail."
                )
            } else {
                TapMindDirectAiFallback.generateTextWithUserKey(
                    systemPrompt = systemPrompt,
                    userPrompt = "${segmentPrefix}${clean}\n\nReturn ONLY the valid JSON object containing strictly what was spoken, organized heading-to-heading in detail.",
                    enableGoogleSearch = false,
                    temperature = 0.2
                )
            }
            parseStructuredNotesJson(rawText) to usedModel
        } catch (ce: CancellationException) {
            throw ce
        } catch (httpErr: TapMindDirectAiFallback.GroqHttpException) {
            if ((httpErr.statusCode == 413 || httpErr.statusCode == 429) && clean.length > 1800 && depth < 3) {
                val mid = clean.length / 2
                val splitAt = clean.indexOf(' ', startIndex = mid).takeIf { it in (mid / 2)..(clean.length - 200) } ?: mid
                val firstHalf = clean.substring(0, splitAt).trim()
                val secondHalf = clean.substring(splitAt).trim()
                val (n1, m1) = synthesizeTranscriptWithBisection(
                    systemPrompt, "${segmentPrefix}(Part A) ", firstHalf, durationSeconds, partLabel, depth + 1
                )
                val (n2, _) = synthesizeTranscriptWithBisection(
                    systemPrompt, "${segmentPrefix}(Part B) ", secondHalf, durationSeconds, partLabel, depth + 1
                )
                mergeChunkedStructuredNotes(listOf(n1, n2)) to m1
            } else {
                buildTranscriptFallbackNotes(clean, durationSeconds, partLabel) to "Whisper Transcript Fallback"
            }
        } catch (_: Throwable) {
            buildTranscriptFallbackNotes(clean, durationSeconds, partLabel) to "Whisper Transcript Fallback"
        }
    }

    internal fun buildNotesSystemPrompt(durationSeconds: Int): String = """
You are a precision academic note-maker converting a verbatim spoken audio recording (duration: ${durationSeconds}s) into clean, detailed, heading-to-heading study notes.

STRICT FAITHFULNESS RULES (ZERO GARBAGE / ZERO FLUFF):
1. INCLUDE ONLY WHAT WAS ACTUALLY SPOKEN:
   - Never add unrelated facts, outside lectures, filler introductions, motivational quotes, generic disclaimers, or fabricated examples that were NOT in the recording!
   - If the recording mentions a concept, step, name, date, number, formula, definition, comparison, or explanation, preserve 100% of it in rich, clear detail.
   - Strip ONLY genuine noise/fillers ("umm", "aaa", throat clearing, repeated stutters, off-topic background chatter).
2. CLEAN, DETAILED HEADING-TO-HEADING STRUCTURE:
   - Group related spoken statements under clear, crisp, logical section headings matching the exact flow of the speech.
   - Do NOT invent empty or forced sections like "Quick Revision Q&A" or "Fun Facts" unless the speaker actually asked/covered them.
   - Write in the exact natural language spoken (Hindi Devanagari, Hinglish, or English).
3. Return ONLY a valid JSON object (no markdown fences, no extra commentary outside JSON):
{
  "title": "Concise, accurate title strictly from what was spoken",
  "subject": "Short topic/category label",
  "summary": "Direct 2-3 line overview covering ONLY the core message spoken",
  "sections": [
    {
      "heading": "Clear Heading #1 matching spoken topic",
      "points": [
        "Detailed, faithful point preserving every fact/step/example spoken...",
        "Next detailed spoken point..."
      ]
    }
  ]
}
    """.trimIndent()

    internal fun buildTopicResearchPdfSystemPrompt(): String = """
You are an expert researcher and textbook author creating a comprehensive, crystal-clear, colorful heading-to-heading study PDF on the exact topic requested by the user.

STRICT QUALITY RULES:
1. DEEP & COMPLETE RESEARCH:
   - Cover the requested topic thoroughly from fundamentals to advanced insights, key mechanisms, real-world examples, facts, data/dates, comparisons, advantages/limitations, and practical takeaways — zero fluff or off-topic filler!
2. CLEAN HEADING-TO-HEADING ORGANIZATION:
   - Break the guide into logical, well-named sections (typically 5–10 rich headings) where each heading has multiple detailed, scannable bullet points.
   - Match the user's preferred language (Devanagari Hindi, Hinglish, or English; keep technical terms clear).
3. ZERO GARBAGE / ZERO MARKDOWN CLUTTER:
   - Do NOT include AI disclaimers, chatty openers ("Here is your PDF!"), markdown code fences, or unrelated topics.
4. Return ONLY a valid JSON object with this exact schema:
{
  "title": "Clear, compelling document title",
  "subject": "Topic category (e.g. Science, History, Tech, Exam Notes)",
  "summary": "Clear, informative executive overview (2-4 crisp sentences)",
  "sections": [
    {
      "heading": "Descriptive Section Heading",
      "points": [
        "Rich, well-explained point with accurate facts/examples/steps...",
        "Additional detailed point..."
      ]
    }
  ]
}
    """.trimIndent()

    internal fun splitTranscriptIntoChunks(
        transcript: String,
        maxChunkChars: Int = MAX_TRANSCRIPT_CHUNK_CHARS,
        overlapChars: Int = TRANSCRIPT_CHUNK_OVERLAP_CHARS
    ): List<String> {
        val clean = transcript.trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= maxChunkChars) return listOf(clean)

        val safeMax = maxChunkChars.coerceAtLeast(500)
        val safeOverlap = overlapChars.coerceIn(0, safeMax / 4)
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < clean.length) {
            var end = (start + safeMax).coerceAtMost(clean.length)
            if (end < clean.length) {
                val windowStart = (start + (safeMax / 2)).coerceAtMost(end)
                val breakAt = clean.lastIndexOfAny(charArrayOf('\n', '.', '।', '?', '!', ' '), startIndex = end - 1)
                if (breakAt >= windowStart) {
                    end = breakAt + 1
                }
            }
            val slice = clean.substring(start, end).trim()
            if (slice.isNotEmpty()) {
                chunks.add(slice)
            }
            if (end >= clean.length) break
            start = (end - safeOverlap).coerceAtLeast(start + 1)
        }
        return chunks
    }

    internal fun mergeChunkedStructuredNotes(parts: List<StructuredLectureNotes>): StructuredLectureNotes {
        if (parts.isEmpty()) {
            return StructuredLectureNotes(
                title = "Smart Study Notes",
                subject = "Audio Notes",
                summary = ""
            )
        }
        if (parts.size == 1) return parts.first()

        val firstTitle = parts.firstOrNull {
            it.title.isNotBlank() && !it.title.equals("Smart Study Notes", ignoreCase = true)
        }?.title ?: parts.first().title.ifBlank { "Smart Study Notes" }

        val firstSubject = parts.firstOrNull {
            it.subject.isNotBlank() &&
                !it.subject.equals("General", ignoreCase = true) &&
                !it.subject.equals("Audio Notes", ignoreCase = true)
        }?.subject ?: parts.first().subject.ifBlank { "General" }

        val mergedSummary = parts.mapNotNull { it.summary.trim().takeIf { s -> s.isNotBlank() } }
            .distinct()
            .joinToString("\n\n")

        val mergedSectionsMap = LinkedHashMap<String, MutableList<String>>()
        val originalHeadingByKey = mutableMapOf<String, String>()
        for (part in parts) {
            for (sec in part.resolvedSections()) {
                val cleanHeading = sec.heading.trim().ifBlank { "Notes" }
                val key = cleanHeading.lowercase(Locale.ROOT)
                val targetList = mergedSectionsMap.getOrPut(key) { mutableListOf() }
                originalHeadingByKey.putIfAbsent(key, cleanHeading)
                for (pt in sec.points) {
                    val cleanPt = pt.trim()
                    if (cleanPt.isNotBlank() && !targetList.contains(cleanPt)) {
                        targetList.add(cleanPt)
                    }
                }
            }
        }
        val mergedSections = mergedSectionsMap.mapNotNull { (key, points) ->
            if (points.isEmpty()) null
            else DynamicNoteSection(
                heading = originalHeadingByKey[key] ?: key,
                points = points
            )
        }

        return StructuredLectureNotes(
            title = firstTitle,
            subject = firstSubject,
            summary = mergedSummary,
            sections = mergedSections
        )
    }

    internal fun buildTranscriptFallbackNotes(
        transcript: String,
        durationSeconds: Int,
        partLabel: String = ""
    ): StructuredLectureNotes {
        val clean = transcript.trim()
        val sentences = clean
            .split(Regex("(?<=[.।?!])\\s+|\\n+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        val sectionTitle = if (partLabel.isNotBlank()) "Transcript ($partLabel)" else "Full Recording Transcript"
        return StructuredLectureNotes(
            title = if (partLabel.isNotBlank()) "Lecture Notes ($partLabel)" else "Lecture Transcript Notes",
            subject = "Audio (${durationSeconds}s)",
            summary = sentences.take(2).joinToString(" ").ifBlank { clean.take(240) },
            sections = if (sentences.isNotEmpty()) {
                listOf(DynamicNoteSection(heading = sectionTitle, points = sentences))
            } else emptyList()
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
     * Renders a crisp, colorful, heading-to-heading multi-page A4 PDF with zero artificial truncation.
     * Each section uses a distinct cohesive color banner, matching soft tinted card, left accent bar,
     * and colorful bullets so notes read like a professionally designed study handbook.
     */
    fun createStyledPdfFile(
        context: Context,
        notes: StructuredLectureNotes,
        durationSeconds: Int,
        sourceLabel: String = ""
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
        val marginX = 38f
        val contentWidth = pageWidth - (marginX * 2f)
        val bottomMargin = 50f

        data class SectionPalette(val headerHex: String, val tintHex: String, val borderHex: String)
        val sectionPalettes = listOf(
            SectionPalette("#0D6E8A", "#EEF7FA", "#B8DCE7"), // Deep Teal
            SectionPalette("#3949AB", "#EFF1FA", "#C3CAE9"), // Royal Indigo
            SectionPalette("#1B7F5C", "#ECF7F2", "#B7DEC9"), // Emerald Green
            SectionPalette("#C46A08", "#FDF4EA", "#EBD0B0"), // Warm Amber
            SectionPalette("#6E3EA1", "#F4EEFA", "#D3BEEB"), // Plum Violet
            SectionPalette("#B83B5E", "#FBEFF2", "#E6BAC6")  // Deep Coral
        )

        val headerBgPaint = Paint().apply {
            color = Color.parseColor("#0B1F3A")
            style = Paint.Style.FILL
        }
        val headerAccentTopPaint = Paint().apply {
            color = Color.parseColor("#00C8FF")
            style = Paint.Style.FILL
        }
        val headerAccentRightPaint = Paint().apply {
            color = Color.parseColor("#1B7F5C")
            style = Paint.Style.FILL
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 18.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B8E3FF")
            textSize = 10f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#193D66")
            style = Paint.Style.FILL
        }
        val sectionHeadingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11.8f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1C2430")
            textSize = 10.6f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val summaryLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0B5A8C")
            textSize = 9.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val summaryBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EEF6FF")
            style = Paint.Style.FILL
        }
        val summaryBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#BDD8F5")
            style = Paint.Style.STROKE
            strokeWidth = 0.9f
        }
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#6E7B8B")
            textSize = 8.8f
        }
        val footerLinePaint = Paint().apply {
            color = Color.parseColor("#DCE6F2")
            strokeWidth = 0.8f
        }

        val pdf = PdfDocument()
        var pageNumber = 1
        var currentPage = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
        var canvas: Canvas = currentPage.canvas
        var y = 0f

        val dateLabel = SimpleDateFormat("dd MMM yyyy • hh:mm a", Locale.getDefault()).format(Date())
        val durFormatted = String.format(Locale.US, "%02d:%02d", durationSeconds / 60, durationSeconds % 60)
        val effectiveSource = sourceLabel.ifBlank {
            if (durationSeconds > 0) "Audio $durFormatted" else "AI Research PDF"
        }

        fun drawFooter(c: Canvas, pageNum: Int) {
            c.drawLine(marginX, pageHeight - 38f, pageWidth - marginX, pageHeight - 38f, footerLinePaint)
            c.drawText(
                "TapMind Notes  •  $effectiveSource  •  $dateLabel",
                marginX,
                pageHeight - 22f,
                footerPaint
            )
            val pageText = "Page $pageNum"
            val tw = footerPaint.measureText(pageText)
            c.drawText(pageText, pageWidth - marginX - tw, pageHeight - 22f, footerPaint)
        }

        fun startNewPage() {
            drawFooter(canvas, pageNumber)
            pdf.finishPage(currentPage)
            pageNumber++
            currentPage = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
            canvas = currentPage.canvas
            canvas.drawRect(0f, 0f, pageWidth * 0.65f, 5f, headerAccentTopPaint)
            canvas.drawRect(pageWidth * 0.65f, 0f, pageWidth.toFloat(), 5f, headerAccentRightPaint)
            y = 38f
        }

        fun ensureSpace(neededHeight: Float) {
            if (y + neededHeight > pageHeight - bottomMargin) {
                startNewPage()
            }
        }

        // Dynamic multi-line colorful hero header banner
        val wrappedTitleLines = wrapText(notes.title, titlePaint, contentWidth - 16f)
        val headerHeight = (62f + wrappedTitleLines.size * 23f).coerceAtLeast(94f)
        canvas.drawRect(0f, 0f, pageWidth.toFloat(), headerHeight, headerBgPaint)
        canvas.drawRect(0f, headerHeight - 5f, pageWidth * 0.68f, headerHeight, headerAccentTopPaint)
        canvas.drawRect(pageWidth * 0.68f, headerHeight - 5f, pageWidth.toFloat(), headerHeight, headerAccentRightPaint)

        // Subject pill badge
        val badgeText = "${notes.subject.ifBlank { "Notes" }}  •  $effectiveSource"
        val badgeW = (subtitlePaint.measureText(badgeText) + 18f).coerceAtMost(contentWidth)
        val badgeRect = RectF(marginX, 16f, marginX + badgeW, 33f)
        canvas.drawRoundRect(badgeRect, 8f, 8f, badgeBgPaint)
        canvas.drawText(badgeText, marginX + 9f, 28f, subtitlePaint)

        var titleY = 56f
        for (line in wrappedTitleLines) {
            canvas.drawText(line, marginX, titleY, titlePaint)
            titleY += 23f
        }
        canvas.drawText(dateLabel, marginX, headerHeight - 13f, subtitlePaint)
        y = headerHeight + 18f

        // Overview / Summary box (auto-paginated cleanly if long)
        if (notes.summary.isNotBlank()) {
            val summaryLines = wrapText(notes.summary, bodyPaint, contentWidth - 28f)
            val boxHeight = (summaryLines.size * 15f) + 32f
            if (y + boxHeight <= pageHeight - bottomMargin) {
                val rect = RectF(marginX, y, pageWidth - marginX, y + boxHeight)
                canvas.drawRoundRect(rect, 9f, 9f, summaryBgPaint)
                canvas.drawRoundRect(rect, 9f, 9f, summaryBorderPaint)
                val barRect = RectF(marginX, y, marginX + 5f, y + boxHeight)
                canvas.drawRoundRect(barRect, 3f, 3f, headerAccentTopPaint)
                canvas.drawText("OVERVIEW", marginX + 14f, y + 15f, summaryLabelPaint)
                var sy = y + 30f
                for (line in summaryLines) {
                    canvas.drawText(line, marginX + 14f, sy, bodyPaint)
                    sy += 15f
                }
                y = rect.bottom + 16f
            } else {
                ensureSpace(18f)
                canvas.drawText("OVERVIEW", marginX, y + 10f, summaryLabelPaint)
                y += 22f
                for (line in summaryLines) {
                    ensureSpace(16f)
                    canvas.drawText(line, marginX, y, bodyPaint)
                    y += 15f
                }
                y += 12f
            }
        }

        fun drawColorfulSection(sectionIndex: Int, heading: String, items: List<String>) {
            if (heading.isBlank() && items.isEmpty()) return
            val pal = sectionPalettes[sectionIndex % sectionPalettes.size]
            val secColor = Color.parseColor(pal.headerHex)
            val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(pal.tintHex)
                style = Paint.Style.FILL
            }
            val secBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(pal.borderHex)
                style = Paint.Style.STROKE
                strokeWidth = 0.8f
            }
            val secFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = secColor
                style = Paint.Style.FILL
            }
            val bulletPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = secColor
                style = Paint.Style.FILL
            }

            if (heading.isNotBlank()) {
                val headingText = "${sectionIndex + 1}.  $heading"
                val hLines = wrapText(headingText, sectionHeadingPaint, contentWidth - 22f)
                val bannerH = (hLines.size * 15.5f) + 12f
                ensureSpace(bannerH + 28f)
                val bannerRect = RectF(marginX, y, pageWidth - marginX, y + bannerH)
                canvas.drawRoundRect(bannerRect, 7f, 7f, secFillPaint)
                var hy = y + 17f
                for (hLine in hLines) {
                    canvas.drawText(hLine, marginX + 12f, hy, sectionHeadingPaint)
                    hy += 15.5f
                }
                y = bannerRect.bottom + 7f
            }

            for (item in items) {
                val wrapped = wrapText(item, bodyPaint, contentWidth - 32f)
                if (wrapped.isEmpty()) continue
                val cardH = (wrapped.size * 15f) + 10f
                if (cardH <= pageHeight - bottomMargin - 60f) {
                    ensureSpace(cardH + 4f)
                    val cardRect = RectF(marginX, y, pageWidth - marginX, y + cardH)
                    canvas.drawRoundRect(cardRect, 5f, 5f, tintPaint)
                    canvas.drawRoundRect(cardRect, 5f, 5f, secBorderPaint)
                    canvas.drawRect(marginX, y + 3f, marginX + 3.5f, y + cardH - 3f, secFillPaint)
                    canvas.drawCircle(marginX + 13f, y + 11.5f, 2.3f, bulletPaint)
                    var py = y + 15.5f
                    for (line in wrapped) {
                        canvas.drawText(line, marginX + 22f, py, bodyPaint)
                        py += 15f
                    }
                    y = cardRect.bottom + 5f
                } else {
                    wrapped.forEachIndexed { idx, line ->
                        ensureSpace(16f)
                        if (idx == 0) {
                            canvas.drawCircle(marginX + 8f, y - 3.5f, 2.3f, bulletPaint)
                        }
                        canvas.drawText(line, marginX + 18f, y, bodyPaint)
                        y += 15f
                    }
                    y += 4f
                }
            }
            y += 12f
        }

        val activeSections = notes.resolvedSections()
        activeSections.forEachIndexed { idx, section ->
            drawColorfulSection(idx, section.heading, section.points)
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
