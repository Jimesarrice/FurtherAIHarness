package dev.aiharness.feature.assistants

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.data.db.AssistantEntity
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppDialog
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.flow.map
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 助手列表。公开签名由 app 组装层依赖，不要改。 */
@Composable
fun AssistantsScreen(
    onOpenAssistant: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AssistantsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingExport by remember { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val payload = pendingExport
        pendingExport = null
        if (uri == null || payload == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(payload) }
                        ?: error("无法打开导出文件")
                }.isSuccess
            }
            if (ok) viewModel.onExported() else viewModel.onExportFailed()
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
            }
            if (text == null) viewModel.onImportFailed() else viewModel.importJson(text)
        }
    }
    val defaultAssistantIds = remember(context.applicationContext) {
        SettingsStore.create(context).settings.map { it.defaultAssistantId }
    }
    val defaultAssistantId by defaultAssistantIds.collectAsStateWithLifecycle(initialValue = null)
    AssistantsList(
        state = state,
        defaultAssistantId = defaultAssistantId,
        onOpenAssistant = onOpenAssistant,
        onImport = { importLauncher.launch(arrayOf("application/json", "text/plain")) },
        onExport = {
            val payload = viewModel.exportJson()
            if (payload != null) {
                pendingExport = payload
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
                exportLauncher.launch("assistants-$stamp.json")
            }
        },
        onDelete = viewModel::delete,
        modifier = modifier,
    )
}

@Composable
internal fun AssistantsList(
    state: AssistantsUiState,
    defaultAssistantId: String?,
    onOpenAssistant: (String) -> Unit,
    onImport: () -> Unit,
    onExport: () -> Unit,
    onDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var pendingDelete by remember { mutableStateOf<AssistantEntity?>(null) }
    val primary = defaultAssistantForList(state.assistants, defaultAssistantId)
    val others = state.assistants.filterNot { it.id == primary?.id }
    val colors = AppTheme.extendedColors
    GroupedList(modifier) {
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                AppButton(stringResource(R.string.assistants_new), { onOpenAssistant("new") }, AppButtonStyle.Filled)
                AppButton(stringResource(R.string.assistants_import), onImport, AppButtonStyle.Plain)
                AppButton(stringResource(R.string.assistants_export), onExport, AppButtonStyle.Plain)
            }
        }
        state.error?.let { error ->
            item {
                Text(
                    assistantErrorText(error),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = AppType.Subhead,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        state.transfer?.let { transfer ->
            item {
                Text(
                    assistantTransferText(transfer, state.imported, state.skipped),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = AppType.Subhead,
                    color = if (transfer == AssistantTransfer.IMPORT_FAILED || transfer == AssistantTransfer.EXPORT_FAILED) {
                        MaterialTheme.colorScheme.error
                    } else colors.secondaryLabel,
                )
            }
        }
        if (primary != null) {
            item {
                GroupedSection(header = stringResource(CoreR.string.settings_default_assistant)) {
                    row { AssistantRow(primary, { onOpenAssistant(primary.id) }, { pendingDelete = primary }) }
                }
            }
        } else if (state.assistants.isEmpty()) {
            item {
                Text(stringResource(R.string.assistants_empty), style = AppType.Body, color = colors.secondaryLabel)
            }
        }
        if (others.isNotEmpty()) {
            item {
                GroupedSection(header = stringResource(R.string.assistants_other_section)) {
                    others.forEach { assistant ->
                        row { AssistantRow(assistant, { onOpenAssistant(assistant.id) }, { pendingDelete = assistant }) }
                    }
                }
            }
        }
    }

    pendingDelete?.let { assistant ->
        AppDialog(
            title = stringResource(R.string.assistants_delete_title),
            text = stringResource(R.string.assistants_delete_message, assistant.name),
            confirmLabel = stringResource(R.string.assistants_delete),
            confirmStyle = AppButtonStyle.Destructive,
            confirm = {
                onDelete(assistant.id)
                pendingDelete = null
            },
            dismiss = { pendingDelete = null },
        )
    }
}

/** 展示设置中的默认助手；未设置或已删除时标记仍存在的内置通用助手。 */
private fun defaultAssistantForList(assistants: List<AssistantEntity>, preferredId: String?): AssistantEntity? =
    assistants.firstOrNull { it.id == preferredId }
        ?: assistants.firstOrNull { it.presetId == "preset-general" || it.id == "preset-general" }

@Composable
private fun AssistantRow(assistant: AssistantEntity, onOpen: () -> Unit, onDelete: () -> Unit) {
    val colors = AppTheme.extendedColors
    val deleteLabel = stringResource(R.string.assistants_delete_label, assistant.name)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(
            Modifier.weight(1f).heightIn(min = Tokens.minTouchTarget)
                .clickable(role = Role.Button, onClick = onOpen).padding(Tokens.spaceLg),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
        ) {
            Text(assistant.name, style = AppType.Headline, color = colors.label)
            Text(
                text = "${thinkingLevelLabel(ThinkingLevel.fromWire(assistant.thinkingLevel))} · " +
                    stringResource(R.string.assistants_tool_count, parseToolCount(assistant.toolSetJson)),
                style = AppType.Footnote,
                color = colors.secondaryLabel,
            )
            Text(
                text = assistant.systemPrompt.take(140),
                style = AppType.Subhead,
                color = colors.secondaryLabel,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(
            onClick = onDelete,
            modifier = Modifier.heightIn(min = Tokens.minTouchTarget).padding(end = Tokens.spaceSm)
                .semantics { contentDescription = deleteLabel },
        ) {
            Text(stringResource(R.string.assistants_delete), style = AppType.Footnote, color = colors.destructive)
        }
    }
}

@Composable
internal fun assistantErrorText(error: AssistantError): String = stringResource(
    when (error) {
        AssistantError.NAME_REQUIRED -> R.string.assistants_error_name
        AssistantError.PROMPT_REQUIRED -> R.string.assistants_error_prompt
        AssistantError.CONTEXT_INVALID -> R.string.assistants_error_context
        AssistantError.LOAD_FAILED -> R.string.assistants_error_load
        AssistantError.SAVE_FAILED -> R.string.assistants_error_save
    }
)

@Composable
internal fun assistantTransferText(transfer: AssistantTransfer, imported: Int, skipped: Int): String =
    stringResource(
        when (transfer) {
            AssistantTransfer.EXPORT_EMPTY -> R.string.assistants_export_empty
            AssistantTransfer.EXPORTED -> R.string.assistants_exported
            AssistantTransfer.IMPORTED -> R.string.assistants_imported
            AssistantTransfer.IMPORT_PARTIAL -> R.string.assistants_import_partial
            AssistantTransfer.IMPORT_FAILED -> R.string.assistants_import_failed
            AssistantTransfer.EXPORT_FAILED -> R.string.assistants_export_failed
        },
        imported,
        skipped,
    )

@Composable
internal fun thinkingLevelLabel(level: ThinkingLevel): String = stringResource(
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

internal fun parseToolCount(json: String): Int =
    Regex("\"([a-z_]+)\"").findAll(json).count()
