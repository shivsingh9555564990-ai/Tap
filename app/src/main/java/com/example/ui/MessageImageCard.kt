package com.example.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest

data class ExtractedChatImage(
    val url: String,
    val altText: String = "",
    val isMarkdownImage: Boolean = false
)

private val MARKDOWN_IMAGE_REGEX = Regex("""!\[([^\]\n]*)]\(\s*(https?://[^)\s]+)\s*\)""", RegexOption.IGNORE_CASE)
private val STANDALONE_URL_REGEX = Regex("""https?://[^\s<>()\[\]"']+""", RegexOption.IGNORE_CASE)
private val IMAGE_EXT_REGEX = Regex("""\.(png|jpe?g|webp|gif|bmp|avif|svg)(?:$|[?#])""", RegexOption.IGNORE_CASE)
private val IMAGE_QUERY_HINT_REGEX = Regex("""[?&](format|fm|ext|output|type)=(png|jpe?g|webp|gif|bmp|avif)(?:&|$)""", RegexOption.IGNORE_CASE)

private fun trimTrailingUrlPunctuation(rawUrl: String): String {
    var url = rawUrl.trim()
    while (url.isNotEmpty() && url.last() in charArrayOf('.', ',', ';', ':', '!', '?', ']', '}', '>', '"', '\'')) {
        url = url.dropLast(1)
    }
    return url
}

/**
 * Dynamically extracts image URLs sent by any Base URL / AI model inside chat text.
 * Supports:
 * 1) Markdown images: `![caption](https://...)` (any domain or extension)
 * 2) Direct image URLs ending in common image extensions or carrying explicit image format query params
 * Never uses hardcoded domains.
 */
fun extractImageUrlsFromText(text: String): List<ExtractedChatImage> {
    if (text.isBlank()) return emptyList()
    val results = mutableListOf<ExtractedChatImage>()
    val seenUrls = linkedSetOf<String>()

    MARKDOWN_IMAGE_REGEX.findAll(text).forEach { match ->
        val alt = match.groupValues[1].trim()
        val url = trimTrailingUrlPunctuation(match.groupValues[2])
        if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
            if (seenUrls.add(url)) {
                results.add(
                    ExtractedChatImage(
                        url = url,
                        altText = alt,
                        isMarkdownImage = true
                    )
                )
            }
        }
    }

    STANDALONE_URL_REGEX.findAll(text).forEach { match ->
        val url = trimTrailingUrlPunctuation(match.value)
        val looksLikeImage = IMAGE_EXT_REGEX.containsMatchIn(url) ||
            IMAGE_QUERY_HINT_REGEX.containsMatchIn(url)
        if (looksLikeImage && seenUrls.add(url)) {
            results.add(
                ExtractedChatImage(
                    url = url,
                    altText = "",
                    isMarkdownImage = false
                )
            )
        }
    }

    return results
}

/**
 * Strips raw `![alt](url)` markdown tags from displayed message text once rendered as image cards,
 * keeping regular text and captions clean.
 */
fun stripRenderedMarkdownImages(text: String): String {
    if (text.isBlank()) return text
    return MARKDOWN_IMAGE_REGEX.replace(text, "")
        .replace(Regex("""\n{3,}"""), "\n\n")
        .trim()
}

@Composable
fun ChatMessageImageCards(
    images: List<ExtractedChatImage>,
    modifier: Modifier = Modifier
) {
    if (images.isEmpty()) return
    val context = LocalContext.current
    var previewImage by remember { mutableStateOf<ExtractedChatImage?>(null) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        images.forEachIndexed { idx, image ->
            var loadFailed by remember(image.url) { mutableStateOf(false) }
            if (!loadFailed) {
                val request = remember(image.url, context) {
                    ImageRequest.Builder(context)
                        .data(image.url)
                        .crossfade(true)
                        .build()
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { previewImage = image }
                        .testTag("chat_image_card_$idx")
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SubcomposeAsyncImage(
                            model = request,
                            contentDescription = image.altText.ifBlank { "Shared image" },
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 110.dp, max = 380.dp),
                            loading = {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 140.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(26.dp),
                                        strokeWidth = 2.5.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            },
                            error = {
                                // Collapse silently if the link is not actually a renderable image.
                                loadFailed = true
                            }
                        )
                        if (image.altText.isNotBlank()) {
                            Text(
                                text = image.altText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    val selected = previewImage
    if (selected != null) {
        Dialog(
            onDismissRequest = { previewImage = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f))
                    .clickable { previewImage = null }
            ) {
                SubcomposeAsyncImage(
                    model = remember(selected.url, context) {
                        ImageRequest.Builder(context)
                            .data(selected.url)
                            .crossfade(true)
                            .build()
                    },
                    contentDescription = selected.altText.ifBlank { "Full image preview" },
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 8.dp, vertical = 64.dp),
                    loading = {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = Color.White)
                        }
                    }
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 12.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            runCatching {
                                val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(selected.url)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(viewIntent)
                            }
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                            .testTag("chat_image_open_browser_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.OpenInBrowser,
                            contentDescription = "Open image link",
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    IconButton(
                        onClick = { previewImage = null },
                        modifier = Modifier
                            .size(48.dp)
                            .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                            .testTag("chat_image_close_preview_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close preview",
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        }
    }
}
