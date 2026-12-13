package dev.aiharness.feature.assistants

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

/** 助手编辑器。公开签名由 app 组装层依赖，不要改。 */
@Composable
fun AssistantEditorScreen(
    assistantId: String,
    onSaved: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AssistantEditorViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    AssistantEditorForm(
        state = state,
        onName = viewModel::updateName,
        onPrompt = viewModel::updatePrompt,
        onModel = viewModel::setDefaultModel,
        onThinkingLevel = viewModel::setThinkingLevel,
        onContextLimit = viewModel::updateContextLimit,
        onToggleTool = viewModel::toggleTool,
        onSave = { viewModel.save(onSaved) },
        modifier = modifier,
    )
}

@Composable
internal fun AssistantEditorForm(
    state: AssistantEditorUiState,
    onName: (String) -> Unit,
    onPrompt: (String) -> Unit,
    onModel: (String?) -> Unit,
    onThinkingLevel: (ThinkingLevel) -> Unit,
    onContextLimit: (String) -> Unit,
    onToggleTool: (String) -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showModels by rememberSaveable { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val colors = AppTheme.extendedColors

    Column(modifier.fillMaxSize().background(colors.groupedBackground).imePadding()) {
        GroupedList(Modifier.weight(1f).testTag("assistant-editor-form")) {
            item {
                Text(
                    stringResource(if (state.id == null) R.string.assistant_new_title else R.string.assistant_edit_title),
                    Modifier.semantics { heading() },
                    style = AppType.Title2,
                    color = colors.label,
                )
            }
            item {
                IdentitySection(state, onName, onPrompt)
            }
            item {
                ModelAndThinkingSection(state, onThinkingLevel, onContextLimit) {
                    focusManager.clearFocus()
                    keyboard?.hide()
                    showModels = true
                }
            }
            item {
                GroupedSection(header = stringResource(R.string.assistant_tools)) {
                    ASSISTANT_TOOLS.forEach { tool ->
                        row { GroupedSwitchRow(tool, tool in state.toolSet, { onToggleTool(tool) }) }
                    }
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().background(colors.groupedCell).padding(Tokens.spaceLg),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            horizontalAlignment = Alignment.End,
        ) {
            state.error?.let {
                Text(
                    assistantErrorText(it),
                    Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    style = AppType.Subhead,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            AppButton(
                text = stringResource(CoreR.string.common_save),
                onClick = onSave,
                style = AppButtonStyle.Filled,
                enabled = !state.saving,
                tag = "assistant-save",
            )
        }
    }

    if (showModels) {
        DefaultModelSheet(
            models = state.models,
            selectedId = state.defaultModelRef,
            onSelect = {
                onModel(it)
                showModels = false
            },
            onDismiss = { showModels = false },
        )
    }
}

@Composable
private fun IdentitySection(state: AssistantEditorUiState, onName: (String) -> Unit, onPrompt: (String) -> Unit) {
    GroupedSection(header = stringResource(R.string.assistant_identity_section)) {
        row {
            Column(
                Modifier.padding(Tokens.spaceLg),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
            ) {
                AppTextField(
                    value = state.name,
                    onValueChange = onName,
                    label = { Text(stringResource(R.string.assistant_name)) },
                    singleLine = true,
                    isError = state.error == AssistantError.NAME_REQUIRED,
                    modifier = Modifier.fillMaxWidth().testTag("assistant-name"),
                )
                AppTextField(
                    value = state.systemPrompt,
                    onValueChange = onPrompt,
                    label = { Text(stringResource(R.string.assistant_prompt)) },
                    supportingText = { Text(stringResource(R.string.assistant_tokens, state.estimatedTokens)) },
                    minLines = 6,
                    maxLines = 8,
                    isError = state.error == AssistantError.PROMPT_REQUIRED,
                    modifier = Modifier.fillMaxWidth().testTag("assistant-prompt"),
                )
            }
        }
    }
}

@Composable
private fun ModelAndThinkingSection(
    state: AssistantEditorUiState,
    onThinkingLevel: (ThinkingLevel) -> Unit,
    onContextLimit: (String) -> Unit,
    onOpenModels: () -> Unit,
) {
    GroupedSection(header = stringResource(R.string.assistant_model_section)) {
        row {
            val selectedName = state.models.firstOrNull { it.id == state.defaultModelRef }?.displayName
            NavRow(
                title = stringResource(R.string.assistant_default_model),
                subtitle = selectedName ?: stringResource(
                    if (state.defaultModelRef == null) R.string.assistant_none else R.string.assistant_model_unavailable,
                ),
                tag = "assistant-model-picker",
                onClick = onOpenModels,
            )
        }
        row {
            Column(
                Modifier.padding(Tokens.spaceLg),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            ) {
                Text(stringResource(R.string.assistant_thinking), style = AppType.Headline, color = AppTheme.extendedColors.label)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
                    ThinkingLevel.entries.forEach { level ->
                        FilterChip(
                            selected = state.thinkingLevel == level,
                            onClick = { onThinkingLevel(level) },
                            label = { Text(thinkingLevelLabel(level)) },
                        )
                    }
                }
                AppTextField(
                    value = state.contextLimit,
                    onValueChange = onContextLimit,
                    label = { Text(stringResource(R.string.assistant_context)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = state.error == AssistantError.CONTEXT_INVALID,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun DefaultModelSheet(
    models: List<ModelEntity>,
    selectedId: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    AppSheet(onDismissRequest = onDismiss, title = stringResource(R.string.assistant_default_model_title)) {
        LazyColumn(Modifier.weight(1f, fill = false).selectableGroup().testTag("assistant-model-options")) {
            item(key = "none") {
                ModelOption(stringResource(R.string.assistant_none), selectedId == null) { onSelect(null) }
            }
            items(models, key = { "model:${it.id}" }) { model ->
                ModelOption(model.displayName, model.id == selectedId) { onSelect(model.id) }
            }
        }
        AppButton(
            text = stringResource(CoreR.string.common_cancel),
            onClick = onDismiss,
            style = AppButtonStyle.Plain,
            modifier = Modifier.align(Alignment.End),
        )
    }
}

@Composable
private fun ModelOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = Tokens.minTouchTarget)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = Tokens.spaceSm, vertical = Tokens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, style = AppType.Body, color = AppTheme.extendedColors.label)
    }
}
