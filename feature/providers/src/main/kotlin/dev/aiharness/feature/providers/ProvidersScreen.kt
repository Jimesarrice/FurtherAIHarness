package dev.aiharness.feature.providers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Box
import dev.aiharness.core.data.settings.ProviderPreferences
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppCard
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.engine.cloud.DeepSeekSupport
import dev.aiharness.engine.cloud.ProviderPreset
import dev.aiharness.engine.cloud.ProviderPresets

/**
 * 供应商管理入口（R4/R5）。公开签名由 app 组装层依赖，不要改。
 */
@Composable
fun ProvidersScreen(
    onOpenModels: (providerId: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ProvidersViewModel = hiltViewModel(),
) {
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val editor by viewModel.editor.collectAsStateWithLifecycle()
    val banner by viewModel.banner.collectAsStateWithLifecycle()
    var pendingDelete by remember { mutableStateOf<ProviderRow?>(null) }

    val preferences by viewModel.preferences.collectAsStateWithLifecycle(ProviderPreferences())
    val list = rememberLazyListState()
    val reorder = rememberProviderReorder(list)
    val ids = rows.map { it.provider.id }
    val byId = rows.associateBy { it.provider.id }
    GroupedList(modifier, state = list) {
        banner?.let { error -> item { ProviderFormFeedback(error) } }
        item {
            // 页面标题由 app 顶栏统一提供。
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppButton(stringResource(R.string.providers_add), viewModel::startAdd, AppButtonStyle.Filled)
            }
        }
        if (rows.isEmpty()) {
            item { GroupedSection(footer = stringResource(R.string.providers_empty)) {} }
        }
        items(reorder.displayed(ids), key = { it }) { id ->
            val row = byId.getValue(id)
            Box(Modifier.reorderItem(id, reorder)) {
                ProviderSection(
                    providerRow = row,
                    onManageModels = { onOpenModels(id) },
                    onEdit = { viewModel.startEdit(row) },
                    onDelete = { pendingDelete = row },
                    onRefresh = viewModel::refreshDeepSeek,
                    isDefault = preferences.defaultProviderId == id,
                    onDefault = { viewModel.setDefaultProvider(id) },
                    dragHandle = { ReorderHandle(id, ids, reorder, viewModel::reorder) },
                )
            }
        }
    }

    editor?.let { state ->
        if (state.choosingPreset) ProviderPresetDialog(viewModel::selectPreset, viewModel::dismissEditor)
        else ProviderEditorDialog(
            state = state,
            onDismiss = viewModel::dismissEditor,
            onChoosePreset = viewModel::choosePreset,
            onAdvanced = viewModel::toggleAdvanced,
            onName = viewModel::updateName,
            onType = viewModel::updateApiType,
            onBaseUrl = viewModel::updateBaseUrl,
            onApiKey = viewModel::updateApiKey,
            onDiscover = viewModel::discover,
            onToggleModel = viewModel::toggleModel,
            onSetAllModelsSelected = viewModel::setAllDiscoveredModelsSelected,
            onManualInput = viewModel::updateManualInput,
            onSave = viewModel::save,
            onToggleGeneration = viewModel::toggleGeneration,
            onGeneration = viewModel::updateGeneration,
        )
    }

    pendingDelete?.let { row ->
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.providers_delete_title)) },
            text = { Text(stringResource(R.string.providers_delete_message, row.provider.name)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(row)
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
private fun ProviderSection(
    providerRow: ProviderRow,
    onManageModels: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onRefresh: () -> Unit,
    isDefault: Boolean,
    onDefault: () -> Unit,
    dragHandle: @Composable () -> Unit,
) {
    val provider = providerRow.provider
    GroupedSection {
        row {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceMd),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(provider.name, Modifier.weight(1f), style = AppType.Headline, color = AppTheme.extendedColors.label)
                    dragHandle()
                }
                TextButton(enabled = !isDefault, onClick = onDefault) {
                    Text(stringResource(if (isDefault) R.string.s7_default_provider else R.string.s7_set_default_provider))
                }
                ProviderDetail(providerTypeLabel(provider.apiType))
                ProviderDetail(provider.baseUrl)
                providerRow.balance?.let { ProviderDetail(stringResource(R.string.providers_balance, it.label)) }
            }
        }
        row {
            NavRow(
                title = stringResource(R.string.providers_manage_models),
                value = stringResource(R.string.providers_model_count, providerRow.modelCount),
                tag = "provider-models-${provider.id}",
                onClick = onManageModels,
            )
        }
        row {
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceSm)) {
                if (DeepSeekSupport.isDeepSeek(provider.baseUrl)) {
                    TextButton(onClick = onRefresh) { Text(stringResource(R.string.providers_refresh)) }
                }
                TextButton(onClick = onEdit) { Text(stringResource(R.string.providers_edit)) }
                TextButton(onClick = onDelete) {
                    Text(stringResource(R.string.providers_delete), color = AppTheme.extendedColors.destructive)
                }
            }
        }
    }
}

