package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.example.ai.PlanModeProviderType
import com.example.ai.ProviderProfileConfig
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindSuccessGreen
import com.example.ui.theme.TapMindWarningAmber

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiProviderSettingsSheet(
    currentConfig: AiProviderConfig,
    fetchedModelsByProvider: Map<AiProviderMode, List<String>>,
    isFetchingModels: Boolean,
    statusMessage: String,
    isFloatingTtsModeEnabled: Boolean = false,
    onToggleFloatingTtsMode: (Boolean) -> Unit = {},
    isDemoMaxStreamingEnabled: Boolean = false,
    onToggleDemoMaxStreaming: (Boolean) -> Unit = {},
    isScreenHighlighterEnabled: Boolean = true,
    onToggleScreenHighlighter: (Boolean) -> Unit = {},
    onFetchModels: (AiProviderConfig, AiProviderMode) -> Unit,
    onSaveAndRunDirect: (AiProviderConfig) -> Unit,
    onReloadPreloadedGeminiKey: () -> String?,
    planCustomFetchedModels: List<String> = emptyList(),
    onFetchPlanCustomModels: (AiProviderConfig) -> Unit = {},
    customMusicBaseUrl: String = "",
    onUpdateCustomMusicBaseUrl: (String) -> Unit = {},
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var customMusicUrlInput by remember(customMusicBaseUrl) { mutableStateOf(customMusicBaseUrl) }

    // Dedicated Task Mode Gemini 4 Live Key Vault state
    val geminiTaskKeys = remember {
        mutableStateListOf<String>().apply {
            val saved = currentConfig.geminiTaskProfile.apiKeys
            if (saved.isEmpty()) add("") else addAll(saved)
        }
    }
    var geminiSelectedKeyIdx by remember {
        mutableIntStateOf(currentConfig.geminiTaskProfile.selectedKeyIndex.coerceAtLeast(0))
    }

    // Dedicated Plan Mode Custom Base URL state
    var planBaseUrlInput by remember {
        mutableStateOf(
            currentConfig.planCustomBaseUrlProfile.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL }
        )
    }
    var planCustomApiKeyInput by remember {
        mutableStateOf(currentConfig.planCustomBaseUrlProfile.primaryApiKey())
    }
    var planCustomSelectedModelId by remember {
        mutableStateOf(currentConfig.planCustomBaseUrlProfile.selectedModel)
    }
    var userPickedPlanCustomModel by remember { mutableStateOf(false) }

    // Dedicated Normal AI, Notes & Floating Orb Custom Base URL state
    var customBaseUrlInput by remember {
        mutableStateOf(
            currentConfig.customBaseUrlProfile.baseUrl.ifBlank { AiProviderConfig.CUSTOM_BASE_URL }
        )
    }
    var customApiKeyInput by remember {
        mutableStateOf(currentConfig.customBaseUrlProfile.primaryApiKey())
    }
    var customSelectedModelId by remember {
        mutableStateOf(currentConfig.customBaseUrlProfile.selectedModel)
    }
    var userPickedCustomModel by remember { mutableStateOf(false) }

    val selectedModelId = customSelectedModelId
    fun updateSelectedModelId(newId: String) {
        customSelectedModelId = newId.trim()
        userPickedCustomModel = true
    }

    var modelSearchQuery by remember { mutableStateOf("") }
    var showCustomModelBox by remember { mutableStateOf(false) }
    var customModelInput by remember { mutableStateOf("") }
    var showKeysPlaintext by remember { mutableStateOf(false) }

    val availableCustomModels = remember(
        fetchedModelsByProvider,
        currentConfig.customBaseUrlProfile.cachedFetchedModels,
        customSelectedModelId
    ) {
        val live = fetchedModelsByProvider[AiProviderMode.CUSTOM_BASE_URL].orEmpty()
        val cached = currentConfig.customBaseUrlProfile.cachedFetchedModels
        val base = live.ifEmpty { cached }.map { it.trim() }.filter { it.isNotBlank() }
        val cleanSel = customSelectedModelId.trim()
        buildList {
            if (cleanSel.isNotBlank() && base.none { it == cleanSel }) {
                add(cleanSel)
            }
            addAll(base)
        }.distinct()
    }

    val availablePlanCustomModels = remember(
        planCustomFetchedModels,
        currentConfig.planCustomBaseUrlProfile.cachedFetchedModels,
        planCustomSelectedModelId
    ) {
        val base = planCustomFetchedModels
            .ifEmpty { currentConfig.planCustomBaseUrlProfile.cachedFetchedModels }
            .map { it.trim() }
            .filter { it.isNotBlank() }
        val cleanSel = planCustomSelectedModelId.trim()
        buildList {
            if (cleanSel.isNotBlank() && base.none { it == cleanSel }) {
                add(cleanSel)
            }
            addAll(base)
        }.distinct()
    }

    val availableModels = availableCustomModels
    val filteredModels = remember(availableModels, modelSearchQuery) {
        val q = modelSearchQuery.trim().lowercase()
        if (q.isBlank()) availableModels else availableModels.filter { it.lowercase().contains(q) }
    }

    fun buildDraftConfig(): AiProviderConfig {
        val rawGeminiKeys = geminiTaskKeys.toList()
        val safeGeminiIdx = if (rawGeminiKeys.isEmpty()) 0 else geminiSelectedKeyIdx.coerceIn(0, rawGeminiKeys.lastIndex)
        val pendingCustomTyped = if (showCustomModelBox) customModelInput.trim() else ""
        val chosenCustom = (if (pendingCustomTyped.isNotBlank()) {
            pendingCustomTyped
        } else {
            customSelectedModelId.trim()
        }).ifBlank {
            availableCustomModels.firstOrNull().orEmpty()
        }
        val mergedCustomList = if (chosenCustom.isNotBlank() && availableCustomModels.none { it == chosenCustom }) {
            listOf(chosenCustom) + availableCustomModels
        } else {
            availableCustomModels
        }
        val normalizedCustomUrl = AiProviderConfigStore.normalizeBaseUrl(
            customBaseUrlInput,
            fallback = AiProviderConfig.CUSTOM_BASE_URL
        )
        val chosenPlanCustom = planCustomSelectedModelId.trim()
            .ifBlank { availablePlanCustomModels.firstOrNull().orEmpty() }
        val mergedPlanCustomList = if (chosenPlanCustom.isNotBlank() && availablePlanCustomModels.none { it == chosenPlanCustom }) {
            listOf(chosenPlanCustom) + availablePlanCustomModels
        } else {
            availablePlanCustomModels
        }
        return currentConfig.copy(
            mode = AiProviderMode.CUSTOM_BASE_URL,
            customBaseUrlProfile = ProviderProfileConfig(
                apiKeys = listOfNotNull(customApiKeyInput.trim().takeIf { it.isNotBlank() }),
                selectedKeyIndex = 0,
                selectedModel = chosenCustom,
                cachedFetchedModels = mergedCustomList,
                baseUrl = normalizedCustomUrl
            ),
            geminiTaskProfile = ProviderProfileConfig(
                apiKeys = rawGeminiKeys,
                selectedKeyIndex = safeGeminiIdx,
                selectedModel = AiProviderConfig.GEMINI_TASK_LIVE_MODEL,
                cachedFetchedModels = listOf(AiProviderConfig.GEMINI_TASK_LIVE_MODEL)
            ),
            planModeProviderType = PlanModeProviderType.CUSTOM_BASE_URL,
            planCustomBaseUrlProfile = ProviderProfileConfig(
                apiKeys = listOfNotNull(planCustomApiKeyInput.trim().takeIf { it.isNotBlank() }),
                selectedKeyIndex = 0,
                selectedModel = chosenPlanCustom,
                cachedFetchedModels = mergedPlanCustomList,
                baseUrl = AiProviderConfigStore.normalizeBaseUrl(
                    planBaseUrlInput,
                    fallback = AiProviderConfig.CUSTOM_BASE_URL
                )
            )
        )
    }

    val validGeminiKeyCount = geminiTaskKeys.count { it.isNotBlank() }

    LaunchedEffect(availablePlanCustomModels) {
        if (!userPickedPlanCustomModel && planCustomSelectedModelId.isBlank() && availablePlanCustomModels.isNotEmpty()) {
            planCustomSelectedModelId = availablePlanCustomModels.first()
        }
    }

    LaunchedEffect(availableCustomModels) {
        if (!userPickedCustomModel && customSelectedModelId.isBlank() && availableCustomModels.isNotEmpty()) {
            customSelectedModelId = availableCustomModels.first()
        }
    }

    LaunchedEffect(Unit) {
        if (availableCustomModels.isEmpty() && !isFetchingModels) {
            onFetchModels(buildDraftConfig(), AiProviderMode.CUSTOM_BASE_URL)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.testTag("ai_provider_settings_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.ai_provider_sheet_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.ai_provider_sheet_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("close_provider_sheet_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close Settings"
                    )
                }
            }

            // Separate Routing Summary + Task Mode Gemini 4 Live Key Vault Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = TapMindSuccessGreen.copy(alpha = 0.08f),
                border = BorderStroke(1.4.dp, TapMindSuccessGreen.copy(alpha = 0.65f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("gemini_task_vault_card")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Execute Mode: Gemini 4 Live (WS) ($validGeminiKeyCount)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Model: gemini-4-live (Silent Tool-Only • Shared Memory with Plan Mode)",
                                style = MaterialTheme.typography.labelSmall,
                                color = TapMindSuccessGreen,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { showKeysPlaintext = !showKeysPlaintext },
                                modifier = Modifier.testTag("toggle_gemini_key_visibility_button")
                            ) {
                                Icon(
                                    imageVector = if (showKeysPlaintext) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = "Toggle key visibility",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            TextButton(
                                onClick = { geminiTaskKeys.add("") },
                                modifier = Modifier.testTag("add_gemini_key_slot_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Add,
                                    contentDescription = "Add backup Gemini key",
                                    tint = TapMindSuccessGreen,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Add Key",
                                    color = TapMindSuccessGreen,
                                    fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }

                    Text(
                        text = "Dedicated routing for Task Mode WebSocket ONLY. Paste your Gemini API key (AQ.... or AIza...) or tap Preload Gemini Key.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    geminiTaskKeys.forEachIndexed { idx, keyVal ->
                        val isPrimary = idx == geminiSelectedKeyIdx.coerceIn(0, (geminiTaskKeys.size - 1).coerceAtLeast(0))
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isPrimary) TapMindSuccessGreen.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                width = if (isPrimary) 1.2.dp else 1.dp,
                                color = if (isPrimary) TapMindSuccessGreen.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = if (isPrimary) TapMindSuccessGreen.copy(alpha = 0.18f)
                                            else MaterialTheme.colorScheme.surfaceVariant
                                        ) {
                                            Text(
                                                text = if (isPrimary) "TASK #${idx + 1}" else "BACKUP #${idx + 1}",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = if (isPrimary) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                            )
                                        }
                                        if (keyVal.trim().startsWith("AQ.") || keyVal.trim().startsWith("AIza")) {
                                            Text(
                                                text = "Gemini Key ✓",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TapMindSuccessGreen
                                            )
                                        } else if (keyVal.trim().startsWith("gsk_")) {
                                            Text(
                                                text = "Put Groq key in Groq vault below",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.error
                                            )
                                        }
                                    }

                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (!isPrimary) {
                                            TextButton(
                                                onClick = { geminiSelectedKeyIdx = idx },
                                                modifier = Modifier.testTag("make_active_gemini_key_${idx}_button")
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Check,
                                                    contentDescription = "Set Active Gemini Key",
                                                    tint = TapMindSuccessGreen,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                                Spacer(modifier = Modifier.width(3.dp))
                                                Text(
                                                    text = "Use Primary",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = TapMindSuccessGreen
                                                )
                                            }
                                        }
                                        if (geminiTaskKeys.size > 1) {
                                            IconButton(
                                                onClick = {
                                                    geminiTaskKeys.removeAt(idx)
                                                    if (geminiSelectedKeyIdx >= geminiTaskKeys.size) {
                                                        geminiSelectedKeyIdx = (geminiTaskKeys.size - 1).coerceAtLeast(0)
                                                    } else if (idx < geminiSelectedKeyIdx) {
                                                        geminiSelectedKeyIdx = (geminiSelectedKeyIdx - 1).coerceAtLeast(0)
                                                    }
                                                },
                                                modifier = Modifier.testTag("delete_gemini_key_${idx}_button")
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Delete,
                                                    contentDescription = "Delete Gemini API Key",
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }
                                }

                                OutlinedTextField(
                                    value = keyVal,
                                    onValueChange = { geminiTaskKeys[idx] = it },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("gemini_task_api_key_input_$idx"),
                                    placeholder = { Text("Paste Gemini API Key (AQ.... / AIza...)") },
                                    singleLine = true,
                                    visualTransformation = if (showKeysPlaintext) {
                                        VisualTransformation.None
                                    } else {
                                        PasswordVisualTransformation()
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = TapMindSuccessGreen,
                                        unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                                    )
                                )
                            }
                        }
                    }

                    // Always-visible Preload Gemini Key button
                    OutlinedButton(
                        onClick = {
                            val restoredKey = onReloadPreloadedGeminiKey()
                            if (!restoredKey.isNullOrBlank()) {
                                val others = geminiTaskKeys
                                    .map { it.trim() }
                                    .filter { it.isNotBlank() && it != restoredKey }
                                geminiTaskKeys.clear()
                                geminiTaskKeys.add(restoredKey)
                                geminiTaskKeys.addAll(others)
                                geminiSelectedKeyIdx = 0
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TapMindSuccessGreen.copy(alpha = 0.75f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("reload_preloaded_gemini_key_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Key,
                            contentDescription = null,
                            tint = TapMindSuccessGreen,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.reload_preloaded_gemini_key),
                            color = TapMindSuccessGreen,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Dedicated Plan Mode Route Box (My Base URL Only • Synced Memory with Execute Mode)
            PlanModeProviderCard(
                isFetchingModels = isFetchingModels,
                showKeysPlaintext = showKeysPlaintext,
                onToggleShowKeys = { showKeysPlaintext = !showKeysPlaintext },
                planBaseUrl = planBaseUrlInput,
                onPlanBaseUrlChange = { planBaseUrlInput = it },
                planCustomApiKey = planCustomApiKeyInput,
                onPlanCustomApiKeyChange = { planCustomApiKeyInput = it },
                planCustomSelectedModelId = planCustomSelectedModelId,
                onSelectPlanCustomModelId = {
                    planCustomSelectedModelId = it
                    userPickedPlanCustomModel = true
                },
                availablePlanCustomModels = availablePlanCustomModels,
                onFetchPlanCustomModels = { onFetchPlanCustomModels(buildDraftConfig()) },
                onPreloadPlanBaseUrl = { planBaseUrlInput = AiProviderConfig.CUSTOM_BASE_URL }
            )

            // Floating Orb TTS Mode Toggle Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (isFloatingTtsModeEnabled) TapMindCyan.copy(alpha = 0.12f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                border = BorderStroke(
                    width = 1.2.dp,
                    color = if (isFloatingTtsModeEnabled) TapMindCyan.copy(alpha = 0.7f)
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleFloatingTtsMode(!isFloatingTtsModeEnabled) }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.RecordVoiceOver,
                        contentDescription = null,
                        tint = if (isFloatingTtsModeEnabled) TapMindCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Floating Orb TTS Mode",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (isFloatingTtsModeEnabled) {
                                "ON: फ्लोटिंग ऑर्ब का हर जवाब बोलकर सुनाया जाएगा।"
                            } else {
                                "OFF: फ्लोटिंग ऑर्ब केवल लिखकर दिखाएगा (कोई आवाज़ नहीं)।"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = isFloatingTtsModeEnabled,
                        onCheckedChange = onToggleFloatingTtsMode,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = TapMindCyan
                        ),
                        modifier = Modifier.testTag("floating_tts_mode_switch")
                    )
                }
            }

            // Demo Max Vision Streaming Toggle Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (isDemoMaxStreamingEnabled) TapMindWarningAmber.copy(alpha = 0.14f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                border = BorderStroke(
                    width = 1.2.dp,
                    color = if (isDemoMaxStreamingEnabled) TapMindWarningAmber.copy(alpha = 0.75f)
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleDemoMaxStreaming(!isDemoMaxStreamingEnabled) }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Bolt,
                        contentDescription = null,
                        tint = if (isDemoMaxStreamingEnabled) TapMindWarningAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.demo_max_streaming_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(
                                if (isDemoMaxStreamingEnabled) R.string.demo_max_streaming_on_desc
                                else R.string.demo_max_streaming_off_desc
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = isDemoMaxStreamingEnabled,
                        onCheckedChange = onToggleDemoMaxStreaming,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = TapMindWarningAmber
                        ),
                        modifier = Modifier.testTag("demo_max_streaming_switch")
                    )
                }
            }

            // Screen Marker & Highlighter Toggle Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (isScreenHighlighterEnabled) TapMindSuccessGreen.copy(alpha = 0.12f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                border = BorderStroke(
                    width = 1.2.dp,
                    color = if (isScreenHighlighterEnabled) TapMindSuccessGreen.copy(alpha = 0.7f)
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleScreenHighlighter(!isScreenHighlighterEnabled) }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Visibility,
                        contentDescription = null,
                        tint = if (isScreenHighlighterEnabled) TapMindSuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.screen_highlighter_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(
                                if (isScreenHighlighterEnabled) R.string.screen_highlighter_on_desc
                                else R.string.screen_highlighter_off_desc
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = isScreenHighlighterEnabled,
                        onCheckedChange = onToggleScreenHighlighter,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = TapMindSuccessGreen
                        ),
                        modifier = Modifier.testTag("screen_highlighter_switch")
                    )
                }
            }

            // Active Normal AI & Floating Orb Banner (Custom Base URL Only)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = TapMindCyan.copy(alpha = 0.12f),
                border = BorderStroke(1.5.dp, TapMindCyan.copy(alpha = 0.7f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Public,
                        contentDescription = null,
                        tint = TapMindCyan,
                        modifier = Modifier.size(26.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Normal AI & Floating Orb: My Base URL ⚡",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (selectedModelId.isNotBlank()) {
                                "Active Model: $selectedModelId"
                            } else {
                                "Active Model: Tap Fetch Live Models below"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = TapMindCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "All Normal Mode, Floating Orb & Smart Notes requests route ONLY to ${customBaseUrlInput.trim().ifBlank { AiProviderConfig.CUSTOM_BASE_URL }}.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = TapMindCyan.copy(alpha = 0.18f)
                    ) {
                        Text(
                            text = "URL",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = TapMindCyan,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_base_url_card")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Public,
                                contentDescription = null,
                                tint = TapMindCyan,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Normal AI Custom Base URL Endpoint",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { showKeysPlaintext = !showKeysPlaintext },
                                modifier = Modifier.testTag("toggle_normal_url_key_visibility_button")
                            ) {
                                Icon(
                                    imageVector = if (showKeysPlaintext) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = "Toggle key visibility",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            TextButton(
                                onClick = { customBaseUrlInput = AiProviderConfig.CUSTOM_BASE_URL },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("reset_custom_base_url_button")
                            ) {
                                Text(
                                    text = "Reset Default",
                                    color = TapMindCyan,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = customBaseUrlInput,
                        onValueChange = { customBaseUrlInput = it },
                        label = { Text("Base URL") },
                        placeholder = { Text(AiProviderConfig.CUSTOM_BASE_URL) },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TapMindCyan,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("custom_base_url_input")
                    )

                    OutlinedTextField(
                        value = customApiKeyInput,
                        onValueChange = { customApiKeyInput = it },
                        label = { Text("Optional Bearer API Key (Leave blank if keyless)") },
                        placeholder = { Text("Optional API key") },
                        singleLine = true,
                        visualTransformation = if (showKeysPlaintext) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TapMindCyan,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("custom_base_url_api_key_input")
                    )

                    OutlinedButton(
                        onClick = { onFetchModels(buildDraftConfig(), AiProviderMode.CUSTOM_BASE_URL) },
                        enabled = !isFetchingModels && customBaseUrlInput.isNotBlank(),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.75f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("fetch_custom_url_models_button")
                    ) {
                        if (isFetchingModels) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = TapMindCyan
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Fetching...", color = TapMindCyan)
                        } else {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null,
                                tint = TapMindCyan,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.fetch_models_action),
                                color = TapMindCyan,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Dynamic Live Model Picker Card (Custom Base URL Only)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("groq_model_picker_card")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Select Normal AI Model (${availableModels.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Selected model runs for Normal AI, Floating Orb & Smart Notes via your Base URL.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(
                            onClick = { showCustomModelBox = !showCustomModelBox },
                            modifier = Modifier.testTag("toggle_custom_model_button")
                        ) {
                            Text(
                                text = if (showCustomModelBox) "Hide Custom" else "+ Custom ID",
                                color = TapMindCyan,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    if (showCustomModelBox) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = customModelInput,
                                onValueChange = { customModelInput = it },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("custom_model_id_input"),
                                placeholder = { Text("Enter exact model ID") },
                                singleLine = true,
                                shape = RoundedCornerShape(10.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = TapMindCyan
                                )
                            )
                            Button(
                                onClick = {
                                    val clean = customModelInput.trim()
                                    if (clean.isNotBlank()) {
                                        updateSelectedModelId(clean)
                                        customModelInput = ""
                                        showCustomModelBox = false
                                    }
                                },
                                enabled = customModelInput.isNotBlank(),
                                colors = ButtonDefaults.buttonColors(containerColor = TapMindCyan),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.testTag("apply_custom_model_button")
                            ) {
                                Text("Use", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    if (availableModels.size >= 5) {
                        OutlinedTextField(
                            value = modelSearchQuery,
                            onValueChange = { modelSearchQuery = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("model_search_input"),
                            placeholder = { Text("Search live fetched models...") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = "Search models",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(10.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = TapMindCyan,
                                unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                            )
                        )
                    }

                    // Live-fetched model selection list (ZERO hardcoded models)
                    if (filteredModels.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("empty_models_notice")
                        ) {
                            Text(
                                text = when {
                                    isFetchingModels -> "Fetching live available models..."
                                    availableModels.isEmpty() -> "Tap \"Fetch Live Models\" above to load models from your Base URL."
                                    else -> "No fetched models match \"$modelSearchQuery\"."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            filteredModels.forEach { modelId ->
                                key(modelId) {
                                    val isSelected = modelId.trim() == selectedModelId.trim()
                                    val isVision = modelId.contains("vision", ignoreCase = true) ||
                                        modelId.contains("vl", ignoreCase = true) ||
                                        modelId.contains("4o", ignoreCase = true) ||
                                        modelId.contains("gemini", ignoreCase = true) ||
                                        modelId.contains("claude-3", ignoreCase = true)
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (isSelected) TapMindCyan.copy(alpha = 0.14f)
                                        else MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(
                                            width = if (isSelected) 1.4.dp else 1.dp,
                                            color = if (isSelected) TapMindCyan else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { updateSelectedModelId(modelId) }
                                            .testTag("select_model_${modelId.replace('/', '_')}")
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            RadioButton(
                                                selected = isSelected,
                                                onClick = { updateSelectedModelId(modelId) },
                                                colors = RadioButtonDefaults.colors(selectedColor = TapMindCyan)
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = modelId,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                if (isVision) {
                                                    Text(
                                                        text = "👁️ Native Vision + Text + Tools",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = TapMindSuccessGreen
                                                    )
                                                }
                                            }
                                            if (isSelected) {
                                                Surface(
                                                    shape = RoundedCornerShape(999.dp),
                                                    color = TapMindSuccessGreen.copy(alpha = 0.18f)
                                                ) {
                                                    Text(
                                                        text = "SELECTED",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.Bold,
                                                        color = TapMindSuccessGreen,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                    }
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.LibraryMusic,
                            contentDescription = null,
                            tint = TapMindCyan,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.music_custom_source_title),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = stringResource(R.string.music_custom_source_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = customMusicUrlInput,
                        onValueChange = { customMusicUrlInput = it },
                        placeholder = { Text(stringResource(R.string.music_custom_source_hint)) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("custom_music_base_url_input")
                    )
                }
            }

            if (statusMessage.isNotBlank()) {
                val isError = statusMessage.startsWith("Could not", ignoreCase = true) ||
                    statusMessage.contains("failed", ignoreCase = true) ||
                    statusMessage.startsWith("⚠️")
                val statusAccentColor = if (isError) MaterialTheme.colorScheme.error else TapMindSuccessGreen
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = statusAccentColor.copy(alpha = 0.12f),
                    border = BorderStroke(
                        1.dp,
                        statusAccentColor.copy(alpha = 0.45f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = statusAccentColor,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            Button(
                onClick = {
                    onUpdateCustomMusicBaseUrl(customMusicUrlInput)
                    onSaveAndRunDirect(buildDraftConfig())
                    onDismiss()
                },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = TapMindCyan,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("save_provider_run_direct_button")
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.save_provider_run_direct),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}
