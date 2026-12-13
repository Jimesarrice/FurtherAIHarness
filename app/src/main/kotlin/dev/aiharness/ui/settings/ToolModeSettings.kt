package dev.aiharness.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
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
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.aiharness.agent.McpConfigCodec
import dev.aiharness.agent.McpConfigValidation
import dev.aiharness.agent.McpServerConfig
import dev.aiharness.agent.McpToolInfo
import dev.aiharness.agent.PromptAssembler
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.core.engine.PromptMode
import dev.aiharness.core.engine.TodoToolNames
import dev.aiharness.core.session.TASK_LIST_TOOL_NAME
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.Qwen4MobiModel
import dev.aiharness.feature.chat.ChatToolModePolicy

internal enum class ToolCategory(@StringRes val label: Int, @androidx.annotation.ArrayRes val entries: Int) {
    BASICS(R.string.tool_modes_category_basics, R.array.tool_modes_catalog_basics),
    DOCUMENTS(R.string.tool_modes_category_documents, R.array.tool_modes_catalog_documents),
    FILES(R.string.tool_modes_category_files, R.array.tool_modes_catalog_files),
    MEETINGS(R.string.tool_modes_category_meetings, R.array.tool_modes_catalog_meetings),
    MEDIA(R.string.tool_modes_category_media, R.array.tool_modes_catalog_media),
    VIDEO(R.string.tool_modes_category_video, R.array.tool_modes_catalog_video),
    DEVICE(R.string.tool_modes_category_device, R.array.tool_modes_catalog_device),
    COMMUNICATIONS(R.string.tool_modes_category_communications, R.array.tool_modes_catalog_communications),
    TASKS(R.string.tool_modes_category_tasks, R.array.tool_modes_catalog_tasks),
    DEVELOPMENT(R.string.tool_modes_category_development, R.array.tool_modes_catalog_development),
    DEEPSEEK(R.string.tool_modes_category_deepseek, R.array.tool_modes_catalog_deepseek),
    MCP(R.string.tool_modes_category_mcp, R.array.tool_modes_catalog_mcp),
    OTHER(R.string.tool_modes_category_other, R.array.tool_modes_catalog_other),
}

private data class ToolOption(val id: String, val title: String, val purpose: String, val category: ToolCategory) {
    fun matches(query: String) = listOf(id, title, purpose).any { it.contains(query, ignoreCase = true) }
}

internal val configurableToolModes = listOf(PromptMode.STANDARD, PromptMode.MINIMAL, PromptMode.GEEK)

internal fun toolModeLabel(mode: PromptMode): Int = when (mode) {
    PromptMode.STANDARD -> R.string.tool_modes_standard
    PromptMode.MINIMAL -> R.string.tool_modes_minimal
    PromptMode.GEEK -> R.string.tool_modes_geek
    PromptMode.AUTO -> error("Auto follows model type")
}

internal fun toolModeAnchor(mode: PromptMode): String = "${mode.storageKey}-tools"

private fun ToolDefinition.isStandardCandidate(assistantTools: Set<String>): Boolean = when {
    ChatToolModePolicy.isAuthoring(name) -> false
    name in TodoToolNames.all -> hostTodo
    else -> ChatToolModePolicy.isDefaultBase(name) || name.startsWith("deepseek_") ||
        name == TASK_LIST_TOOL_NAME || name in Qwen4MobiModel.CHAT_TOOLS || name in assistantTools
}

@Composable
private fun toolOptions(
    mode: PromptMode,
    definitions: List<ToolDefinition>,
    assistantTools: Set<String>,
    servers: List<McpServerConfig>,
    discoveries: Map<String, List<McpToolInfo>>,
    legacyDisabled: Set<String>,
): List<ToolOption> {
    val localized = buildMap {
        ToolCategory.entries.forEach { category ->
            stringArrayResource(category.entries).forEach { item ->
                val (id, title, purpose) = item.split('|', limit = 3)
                put(id, ToolOption(id, title, purpose, category))
            }
        }
    }
    val builtIn = definitions.distinctBy(ToolDefinition::name).filter { tool ->
        when (mode) {
            PromptMode.STANDARD -> tool.isStandardCandidate(assistantTools)
            PromptMode.MINIMAL -> ChatToolModePolicy.isMinimalCandidate(tool.name, Qwen4MobiModel.CHAT_TOOLS)
            PromptMode.GEEK -> true
            PromptMode.AUTO -> false
        }
    }.map { tool ->
        localized[tool.name] ?: ToolOption(tool.name, tool.name, tool.schema.description,
            if (ChatToolModePolicy.isDevelopment(tool.name)) ToolCategory.DEVELOPMENT else ToolCategory.OTHER)
    }
    if (mode == PromptMode.MINIMAL) return builtIn
    val mcp = McpConfigCodec.chatServers(servers)
        .filter { it.enabled && McpConfigValidation.validate(it) == null }
        .flatMap { server -> discoveries[server.discoveryKey].orEmpty().map { remote -> server to remote } }
    val counts = mcp.groupingBy { (server, tool) -> server.exposedName(tool.name) }.eachCount()
    val remotePurpose = stringResource(R.string.tool_modes_mcp_tool_purpose)
    val ids = definitions.mapTo(hashSetOf()) { it.name }
    return builtIn + mcp.mapNotNull { (server, tool) ->
        val name = server.exposedName(tool.name)
        if (counts[name] != 1 || name in ids || server.isToolDisabled(tool.name, legacyDisabled)) null
        else {
            val purpose = tool.description.trim().take(240).ifBlank { remotePurpose }
            ToolOption(name, tool.name, "$purpose · ${server.name}", ToolCategory.MCP)
        }
    }
}

