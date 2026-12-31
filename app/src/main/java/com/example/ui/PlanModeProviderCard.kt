package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import com.example.ui.theme.TapMindCyan
import com.example.ui.theme.TapMindSuccessGreen

@Composable
fun PlanModeProviderCard(
    isFetchingModels: Boolean,
    showKeysPlaintext: Boolean,
    onToggleShowKeys: () -> Unit,
    planBaseUrl: String = AiProviderConfig.CUSTOM_BASE_URL,
    onPlanBaseUrlChange: (String) -> Unit = {},
    planCustomApiKey: String = "",
    onPlanCustomApiKeyChange: (String) -> Unit = {},
    planCustomSelectedModelId: String = "",
    onSelectPlanCustomModelId: (String) -> Unit = {},
    availablePlanCustomModels: List<String> = emptyList(),
    onFetchPlanCustomModels: () -> Unit = {},
    onPreloadPlanBaseUrl: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var showCustomUrlModelBox by remember { mutableStateOf(false) }
    var customUrlModelInput by remember { mutableStateOf(planCustomSelectedModelId) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = TapMindCyan.copy(alpha = 0.08f),
        border = BorderStroke(1.4.dp, TapMindCyan.copy(alpha = 0.65f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("gemini_plan_vault_card")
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
                        text = stringResource(R.string.plan_mode_base_url_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val modelDisplay = planCustomSelectedModelId.trim().takeIf { it.isNotBlank() }
                        ?.let { AiProviderConfig.shortModelDisplayName(it) }
                        ?: "Auto (Live Models)"
                    Text(
                        text = "Model: $modelDisplay • My Base URL Only • Synced Memory",
                        style = MaterialTheme.typography.labelSmall,
                        color = TapMindCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onToggleShowKeys,
                    modifier = Modifier.testTag("toggle_plan_url_key_visibility_button")
                ) {
                    Icon(
                        imageVector = if (showKeysPlaintext) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = "Toggle Plan Mode Base URL key visibility",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Text(
                text = stringResource(R.string.plan_mode_base_url_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedTextField(
                value = planBaseUrl,
                onValueChange = onPlanBaseUrlChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("plan_custom_base_url_input"),
                label = { Text("Base URL (OpenAI-compatible)") },
                placeholder = { Text(AiProviderConfig.CUSTOM_BASE_URL) },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = TapMindCyan,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                )
            )

            OutlinedTextField(
                value = planCustomApiKey,
                onValueChange = onPlanCustomApiKeyChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("plan_custom_api_key_input"),
                label = { Text("API Key (Optional)") },
                placeholder = { Text("Leave blank if endpoint is keyless") },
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
                )
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onPreloadPlanBaseUrl,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, TapMindCyan.copy(alpha = 0.75f)),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("preload_plan_base_url_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Link,
                        contentDescription = "Preload default Plan Mode Base URL",
                        tint = TapMindCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.preload_url_action),
                        color = TapMindCyan,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = onFetchPlanCustomModels,
                    enabled = !isFetchingModels && planBaseUrl.trim().isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, TapMindSuccessGreen.copy(alpha = 0.75f)),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("fetch_plan_custom_models_button")
                ) {
                    if (isFetchingModels) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = TapMindSuccessGreen
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Fetching...",
                            color = TapMindSuccessGreen,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Fetch live models from Plan Mode Base URL",
                            tint = TapMindSuccessGreen,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.fetch_models_action),
                            color = TapMindSuccessGreen,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (availablePlanCustomModels.isNotEmpty()) {
                Text(
                    text = "Base URL Live Models (${availablePlanCustomModels.size}):",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    availablePlanCustomModels.take(8).forEachIndexed { idx, modelId ->
                        val isSelected = modelId.equals(planCustomSelectedModelId.trim(), ignoreCase = true) ||
                            (planCustomSelectedModelId.isBlank() && idx == 0)
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) TapMindCyan.copy(alpha = 0.14f)
                            else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                width = if (isSelected) 1.2.dp else 1.dp,
                                color = if (isSelected) TapMindCyan else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable {
                                    onSelectPlanCustomModelId(modelId)
                                    customUrlModelInput = modelId
                                }
                                .testTag("plan_custom_model_option_$idx")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    RadioButton(
                                        selected = isSelected,
                                        onClick = {
                                            onSelectPlanCustomModelId(modelId)
                                            customUrlModelInput = modelId
                                        },
                                        colors = RadioButtonDefaults.colors(selectedColor = TapMindCyan)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = modelId,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (idx == 0) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = TapMindSuccessGreen.copy(alpha = 0.16f)
                                    ) {
                                        Text(
                                            text = "DEFAULT",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = TapMindSuccessGreen,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = { showCustomUrlModelBox = !showCustomUrlModelBox },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("toggle_plan_url_custom_model_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = "Enter custom Plan Mode Base URL model ID",
                        tint = TapMindCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (showCustomUrlModelBox) "Hide Custom Model ID" else "Custom Model ID",
                        color = TapMindCyan,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (showCustomUrlModelBox) {
                OutlinedTextField(
                    value = customUrlModelInput,
                    onValueChange = {
                        customUrlModelInput = it
                        val cleanId = it.trim()
                        if (cleanId.isNotBlank()) {
                            onSelectPlanCustomModelId(cleanId)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("plan_url_custom_model_input"),
                    placeholder = { Text("Enter model ID from your endpoint") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TapMindCyan,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                    )
                )
            }
        }
    }
}
