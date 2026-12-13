package dev.aiharness.feature.providers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Box
import dev.aiharness.core.data.settings.ProviderPreferences
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.engine.ModelCapabilitiesJson
import dev.aiharness.core.engine.ThinkingForm
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.SwitchRow
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.engine.cloud.DeepSeekSupport

/** 某供应商的模型管理页（R4/R5）；签名由 app 组装层依赖。 */
@Composable
fun ModelsScreen(
    providerId: String,
    modifier: Modifier = Modifier,
    viewModel: ModelsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var pendingDelete by remember { mutableStateOf<ModelEntity?>(null) }
    val provider = state.provider

    val preferences by viewModel.preferences.collectAsStateWithLifecycle(ProviderPreferences())
    val list = rememberLazyListState()
    val reorder = rememberProviderReorder(list)
    val ids = state.models.map { it.id }
    val byId = state.models.associateBy { it.id }
    GroupedList(modifier, state = list) {
        state.banner?.let { error -> item { ProviderFormFeedback(error) } }
        item("provider") {
            GroupedSection {
                row {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceMd),
                        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
                    ) {
                        Text(provider?.name ?: providerId, style = AppType.Headline, color = AppTheme.extendedColors.label)
                        provider?.let { ProviderDetail(it.baseUrl) }
                    }
                }
                row {
                    AppButton(
                        text = stringResource(R.string.models_add),
                        onClick = viewModel::openAdd,
                        style = AppButtonStyle.Plain,
                        modifier = Modifier.padding(horizontal = Tokens.spaceSm),
                        enabled = provider != null,
                    )
                }
            }
        }
        if (provider != null && DeepSeekSupport.isDeepSeek(provider.baseUrl)) {
            item("deepseek-sync") { DeepSeekSyncSection(state, viewModel::refreshDeepSeek) }
        }
        if (state.models.isEmpty()) {
            item { GroupedSection(footer = stringResource(R.string.models_empty)) {} }
        }
        items(reorder.displayed(ids), key = { it }) { id ->
            val model = byId.getValue(id)
            Box(Modifier.reorderItem(id, reorder)) {
                ModelSection(
                    model = model,
                    onEnabled = { viewModel.toggleEnabled(model) },
                    onEdit = { viewModel.editCapability(model) },
                    onDelete = { pendingDelete = model },
                    isDefault = preferences.defaultModelId == id && model.enabled,
                    onDefault = { viewModel.setDefaultModel(model) },
                    dragHandle = { ReorderHandle(id, ids, reorder, viewModel::reorder) },
                )
            }
        }
    }

    if (state.addOpen) {
        AddModelsDialog(
            state = state.discovery,
            onDismiss = viewModel::closeAdd,
            onDiscover = viewModel::discover,
            onToggle = viewModel::toggleDiscovery,
            onSelectAll = viewModel::setAllDiscoveredModelsSelected,
            onManualInput = viewModel::updateManualInput,
            onAdd = viewModel::addSelected,
        )
    }

    state.capability?.let { cap ->
        CapabilityDialog(
            state = cap,
            onDismiss = viewModel::cancelCapability,
            onContext = viewModel::updateContextWindow,
            onMaxOutput = viewModel::updateMaxOutput,
            onVision = viewModel::setVision,
            onAudio = viewModel::setAudio,
            onFile = viewModel::setFile,
            onTools = viewModel::setTools,
            onForm = viewModel::setThinkingForm,
            onToggleLevel = viewModel::toggleLevel,
            onDefaultLevel = viewModel::setDefaultLevel,
            onSave = viewModel::saveCapability,
        )
    }

    pendingDelete?.let { model ->
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.models_delete_title)) },
            text = { Text(stringResource(R.string.models_delete_message, model.displayName)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteModel(model)
                    pendingDelete = null
                }) { Text(stringResource(R.string.providers_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun DeepSeekSyncSection(state: ModelsUiState, onSync: () -> Unit) {
    GroupedSection {
        row {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceMd),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
            ) {
                Text(stringResource(R.string.models_deepseek_sync), style = AppType.Headline)
                state.balance?.let { ProviderDetail(stringResource(R.string.models_balance, it.label)) }
                state.syncResult?.let {
                    ProviderDetail(stringResource(R.string.models_sync_done, it.remote, it.added, it.updated))
                }
                state.syncError?.let {
                    Text(stringResource(R.string.models_sync_failed, it), style = AppType.Body,
                        color = MaterialTheme.colorScheme.error)
                }
            }
        }
        row {
            AppButton(
                text = stringResource(if (state.syncing) R.string.models_syncing else R.string.models_sync),
                onClick = onSync,
                style = AppButtonStyle.Plain,
                modifier = Modifier.padding(horizontal = Tokens.spaceSm),
                enabled = !state.syncing,
            )
        }
    }
}

@Composable
private fun ModelSection(
    model: ModelEntity,
    onEnabled: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    isDefault: Boolean,
    onDefault: () -> Unit,
    dragHandle: @Composable () -> Unit,
) {
    val summary = remember(model.modelId, model.capabilitiesJson) {
        "${model.modelId}\n${ModelCapabilitiesJson.decode(model.capabilitiesJson).summary()}"
    }
    GroupedSection {
        row { SwitchRow(model.displayName, model.enabled, { onEnabled() }, summary = summary) }
        row {
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceSm)) {
                dragHandle()
                TextButton(enabled = model.enabled && !isDefault, onClick = onDefault) {
                    Text(stringResource(if (isDefault) R.string.s7_default_model else R.string.s7_set_default_model))
                }
                TextButton(onClick = onEdit) { Text(stringResource(R.string.models_edit_capabilities)) }
                TextButton(onClick = onDelete) {
                    Text(stringResource(R.string.providers_delete), color = AppTheme.extendedColors.destructive)
                }
            }
        }
    }
}