@Composable
internal fun ToolModeSheet(
    mode: PromptMode,
    definitions: List<ToolDefinition>?,
    loadFailed: Boolean,
    assistantTools: Set<String>,
    servers: List<McpServerConfig>,
    discoveries: Map<String, List<McpToolInfo>>,
    legacyDisabled: Set<String>,
    savedSelection: Set<String>?,
    onDismiss: () -> Unit,
    onSave: (Set<String>?) -> Unit,
) {
    val options = toolOptions(mode, definitions.orEmpty(), assistantTools, servers, discoveries, legacyDisabled)
    // Geek defaults intentionally omit tools that were historically only available by explicit selection.
    val defaults = if (mode == PromptMode.GEEK) {
        val standard = definitions.orEmpty().filter { it.isStandardCandidate(assistantTools) }.mapTo(hashSetOf()) { it.name }
        options.filter { it.id in standard || ChatToolModePolicy.isAuthoring(it.id) || it.category == ToolCategory.MCP }
    } else options
    var usingDefaults by remember(mode) { mutableStateOf(savedSelection == null) }
    var custom by remember(mode) { mutableStateOf(savedSelection.orEmpty()) }
    var query by remember { mutableStateOf("") }
    val selected = if (usingDefaults) defaults.mapTo(hashSetOf()) { it.id } else custom
    val knownCount = options.count { it.id in selected }
    val extraCount = if (usingDefaults) 0 else selected.size - knownCount
    val queryText = query.trim()
    val categoryLabels = ToolCategory.entries.associateWith { stringResource(it.label) }
    val groups = options.filter { it.matches(queryText) || categoryLabels.getValue(it.category).contains(queryText, true) }
        .groupBy { it.category }
    val modeHint = when (mode) {
        PromptMode.MINIMAL -> R.string.tool_modes_minimal_hint
        PromptMode.GEEK -> R.string.tool_modes_geek_hint
        else -> R.string.tool_modes_standard_hint
    }
    AppSheet(onDismissRequest = onDismiss, title = stringResource(toolModeLabel(mode))) {
        SettingsDetail(stringResource(modeHint))
        if (definitions == null) {
            SettingsDetail(stringResource(if (loadFailed) R.string.tool_modes_load_failed else R.string.tool_modes_loading))
            return@AppSheet
        }
        AppTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(stringResource(R.string.tool_modes_search)) })
        Text(stringResource(R.string.tool_modes_count, knownCount, options.size), style = AppType.Subhead)
        if (extraCount > 0) SettingsDetail(stringResource(R.string.tool_modes_unavailable_count, extraCount))
        if (groups.isEmpty()) SettingsDetail(stringResource(R.string.tool_modes_no_results))
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 320.dp),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
            items(ToolCategory.entries.filter { it in groups }, key = { it.name }) { category ->
                val group = groups.getValue(category)
                GroupedSection(header = stringResource(R.string.tool_modes_group_count, stringResource(category.label), group.size)) {
                    group.forEach { option ->
                        row {
                            ToolOptionSwitch(option.title, "${option.purpose}\n${option.id}", option.id in selected,
                                tag = "mode-tool-${option.id}") { checked ->
                                custom = if (checked) selected + option.id else selected - option.id
                                usingDefaults = false
                            }
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { usingDefaults = true; custom = emptySet() }, enabled = !usingDefaults) {
                Text(stringResource(R.string.tool_modes_restore_default))
            }
            TextButton(onClick = { usingDefaults = false; custom = emptySet() }, enabled = usingDefaults || custom.isNotEmpty()) {
                Text(stringResource(R.string.tool_modes_clear))
            }
        }
        if (!usingDefaults && selected.isEmpty()) SettingsDetail(stringResource(R.string.tool_modes_none_hint))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            TextButton(onClick = { onSave(if (usingDefaults) null else custom) }) { Text(stringResource(R.string.common_save)) }
        }
    }
}

@Composable
internal fun ToolOptionSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    tag: String = title,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().testTag(tag)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = AppType.Body, color = MaterialTheme.colorScheme.onSurface)
            SettingsDetail(subtitle)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun SettingsDetail(text: String) {
    Text(text, style = AppType.Footnote, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun GeekSystemPromptSheet(value: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var draft by remember { mutableStateOf(value.ifBlank { PromptAssembler.GEEK_DEFAULT_PROMPT }) }
    AppSheet(onDismissRequest = onDismiss, title = stringResource(R.string.settings_geek_prompt)) {
        SettingsDetail(stringResource(R.string.tool_modes_prompt_hint))
        AppTextField(draft, { draft = it }, Modifier.fillMaxWidth(), minLines = 5, maxLines = 9,
            label = { Text(stringResource(R.string.settings_geek_prompt)) })
        TextButton(onClick = { draft = PromptAssembler.GEEK_DEFAULT_PROMPT }) {
            Text(stringResource(R.string.tool_modes_restore_default))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            TextButton(onClick = { onSave(draft.takeUnless { it == PromptAssembler.GEEK_DEFAULT_PROMPT }.orEmpty()) },
                enabled = draft.isNotBlank()) { Text(stringResource(R.string.common_save)) }
        }
    }
}
