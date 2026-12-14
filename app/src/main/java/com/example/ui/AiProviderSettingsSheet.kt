package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ai.AiProviderConfig
import com.example.ai.AiProviderMode
import com.example.ai.ProviderProfileConfig
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindErrorRose
import com.example.ui.theme.TapMindSuccessGreen
import com.example.ui.theme.TapMindWarningAmber

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiProviderSettingsSheet(
    currentConfig: AiProviderConfig,
    fetchedModelsByProvider: Map<AiProviderMode, List<String>>,
    isFetchingModels: Boolean,
    statusMessage: String,
    onFetchModels: (AiProviderConfig, AiProviderMode) -> Unit,
    onSaveAndRunDirect: (AiProviderConfig) -> Unit,
    onReloadPreloadedKey: () -> String?,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var geminiKeys by remember {
        mutableStateOf(currentConfig.geminiProfile.apiKeys.ifEmpty { listOf("") })
    }
    var geminiSelectedKeyIdx by remember {
        mutableIntStateOf(currentConfig.geminiProfile.selectedKeyIndex)
    }

    val revealedKeySlots = remember { mutableStateMapOf<Int, Boolean>() }

    fun buildDraftConfig(): AiProviderConfig {
        val gProfile = ProviderProfileConfig(
            apiKeys = geminiKeys,
            selectedKeyIndex = geminiSelectedKeyIdx,
            selectedModel = AiProviderConfig.LIVE_MODEL_ID,
            cachedFetchedModels = fetchedModelsByProvider[AiProviderMode.GEMINI_LIVE_WEBSOCKET]
                ?: listOf(AiProviderConfig.LIVE_MODEL_ID)
        ).sanitizedForPersistence()

        return AiProviderConfig(
            mode = AiProviderMode.GEMINI_LIVE_WEBSOCKET,
            geminiProfile = gProfile
        )
    }

    fun updateActiveKeys(newList: List<String>, newSelectedIdx: Int) {
        val cleaned = newList.ifEmpty { listOf("") }
        geminiKeys = cleaned
        geminiSelectedKeyIdx = newSelectedIdx.coerceIn(0, cleaned.lastIndex)
    }

    val validKeysCount = geminiKeys.count { it.isNotBlank() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Bolt,
                    contentDescription = stringResource(R.string.ai_provider_sheet_title),
                    tint = TapMindCyan,
                    modifier = Modifier.size(26.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.ai_provider_sheet_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.ai_provider_sheet_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Active Exclusive Route Summary Card
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
                border = BorderStroke(1.dp, TapMindSuccessGreen.copy(alpha = 0.55f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "⚡ Gemini 4 Live WebSocket Exclusive ($validKeysCount key(s))",
                        style = MaterialTheme.typography.labelLarge,
                        color = TapMindSuccessGreen,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Normal AI Mode and Task Mode each maintain their own persistent BidiGenerateContent WebSocket tunnel locked to ${AiProviderConfig.LIVE_MODEL_ID}. Tunnels pair automatically on message send or button tap and stay connected until you explicitly stop them.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = TapMindCyan.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.45f)),
                        modifier = Modifier.testTag("model_chip_gemini_4_live")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AutoAwesome,
                                contentDescription = null,
                                tint = TapMindCyan,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = "Locked Model: ${AiProviderConfig.LIVE_MODEL_ID} (Bidi WS)",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = TapMindCyan
                            )
                        }
                    }
                }
            }

            // Direct Gemini Multi-Key Vault
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Key,
                                contentDescription = "Gemini API Keys",
                                tint = TapMindSuccessGreen,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Direct Gemini API Keys (AIza / AQ.)",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = TapMindSuccessGreen.copy(alpha = 0.16f)
                        ) {
                            Text(
                                text = "$validKeysCount saved",
                                style = MaterialTheme.typography.labelSmall,
                                color = TapMindSuccessGreen,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    geminiKeys.forEachIndexed { idx, keyValue ->
                        val isPrimary = idx == geminiSelectedKeyIdx.coerceIn(0, geminiKeys.lastIndex)
                        val isRevealed = revealedKeySlots[idx] ?: false

                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isPrimary) {
                                TapMindSuccessGreen.copy(alpha = 0.08f)
                            } else {
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)
                            },
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (isPrimary) TapMindSuccessGreen.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                            )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { updateActiveKeys(geminiKeys, idx) },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        RadioButton(
                                            selected = isPrimary,
                                            onClick = { updateActiveKeys(geminiKeys, idx) },
                                            colors = RadioButtonDefaults.colors(selectedColor = TapMindSuccessGreen),
                                            modifier = Modifier.testTag("select_key_radio_GEMINI_LIVE_WEBSOCKET_$idx")
                                        )
                                        Text(
                                            text = if (isPrimary) "Key #${idx + 1} • Primary (Active)" else "Key #${idx + 1} • Backup (Failover)",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (isPrimary) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isPrimary) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    if (geminiKeys.size > 1 || keyValue.isNotBlank()) {
                                        IconButton(
                                            onClick = {
                                                val updated = geminiKeys.toMutableList()
                                                if (updated.size > 1) {
                                                    updated.removeAt(idx)
                                                    val nextPrimary = when {
                                                        idx == geminiSelectedKeyIdx -> 0
                                                        idx < geminiSelectedKeyIdx -> geminiSelectedKeyIdx - 1
                                                        else -> geminiSelectedKeyIdx
                                                    }
                                                    updateActiveKeys(updated, nextPrimary)
                                                } else {
                                                    updated[0] = ""
                                                    updateActiveKeys(updated, 0)
                                                }
                                            },
                                            modifier = Modifier
                                                .size(48.dp)
                                                .testTag("delete_key_button_GEMINI_LIVE_WEBSOCKET_$idx")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.DeleteOutline,
                                                contentDescription = "Remove key ${idx + 1}",
                                                tint = TapMindErrorRose,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }

                                OutlinedTextField(
                                    value = keyValue,
                                    onValueChange = { updatedText ->
                                        val nextList = geminiKeys.toMutableList()
                                        nextList[idx] = updatedText
                                        updateActiveKeys(nextList, geminiSelectedKeyIdx)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("api_key_input_GEMINI_LIVE_WEBSOCKET_$idx"),
                                    singleLine = true,
                                    placeholder = {
                                        Text(
                                            text = "Paste Gemini API Key (AIza... or AQ....)",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    visualTransformation = if (isRevealed) {
                                        VisualTransformation.None
                                    } else {
                                        PasswordVisualTransformation()
                                    },
                                    trailingIcon = {
                                        IconButton(
                                            onClick = { revealedKeySlots[idx] = !isRevealed },
                                            modifier = Modifier.size(48.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (isRevealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                contentDescription = if (isRevealed) "Hide key" else "Show key",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    },
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = TapMindSuccessGreen,
                                        unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    textStyle = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val reloadedKey = onReloadPreloadedKey()
                                if (!reloadedKey.isNullOrBlank()) {
                                    val filteredExisting = geminiKeys.filter { it.isNotBlank() && it != reloadedKey }
                                    updateActiveKeys(listOf(reloadedKey) + filteredExisting, 0)
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("reload_preloaded_key_button"),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.7f)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.reload_preloaded_key),
                                tint = TapMindCyan,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.reload_preloaded_key),
                                color = TapMindCyan,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                val appended = geminiKeys + ""
                                updateActiveKeys(appended, geminiSelectedKeyIdx)
                                revealedKeySlots[appended.lastIndex] = true
                            },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("add_another_key_button"),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, TapMindSuccessGreen.copy(alpha = 0.7f)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Add another Gemini key",
                                tint = TapMindSuccessGreen,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Add Backup Key",
                                color = TapMindSuccessGreen,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Live WebSocket Handshake Verification Button
            OutlinedButton(
                onClick = { onFetchModels(buildDraftConfig(), AiProviderMode.GEMINI_LIVE_WEBSOCKET) },
                enabled = !isFetchingModels,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("fetch_models_button"),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.7f))
            ) {
                if (isFetchingModels) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = TapMindCyan
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Testing Gemini 4 Live WebSocket...", color = TapMindCyan)
                } else {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Test Gemini 4 Live WebSocket connection",
                        tint = TapMindCyan,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.fetch_models_action),
                        color = TapMindCyan
                    )
                }
            }

            if (statusMessage.isNotBlank()) {
                val isErr = statusMessage.startsWith("Could not", ignoreCase = true) ||
                    statusMessage.contains("failed", ignoreCase = true) ||
                    statusMessage.startsWith("⚠️")
                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isErr) TapMindWarningAmber else TapMindSuccessGreen
                )
            }

            Button(
                onClick = {
                    onSaveAndRunDirect(buildDraftConfig())
                    onDismiss()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("save_provider_config_button"),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TapMindCyan,
                    contentColor = Color(0xFF080D1A)
                )
            ) {
                Text(
                    text = stringResource(R.string.save_provider_run_direct),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}
