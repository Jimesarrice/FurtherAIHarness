package dev.aiharness.feature.providers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import dev.aiharness.core.data.repo.ProviderRepository as Providers
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

@Composable
internal fun providerTypeLabel(apiType: String): String = stringResource(when (apiType) {
    Providers.API_OPENAI_CHAT_COMPLETIONS -> R.string.provider_native_chat_completions
    Providers.API_OPENAI_RESPONSES -> R.string.provider_native_responses
    Providers.API_ANTHROPIC -> R.string.provider_native_anthropic
    Providers.API_GEMINI -> R.string.provider_native_gemini
    else -> R.string.provider_native_auto
})

@Composable
internal fun ProviderConnectionFields(
    state: ProviderEditorState,
    onName: (String) -> Unit,
    onType: (String) -> Unit,
    onBaseUrl: (String) -> Unit,
    enabled: Boolean,
) {
    var choosingProtocol by remember { mutableStateOf(false) }
    GroupedSection {
        row {
            AppTextField(
                value = state.name, onValueChange = onName, enabled = enabled,
                label = { Text(stringResource(R.string.providers_name)) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(Tokens.spaceSm),
            )
        }
        row {
            Box(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = Tokens.minTouchTarget)
                        .clickable(enabled = enabled, role = Role.Button) { choosingProtocol = true }
                        .padding(horizontal = Tokens.spaceMd, vertical = Tokens.spaceSm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
                        Text(stringResource(R.string.provider_native_protocol), style = AppType.Footnote,
                            color = AppTheme.extendedColors.secondaryLabel)
                        Text(providerTypeLabel(state.apiType), style = AppType.Body)
                    }
                    Icon(AppIcons.ChevronDown, contentDescription = null, modifier = Modifier.size(Tokens.iconSm),
                        tint = AppTheme.extendedColors.secondaryLabel)
                }
                DropdownMenu(expanded = choosingProtocol && enabled, onDismissRequest = { choosingProtocol = false }) {
                    Providers.API_TYPES.forEach { apiType ->
                        DropdownMenuItem(
                            text = { Text(providerTypeLabel(apiType), style = AppType.Callout) },
                            onClick = { choosingProtocol = false; onType(apiType) },
                        )
                    }
                }
            }
        }
        row {
            Column(Modifier.padding(Tokens.spaceSm)) {
                AppTextField(
                    value = state.baseUrl, onValueChange = onBaseUrl, enabled = enabled,
                    label = { Text(stringResource(R.string.providers_base_url)) },
                    placeholder = { Text(suggestedBaseUrl(state.apiType)) },
                    supportingText = {
                        val hint = if (state.apiType == Providers.API_GEMINI) R.string.provider_native_gemini_base_hint
                            else R.string.provider_native_base_hint
                        Text(stringResource(hint), style = AppType.Footnote)
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                if (state.requestBaseUrl != state.baseUrl.trim()) ProviderDetail(state.requestBaseUrl)
                val suggested = suggestedBaseUrl(state.apiType)
                if (state.requestBaseUrl != suggested && (state.baseUrl.isBlank() ||
                        state.isEditing && state.savedApiType != state.apiType)
                ) {
                    TextButton(onClick = { onBaseUrl(suggested) }, enabled = enabled) {
                        Text(stringResource(R.string.provider_native_use_address))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ProviderGenerationSection(
    state: ProviderEditorState,
    enabled: Boolean,
    onToggle: () -> Unit,
    onChange: (GenerationField, String) -> Unit,
) {
    val usage = when (state.apiType) {
        Providers.API_ANTHROPIC -> R.string.provider_native_sampling_anthropic
        else -> R.string.provider_native_sampling_optional
    }
    GroupedSection(footer = if (state.generationExpanded) stringResource(usage) else null) {
        row {
            val title = if (state.generationExpanded) R.string.provider_native_generation_hide
                else R.string.provider_native_generation
            TextButton(onClick = onToggle, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(title), style = AppType.Callout)
            }
        }
        if (state.generationExpanded) generationFields(state.apiType).forEach { field ->
            row {
                val value = state.generation[field].orEmpty()
                val range = field.rangeFor(state.apiType, state.requestBaseUrl)
                val valid = field.isValid(value, range)
                AppTextField(
                    value = value, onValueChange = { onChange(field, it) }, enabled = enabled,
                    label = { Text(generationFieldLabel(field)) },
                    supportingText = if (valid) null else {
                        { Text(stringResource(R.string.provider_native_range, range.first.toString(), range.last.toString())) }
                    },
                    isError = !valid,
                    keyboardOptions = KeyboardOptions(keyboardType = when (field) {
                        GenerationField.SEED, GenerationField.PRESENCE_PENALTY, GenerationField.FREQUENCY_PENALTY -> KeyboardType.Text
                        else -> if (field.integer) KeyboardType.Number else KeyboardType.Decimal
                    }),
                    singleLine = true, modifier = Modifier.fillMaxWidth().padding(Tokens.spaceSm),
                )
            }
        }
    }
}

@Composable
private fun generationFieldLabel(field: GenerationField): String = stringResource(when (field) {
    GenerationField.TEMPERATURE -> R.string.provider_native_temperature
    GenerationField.TOP_P -> R.string.provider_native_top_p
    GenerationField.TOP_K -> R.string.provider_native_top_k
    GenerationField.MAX_OUTPUT_TOKENS -> R.string.provider_native_max_output
    GenerationField.PRESENCE_PENALTY -> R.string.provider_native_presence_penalty
    GenerationField.FREQUENCY_PENALTY -> R.string.provider_native_frequency_penalty
    GenerationField.SEED -> R.string.provider_native_seed
})