@Composable
internal fun AddModelsDialog(
    state: DiscoveryUiState,
    onDismiss: () -> Unit,
    onDiscover: () -> Unit,
    onToggle: (String) -> Unit,
    onSelectAll: (Boolean) -> Unit,
    onManualInput: (String) -> Unit,
    onAdd: () -> Unit,
) {
    // Filtering is presentation-only; a hidden candidate stays selected for submission.
    var filter by remember { mutableStateOf("") }
    ProviderFormSheet(
        title = stringResource(R.string.models_add_title),
        onDismiss = onDismiss,
        confirmLabel = stringResource(R.string.models_add),
        onConfirm = onAdd,
        saving = state.saving,
    ) { hideKeyboard ->
        DiscoveryAction(state.discovering, enabled = !state.discovering && !state.saving) {
            hideKeyboard()
            onDiscover()
        }
        state.error?.let { ProviderFormFeedback(it) }
        ManualModelsField(state.manualInput, onManualInput, enabled = !state.saving)
        state.result?.let { result ->
            DiscoverySummary(result)
            if (result.models.isNotEmpty()) {
                ProviderDetail(stringResource(R.string.models_selected, state.selected.size))
                ModelSelectionActions(enabled = !state.discovering && !state.saving, onSelect = onSelectAll)
                AppTextField(
                    value = filter,
                    onValueChange = { filter = it },
                    enabled = !state.saving,
                    label = { Text(stringResource(R.string.models_filter)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                val visible = remember(result.models, filter) {
                    val query = filter.trim()
                    result.models.filter { it.id.contains(query, ignoreCase = true) ||
                        it.displayName?.contains(query, ignoreCase = true) == true }
                }
                if (visible.isEmpty()) ProviderDetail(stringResource(R.string.models_filter_empty))
                visible.forEach { model ->
                    SelectionCheckboxRow(
                        label = model.id,
                        summary = model.displayName?.takeUnless { it == model.id },
                        checked = model.id in state.selected,
                        enabled = !state.saving,
                        onToggle = { onToggle(model.id) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun CapabilityDialog(
    state: CapabilityEditorState,
    onDismiss: () -> Unit,
    onContext: (String) -> Unit,
    onMaxOutput: (String) -> Unit,
    onVision: (Boolean) -> Unit,
    onAudio: (Boolean) -> Unit,
    onFile: (Boolean) -> Unit,
    onTools: (Boolean) -> Unit,
    onForm: (ThinkingForm) -> Unit,
    onToggleLevel: (ThinkingLevel) -> Unit,
    onDefaultLevel: (ThinkingLevel) -> Unit,
    onSave: () -> Unit,
) {
    val editable = !state.saving
    ProviderFormSheet(
        title = stringResource(R.string.models_capabilities_title, state.displayName),
        onDismiss = onDismiss,
        confirmLabel = stringResource(CoreR.string.common_save),
        onConfirm = onSave,
        saving = state.saving,
    ) {
        state.error?.let { ProviderFormFeedback(it) }
        AppTextField(
            value = state.contextWindow,
            onValueChange = onContext,
            enabled = editable,
            label = { Text(stringResource(R.string.models_context_window)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        AppTextField(
            value = state.maxOutput,
            onValueChange = onMaxOutput,
            enabled = editable,
            label = { Text(stringResource(R.string.models_max_output)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        GroupedSection {
            row { SwitchRow(stringResource(R.string.models_vision), state.vision, onVision, enabled = editable) }
            row { SwitchRow(stringResource(R.string.models_audio), state.audioIn, onAudio, enabled = editable) }
            row { SwitchRow(stringResource(R.string.models_file), state.fileIn, onFile, enabled = editable) }
            row { SwitchRow(stringResource(R.string.models_tools), state.tools, onTools, enabled = editable) }
        }
        Text(stringResource(R.string.models_thinking_form), style = AppType.Headline)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
            ThinkingForm.entries.forEach { form ->
                FilterChip(
                    selected = state.form == form,
                    onClick = { onForm(form) },
                    enabled = editable,
                    label = { Text(form.name.lowercase()) },
                )
            }
        }
        Text(stringResource(R.string.models_thinking_levels), style = AppType.Headline)
        ThinkingLevel.entries.forEach { level ->
            SelectionCheckboxRow(
                label = thinkingLevelLabel(level),
                checked = level in state.levels,
                enabled = editable,
                onToggle = { onToggleLevel(level) },
            )
        }
        Text(stringResource(R.string.models_default_level), style = AppType.Headline)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
            ThinkingLevel.entries.forEach { level ->
                FilterChip(
                    selected = state.defaultLevel == level,
                    onClick = { onDefaultLevel(level) },
                    enabled = editable,
                    label = { Text(thinkingLevelLabel(level)) },
                )
            }
        }
    }
}

@Composable
private fun thinkingLevelLabel(level: ThinkingLevel): String = stringResource(
    when (level) {
        ThinkingLevel.DEFAULT -> CoreR.string.settings_thinking_default
        ThinkingLevel.OFF -> CoreR.string.settings_thinking_off
        ThinkingLevel.LOW -> CoreR.string.settings_thinking_low
        ThinkingLevel.MEDIUM -> CoreR.string.settings_thinking_medium
        ThinkingLevel.HIGH -> CoreR.string.settings_thinking_high
        ThinkingLevel.VERY_HIGH -> CoreR.string.settings_thinking_xhigh
        ThinkingLevel.MAX -> CoreR.string.settings_thinking_max
    }
)