@Composable
private fun presetName(preset: ProviderPreset): String =
    if (LocalConfiguration.current.locales[0].language == "zh") preset.displayName else preset.englishName

@Composable
internal fun ProviderPresetDialog(onSelect: (String?) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.providers_choose)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            ) {
                Text(stringResource(R.string.providers_preset_intro), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { onSelect(null) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.providers_custom))
                }
                ProviderPresets.all.filterNot { it.id == "gemini" }.forEach { preset ->
                    AppCard(modifier = Modifier.fillMaxWidth().clickable { onSelect(preset.id) }) {
                        Column(Modifier.padding(Tokens.spaceMd)) {
                            Text(presetName(preset), style = MaterialTheme.typography.titleMedium)
                            Text(java.net.URI(preset.baseUrl).host, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(CoreR.string.common_cancel)) } },
    )
}

@Composable
internal fun ProviderEditorDialog(
    state: ProviderEditorState,
    onDismiss: () -> Unit,
    onChoosePreset: () -> Unit,
    onAdvanced: () -> Unit,
    onName: (String) -> Unit,
    onType: (String) -> Unit,
    onBaseUrl: (String) -> Unit,
    onApiKey: (String) -> Unit,
    onDiscover: () -> Unit,
    onToggleModel: (String) -> Unit,
    onSetAllModelsSelected: (Boolean) -> Unit,
    onManualInput: (String) -> Unit,
    onSave: () -> Unit,
    onToggleGeneration: () -> Unit = {},
    onGeneration: (GenerationField, String) -> Unit = { _, _ -> },
) {
    val uri = LocalUriHandler.current
    val preset = ProviderPresets.byId(state.presetId)
    val advanced = state.advanced || preset == null
    val busy = state.saving || state.discovering
    ProviderFormSheet(
        title = preset?.let { presetName(it) }
            ?: stringResource(if (state.isEditing) R.string.providers_edit_title else R.string.providers_custom),
        onDismiss = onDismiss,
        confirmLabel = stringResource(if (preset != null) R.string.providers_connect else CoreR.string.common_save),
        onConfirm = onSave,
        saving = state.saving,
        confirmEnabled = !busy,
    ) { hideKeyboard ->
        if (!state.isEditing) {
            TextButton(onClick = onChoosePreset, enabled = !state.saving) {
                Text(stringResource(R.string.providers_change_preset))
            }
        }
        if (preset != null) {
            Text(stringResource(R.string.providers_preset_ready), style = AppType.Body)
            ProviderDetail(preset.baseUrl)
        }
        if (advanced) {
            ProviderConnectionFields(state, onName, onType, onBaseUrl, enabled = !busy)
        }
        AppTextField(
            value = state.apiKey,
            onValueChange = onApiKey,
            enabled = !state.saving,
            label = { Text(stringResource(R.string.providers_api_key)) },
            supportingText = {
                if (state.existingKey && state.apiKey.isBlank()) {
                    Text(stringResource(if (state.addressChanged) R.string.provider_native_address_changed
                        else R.string.providers_api_key_keep))
                }
            },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (preset != null) {
            ProviderDetail(stringResource(R.string.providers_preset_models, state.selected.joinToString().ifBlank { "—" }))
            ProviderDetail(stringResource(when (preset.id) {
                "qianwen" -> R.string.providers_note_qianwen
                "ark" -> R.string.providers_note_ark
                "zhipu" -> R.string.providers_note_zhipu
                "huawei" -> R.string.providers_note_huawei
                else -> R.string.providers_note_standard
            }))
            FlowRow {
                TextButton(onClick = { runCatching { uri.openUri(preset.keyUrl) } }) {
                    Text(stringResource(R.string.providers_get_key))
                }
                TextButton(onClick = { runCatching { uri.openUri(preset.docsUrl) } }) {
                    Text(stringResource(R.string.providers_docs))
                }
            }
            TextButton(onClick = onAdvanced, enabled = !busy) {
                Text(stringResource(if (advanced) R.string.providers_advanced_hide else R.string.providers_advanced))
            }
        }
        ProviderGenerationSection(
            state = state, enabled = !busy, onToggle = onToggleGeneration, onChange = onGeneration,
        )
        if (advanced) {
            DiscoveryAction(state.discovering, enabled = !busy) {
                hideKeyboard()
                onDiscover()
            }
            state.discovery?.let { discovery ->
                DiscoverySummary(discovery)
                if (preset == null && discovery.models.isNotEmpty()) {
                    ModelSelectionActions(enabled = !busy, onSelect = onSetAllModelsSelected)
                }
                discovery.models.forEach { model ->
                    SelectionCheckboxRow(
                        label = model.id,
                        summary = model.contextWindow?.let { stringResource(R.string.providers_context_window, it) },
                        checked = model.id in state.selected,
                        enabled = !busy,
                        onToggle = { onToggleModel(model.id) },
                    )
                }
            }
            ManualModelsField(state.manualInput, onManualInput, enabled = !busy)
        }
        state.error?.let { ProviderFormFeedback(it) }
    }
}

/** Both sheet windows have their own focus and IME insets, separate from the host screen. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProviderFormSheet(
    title: String,
    onDismiss: () -> Unit,
    confirmLabel: String,
    onConfirm: () -> Unit,
    saving: Boolean,
    confirmEnabled: Boolean = true,
    content: @Composable ColumnScope.(hideKeyboard: () -> Unit) -> Unit,
) {
    var dismissIme by remember { mutableStateOf<(() -> Unit)?>(null) }
    AppSheet(
        onDismissRequest = onDismiss,
        title = title,
        confirmDismiss = {
            val hideIme = dismissIme
            if (hideIme != null) {
                hideIme()
                false
            } else !saving
        },
    ) {
        val keyboard = LocalSoftwareKeyboardController.current
        val focus = LocalFocusManager.current
        val hideKeyboard: () -> Unit = remember(keyboard, focus) {
            { keyboard?.hide(); focus.clearFocus() }
        }
        val imeVisible = WindowInsets.isImeVisible
        SideEffect { dismissIme = hideKeyboard.takeIf { imeVisible } }
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        ) {
            content(hideKeyboard)
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm, Alignment.End),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss, enabled = !saving) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
                if (saving) CircularProgressIndicator(Modifier.size(Tokens.iconMd))
                AppButton(
                    text = confirmLabel,
                    onClick = { hideKeyboard(); onConfirm() },
                    style = AppButtonStyle.Filled,
                    enabled = confirmEnabled && !saving,
                )
            }
        }
    }
}

@Composable
internal fun SelectionCheckboxRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    summary: String? = null,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = Tokens.minTouchTarget)
            .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(horizontal = Tokens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Column(Modifier.weight(1f).padding(vertical = Tokens.spaceSm)) {
            Text(label, style = AppType.Body)
            summary?.let { ProviderDetail(it) }
        }
    }
}

@Composable
internal fun ModelSelectionActions(enabled: Boolean, onSelect: (Boolean) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        TextButton(onClick = { onSelect(true) }, enabled = enabled) {
            Text(stringResource(R.string.providers_select_all))
        }
        TextButton(onClick = { onSelect(false) }, enabled = enabled) {
            Text(stringResource(R.string.providers_select_none))
        }
    }
}

@Composable
internal fun DiscoveryAction(discovering: Boolean, enabled: Boolean, onDiscover: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        TextButton(onClick = onDiscover, enabled = enabled) {
            Text(stringResource(R.string.providers_discover))
        }
        if (discovering) CircularProgressIndicator(Modifier.size(Tokens.iconMd))
    }
}

@Composable
internal fun DiscoverySummary(result: dev.aiharness.engine.cloud.DiscoveryResult) {
    Text(stringResource(R.string.providers_discovery_found, result.models.size), style = AppType.Headline)
    if (result.fromCatalog) ProviderDetail(stringResource(R.string.providers_discovery_from_catalog))
    if (result.manualFallback) ProviderDetail(stringResource(R.string.providers_discovery_manual_hint))
}

@Composable
internal fun ManualModelsField(value: String, onValueChange: (String) -> Unit, enabled: Boolean) {
    AppTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        label = { Text(stringResource(R.string.providers_manual_model)) },
        supportingText = { Text(stringResource(R.string.providers_manual_hint)) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun ProviderDetail(text: String) {
    Text(text, style = AppType.Footnote, color = AppTheme.extendedColors.secondaryLabel)
}

@Composable
internal fun ProviderFormFeedback(error: ProviderFormError) {
    Text(providerErrorText(error), style = AppType.Body, color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun providerErrorText(error: ProviderFormError): String = when (error) {
    ProviderFormError.NAME_REQUIRED -> stringResource(R.string.providers_error_name)
    ProviderFormError.BASE_URL_INVALID -> stringResource(R.string.providers_error_base_url)
    ProviderFormError.DISCOVERY_FAILED -> stringResource(R.string.providers_error_discovery)
    ProviderFormError.SAVE_FAILED -> stringResource(R.string.providers_error_save)
    ProviderFormError.API_KEY_REQUIRED -> stringResource(R.string.providers_error_key)
    ProviderFormError.MODEL_REQUIRED -> stringResource(R.string.providers_error_model)
    ProviderFormError.INVALID_NUMBER -> stringResource(R.string.providers_error_number)
    ProviderFormError.INVALID_GENERATION -> stringResource(R.string.provider_native_invalid_generation)
    ProviderFormError.LOAD_FAILED -> stringResource(R.string.provider_native_load_failed)
}
