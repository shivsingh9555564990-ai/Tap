package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.runtime.LaunchedEffect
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
import com.example.ai.AiProviderConfigStore
import com.example.ai.AiProviderMode
import com.example.ai.ProviderProfileConfig
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindErrorRose
import com.example.ui.theme.TapMindSuccessGreen
import com.example.ui.theme.TapMindWarningAmber

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AiProviderSettingsSheet(
    currentConfig: AiProviderConfig,
    fetchedModelsByProvider: Map<AiProviderMode, List<String>>,
    isFetchingModels: Boolean,
    statusMessage: String,
    onFetchModels: (AiProviderConfig, AiProviderMode) -> Unit,
    onSaveAndRunDirect: (AiProviderConfig) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var selectedMode by remember { mutableStateOf(currentConfig.mode) }
    var firebaseSelectedModel by remember {
        mutableStateOf(currentConfig.firebaseProfile.selectedModel)
    }

    // Completely independent editable drafts for Firebase, Gemini Key, & Groq Key — never wiped while user is typing/fetching!
    var geminiKeys by remember {
        mutableStateOf(
            currentConfig.geminiProfile.apiKeys.ifEmpty { listOf("") }
        )
    }
    var geminiSelectedKeyIdx by remember {
        mutableIntStateOf(currentConfig.geminiProfile.selectedKeyIndex)
    }
    var geminiSelectedModel by remember {
        mutableStateOf(currentConfig.geminiProfile.selectedModel)
    }

    var groqKeys by remember {
        mutableStateOf(
            currentConfig.groqProfile.apiKeys.ifEmpty { listOf("") }
        )
    }
    var groqSelectedKeyIdx by remember {
        mutableIntStateOf(currentConfig.groqProfile.selectedKeyIndex)
    }
    var groqSelectedModel by remember {
        mutableStateOf(currentConfig.groqProfile.selectedModel)
    }

    val revealedKeySlots = remember { mutableStateMapOf<String, Boolean>() }

    fun buildDraftConfig(): AiProviderConfig {
        val fProfile = ProviderProfileConfig(
            apiKeys = emptyList(),
            selectedKeyIndex = 0,
            selectedModel = firebaseSelectedModel.trim(),
            cachedFetchedModels = fetchedModelsByProvider[AiProviderMode.FIREBASE_FREE]
                ?: currentConfig.firebaseProfile.cachedFetchedModels
        ).sanitizedForPersistence()

        val gProfile = ProviderProfileConfig(
            apiKeys = geminiKeys,
            selectedKeyIndex = geminiSelectedKeyIdx,
            selectedModel = geminiSelectedModel.trim(),
            cachedFetchedModels = fetchedModelsByProvider[AiProviderMode.GEMINI_LIVE_WEBSOCKET]
                ?: currentConfig.geminiProfile.cachedFetchedModels
        ).sanitizedForPersistence()

        val qProfile = ProviderProfileConfig(
            apiKeys = groqKeys,
            selectedKeyIndex = groqSelectedKeyIdx,
            selectedModel = groqSelectedModel.trim(),
            cachedFetchedModels = fetchedModelsByProvider[AiProviderMode.GROQ_LIVE_PIPE]
                ?: currentConfig.groqProfile.cachedFetchedModels
        ).sanitizedForPersistence()

        return AiProviderConfig(
            mode = selectedMode,
            firebaseProfile = fProfile,
            geminiProfile = gProfile,
            groqProfile = qProfile,
            customBaseUrl = AiProviderConfig.GROQ_BASE_URL
        )
    }

    val draftConfig = buildDraftConfig()
    val resolvedPreview = AiProviderConfigStore.resolveEndpoint(draftConfig)

    val activeKeysList = if (selectedMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET) geminiKeys else groqKeys
    val activeKeyIndex = if (selectedMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET) geminiSelectedKeyIdx else groqSelectedKeyIdx
    val activeSelectedModel = when (selectedMode) {
        AiProviderMode.FIREBASE_FREE -> firebaseSelectedModel
        AiProviderMode.GEMINI_LIVE_WEBSOCKET -> geminiSelectedModel
        AiProviderMode.GROQ_LIVE_PIPE -> groqSelectedModel
    }

    fun updateActiveKeys(newList: List<String>, newSelectedIdx: Int) {
        val boundedIdx = if (newList.isEmpty()) 0 else newSelectedIdx.coerceIn(0, newList.lastIndex)
        if (selectedMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET) {
            geminiKeys = newList.ifEmpty { listOf("") }
            geminiSelectedKeyIdx = boundedIdx
        } else if (selectedMode == AiProviderMode.GROQ_LIVE_PIPE) {
            groqKeys = newList.ifEmpty { listOf("") }
            groqSelectedKeyIdx = boundedIdx
        }
    }

    fun updateActiveSelectedModel(newModel: String) {
        when (selectedMode) {
            AiProviderMode.FIREBASE_FREE -> firebaseSelectedModel = newModel
            AiProviderMode.GEMINI_LIVE_WEBSOCKET -> geminiSelectedModel = newModel
            AiProviderMode.GROQ_LIVE_PIPE -> groqSelectedModel = newModel
        }
    }

    // Fetch live models cleanly on tab switch if list isn't populated yet
    LaunchedEffect(selectedMode) {
        val existingModels = fetchedModelsByProvider[selectedMode].orEmpty()
        if (!isFetchingModels && existingModels.isEmpty()) {
            onFetchModels(draftConfig, selectedMode)
        }
    }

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
                Column {
                    Text(
                        text = stringResource(R.string.ai_provider_sheet_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Choose ONE strictly separate route (zero mixing across Firebase, Gemini Key & Groq).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 3 Strictly Separated Provider Root Tabs
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val modeLabels = listOf(
                    AiProviderMode.FIREBASE_FREE to "Firebase Free 🔥",
                    AiProviderMode.GEMINI_LIVE_WEBSOCKET to "My Gemini Key 🔑",
                    AiProviderMode.GROQ_LIVE_PIPE to "My Groq Key ⚡"
                )
                modeLabels.forEach { (mode, label) ->
                    val isSelected = selectedMode == mode
                    FilterChip(
                        selected = isSelected,
                        onClick = { selectedMode = mode },
                        label = { Text(label, maxLines = 1, fontWeight = FontWeight.SemiBold) },
                        leadingIcon = if (isSelected) {
                            {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        } else null,
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = TapMindCyan.copy(alpha = 0.2f),
                            selectedLabelColor = TapMindCyan,
                            selectedLeadingIconColor = TapMindCyan
                        ),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("provider_mode_${mode.name.lowercase()}")
                    )
                }
            }

            // Active Connection Summary Card
            val activeAccent = when (selectedMode) {
                AiProviderMode.FIREBASE_FREE -> TapMindWarningAmber
                AiProviderMode.GEMINI_LIVE_WEBSOCKET -> TapMindSuccessGreen
                AiProviderMode.GROQ_LIVE_PIPE -> TapMindCyan
            }
            val validKeysCount = if (selectedMode == AiProviderMode.FIREBASE_FREE) 0 else activeKeysList.count { it.isNotBlank() }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                border = BorderStroke(1.dp, activeAccent.copy(alpha = 0.55f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = when (selectedMode) {
                            AiProviderMode.FIREBASE_FREE ->
                                "Route: Built-in Firebase Free 🔥 (Zero API key needed)"
                            AiProviderMode.GEMINI_LIVE_WEBSOCKET ->
                                "Route: My Gemini API Key 🔑 ($validKeysCount key(s) • ALL models + Live WS)"
                            AiProviderMode.GROQ_LIVE_PIPE ->
                                "Route: My Groq API Key ⚡ ($validKeysCount key(s) • Key #${activeKeyIndex + 1} primary)"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = activeAccent,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = when (selectedMode) {
                            AiProviderMode.FIREBASE_FREE ->
                                "Runs 100% through Firebase AI Logic for both Task & Normal mode. Live models open WebSocket; standard models use fast stream."
                            AiProviderMode.GEMINI_LIVE_WEBSOCKET ->
                                "Runs 100% on YOUR Gemini API key(s) for both Task & Normal mode. Pick ANY model (2.5 Pro/Flash, 3.5, 4, Live WS). Only Live models connect via WebSocket!"
                            AiProviderMode.GROQ_LIVE_PIPE ->
                                "Runs 100% on YOUR Groq API key(s) over ultra-fast HTTP/2 pipe (never forces WebSocket or mixes with Firebase)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Multi-Key Management Box (only shown for My Gemini Key & My Groq Key — NEVER mixed with Firebase Free!)
            if (selectedMode != AiProviderMode.FIREBASE_FREE) {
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
                                    contentDescription = "API Keys",
                                    tint = activeAccent,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = if (selectedMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET) {
                                        "Gemini API Keys (AIza / AQ.)"
                                    } else {
                                        "Groq API Keys (gsk_...)"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = activeAccent.copy(alpha = 0.16f)
                            ) {
                                Text(
                                    text = "$validKeysCount saved",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = activeAccent,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }

                        activeKeysList.forEachIndexed { idx, keyValue ->
                            val isPrimary = idx == activeKeyIndex.coerceIn(0, activeKeysList.lastIndex)
                            val revealSlotKey = "${selectedMode.name}_$idx"
                            val isRevealed = revealedKeySlots[revealSlotKey] ?: false

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isPrimary) {
                                    activeAccent.copy(alpha = 0.08f)
                                } else {
                                    MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)
                                },
                                border = BorderStroke(
                                    width = 1.dp,
                                    color = if (isPrimary) activeAccent.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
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
                                            .clickable { updateActiveKeys(activeKeysList, idx) },
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            RadioButton(
                                                selected = isPrimary,
                                                onClick = { updateActiveKeys(activeKeysList, idx) },
                                                colors = RadioButtonDefaults.colors(selectedColor = activeAccent),
                                                modifier = Modifier.testTag("select_key_radio_${selectedMode.name}_$idx")
                                            )
                                            Text(
                                                text = if (isPrimary) "Key #${idx + 1} • Primary (Active)" else "Key #${idx + 1} • Backup (Fallback)",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = if (isPrimary) FontWeight.Bold else FontWeight.Medium,
                                                color = if (isPrimary) activeAccent else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }

                                        if (activeKeysList.size > 1 || keyValue.isNotBlank()) {
                                            IconButton(
                                                onClick = {
                                                    val updated = activeKeysList.toMutableList()
                                                    if (updated.size > 1) {
                                                        updated.removeAt(idx)
                                                        val nextPrimary = when {
                                                            idx == activeKeyIndex -> 0
                                                            idx < activeKeyIndex -> activeKeyIndex - 1
                                                            else -> activeKeyIndex
                                                        }
                                                        updateActiveKeys(updated, nextPrimary)
                                                    } else {
                                                        updated[0] = ""
                                                        updateActiveKeys(updated, 0)
                                                    }
                                                },
                                                modifier = Modifier
                                                    .size(48.dp)
                                                    .testTag("delete_key_button_${selectedMode.name}_$idx")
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
                                            val nextList = activeKeysList.toMutableList()
                                            nextList[idx] = updatedText
                                            updateActiveKeys(nextList, activeKeyIndex)
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("api_key_input_${selectedMode.name}_$idx"),
                                        singleLine = true,
                                        placeholder = {
                                            Text(
                                                text = if (selectedMode == AiProviderMode.GEMINI_LIVE_WEBSOCKET) {
                                                    "Paste Gemini Key (AIza... or AQ....)"
                                                } else {
                                                    "Paste Groq Key (gsk_...)"
                                                },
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
                                                onClick = { revealedKeySlots[revealSlotKey] = !isRevealed },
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
                                            focusedBorderColor = activeAccent,
                                            unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                                        ),
                                        shape = RoundedCornerShape(10.dp),
                                        textStyle = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                val appended = activeKeysList + ""
                                updateActiveKeys(appended, activeKeyIndex)
                                revealedKeySlots["${selectedMode.name}_${appended.lastIndex}"] = true
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("add_another_key_button"),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, activeAccent.copy(alpha = 0.7f)),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Add another API key",
                                tint = activeAccent,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Add Another API Key (Auto Failover)",
                                color = activeAccent,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // Real-Time Model Fetch Button
            OutlinedButton(
                onClick = { onFetchModels(draftConfig, selectedMode) },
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
                    Text("Fetching Real-Time Models...", color = TapMindCyan)
                } else {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Refresh live models",
                        tint = TapMindCyan,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (selectedMode == AiProviderMode.FIREBASE_FREE) {
                            "Refresh Built-in Firebase Models"
                        } else {
                            stringResource(R.string.fetch_models_action)
                        },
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

            // Real-Time Fetched Models Selection (Applies cleanly to BOTH Task Mode & Normal Mode!)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = TapMindCyan,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "${selectedMode.displayName} Models (Task + Normal Mode):",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val modelsForActiveMode = fetchedModelsByProvider[selectedMode].orEmpty()
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = activeSelectedModel.isBlank(),
                    onClick = { updateActiveSelectedModel("") },
                    label = { Text("Auto Fastest") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = TapMindSuccessGreen.copy(alpha = 0.2f),
                        selectedLabelColor = TapMindSuccessGreen
                    ),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("model_chip_auto_best")
                )

                val displayModels = buildList {
                    if (activeSelectedModel.isNotBlank()) add(activeSelectedModel)
                    addAll(modelsForActiveMode)
                }.distinct().let { list ->
                    when (selectedMode) {
                        AiProviderMode.FIREBASE_FREE ->
                            list.filter { com.example.ai.GeminiDirectKeyLiveEngine.isFreeTierGeminiModel(it) }
                        AiProviderMode.GEMINI_LIVE_WEBSOCKET ->
                            list.filter { com.example.ai.GeminiDirectKeyLiveEngine.isUsableDirectKeyGeminiModel(it) }
                        AiProviderMode.GROQ_LIVE_PIPE ->
                            list.filter { it != "qwen/qwen3.8-27b" }
                    }
                }

                displayModels.forEach { modelId ->
                    val isChosen = activeSelectedModel == modelId
                    val isLiveWsModel = selectedMode != AiProviderMode.GROQ_LIVE_PIPE &&
                        com.example.ai.GeminiDirectKeyLiveEngine.isBidiOnlyModel(modelId)
                    FilterChip(
                        selected = isChosen,
                        onClick = { updateActiveSelectedModel(modelId) },
                        label = {
                            Text(
                                text = if (isLiveWsModel) {
                                    "⚡ ${modelId.substringAfterLast('/')}"
                                } else {
                                    modelId.substringAfterLast('/')
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = TapMindCyan.copy(alpha = 0.2f),
                            selectedLabelColor = TapMindCyan
                        ),
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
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
