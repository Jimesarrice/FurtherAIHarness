package dev.aiharness.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.aiharness.agent.MCP_CHAT_SERVER_LIMIT
import dev.aiharness.agent.McpConfigCodec
import dev.aiharness.agent.McpConfigIssue
import dev.aiharness.agent.McpConfigValidation
import dev.aiharness.agent.McpServerConfig
import dev.aiharness.agent.McpToolInfo
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.ActionRow
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.components.DestructiveRow
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.feature.chat.McpRefreshResult
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch

private enum class McpPage { SERVERS, EDIT, TOOLS }
private data class McpConsent(val destination: String, val method: String, val reply: CompletableDeferred<Boolean>)

@Composable
internal fun McpSettingsSheet(
    servers: List<McpServerConfig>,
    discoveries: Map<String, List<McpToolInfo>>,
    legacyDisabled: Set<String>,
    viewModel: SettingsViewModel,
    onDismiss: () -> Unit,
) {
    var page by remember { mutableStateOf(McpPage.SERVERS) }
    var serverId by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<McpServerConfig?>(null) }
    var pendingDelete by remember { mutableStateOf<McpServerConfig?>(null) }
    var pendingLegacyRemoval by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var consent by remember { mutableStateOf<McpConsent?>(null) }
    var refreshResult by remember { mutableStateOf<McpRefreshResult?>(null) }
    val scope = rememberCoroutineScope()
    val active = servers.singleOrNull { it.id == serverId }
    val chatServers = McpConfigCodec.chatServers(servers)

    fun refresh(server: McpServerConfig) {
        if (busy) return
        busy = true
        refreshResult = null
        scope.launch {
            try {
                refreshResult = viewModel.refreshMcpTools(server) { destination, method ->
                    val request = McpConsent(destination, method, CompletableDeferred())
                    consent = request
                    try {
                        request.reply.await()
                    } finally {
                        consent = null
                    }
                }
            } finally {
                busy = false
            }
        }
    }

    fun apply(change: suspend () -> Boolean, onSuccess: () -> Unit = {}) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                if (change()) onSuccess() else failed = true
            } finally {
                busy = false
            }
        }
    }

    val title = when (page) {
        McpPage.SERVERS -> R.string.settings_geek_mcp
        McpPage.EDIT -> if (editing == null) R.string.tool_modes_mcp_add else R.string.tool_modes_mcp_edit
        McpPage.TOOLS -> R.string.tool_modes_mcp_manage_tools
    }
    AppSheet(onDismissRequest = onDismiss, title = stringResource(title), confirmDismiss = { !busy }) {
        if (failed) SettingsDetail(stringResource(R.string.tool_modes_mcp_save_failed))
        when (page) {
            McpPage.SERVERS -> {
                Column(Modifier.fillMaxWidth().heightIn(max = 390.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
                    SettingsDetail(stringResource(R.string.tool_modes_mcp_hint, MCP_CHAT_SERVER_LIMIT))
                    GroupedSection {
                        row { ActionRow(stringResource(R.string.tool_modes_mcp_add), tag = "mcp-add") {
                            editing = null
                            failed = false
                            page = McpPage.EDIT
                        } }
                    }
                    if (servers.isEmpty()) SettingsDetail(stringResource(R.string.settings_geek_mcp_empty))
                    servers.forEach { server ->
                        val known = discoveries[server.discoveryKey].orEmpty().map(McpToolInfo::name)
                        val blocked = (known.filter { server.isToolDisabled(it, legacyDisabled) } + server.disabledTools).distinct().size
                        GroupedSection(header = server.name) {
                            row {
                                GroupedSwitchRow(stringResource(R.string.tool_modes_mcp_enabled), server.enabled,
                                    { enabled -> apply({ viewModel.setMcpServerEnabled(server, enabled) }) },
                                    enabled = !busy && (server.enabled || McpConfigValidation.validate(server) == null))
                            }
                            if (server !in chatServers) row {
                                SettingsDetail(stringResource(R.string.tool_modes_mcp_outside_limit))
                            }
                            if (McpConfigValidation.validate(server) != null) row {
                                SettingsDetail(stringResource(R.string.tool_modes_mcp_config_invalid))
                            }
                            row {
                                NavRow(stringResource(R.string.tool_modes_mcp_edit),
                                    value = stringResource(if (server.apiKey == null) R.string.tool_modes_mcp_no_key else R.string.tool_modes_mcp_has_key)) {
                                    editing = server
                                    failed = false
                                    page = McpPage.EDIT
                                }
                            }
                            row {
                                NavRow(stringResource(R.string.tool_modes_mcp_manage_tools),
                                    value = stringResource(R.string.tool_modes_mcp_disabled_count, blocked), tag = "mcp-tools-${server.id}") {
                                    serverId = server.id
                                    failed = false
                                    refreshResult = null
                                    page = McpPage.TOOLS
                                }
                            }
                            row {
                                DestructiveRow(stringResource(R.string.tool_modes_mcp_delete)) { pendingDelete = server }
                            }
                        }
                    }
                    if (legacyDisabled.isNotEmpty()) GroupedSection(header = stringResource(R.string.tool_modes_mcp_legacy_rules),
                        footer = stringResource(R.string.tool_modes_mcp_legacy_hint)) {
                        legacyDisabled.sorted().forEach { name ->
                            row { NavRow(name, value = stringResource(R.string.tool_modes_mcp_remove_rule)) { pendingLegacyRemoval = name } }
                        }
                    }
                }
            }
            McpPage.EDIT -> McpServerEditor(editing, busy,
                onCancel = { page = McpPage.SERVERS; failed = false },
                onSave = { original, server -> apply({ viewModel.saveMcpServer(original, server) }) { page = McpPage.SERVERS } },
            )
            McpPage.TOOLS -> {
                if (active != null) {
                    TextButton(onClick = { refresh(active) }, modifier = Modifier.testTag("mcp-refresh"),
                        enabled = !busy && active.enabled && active in chatServers && McpConfigValidation.validate(active) == null) {
                        Text(stringResource(R.string.tool_modes_mcp_refresh))
                    }
                    refreshResult?.let { result ->
                        SettingsDetail(stringResource(when (result) {
                            McpRefreshResult.SUCCESS -> R.string.tool_modes_mcp_refresh_success
                            McpRefreshResult.BLOCKED -> R.string.tool_modes_mcp_refresh_blocked
                            McpRefreshResult.FAILED -> R.string.tool_modes_mcp_refresh_failed
                        }))
                    }
                    McpToolEditor(active, discoveries[active.discoveryKey]?.map(McpToolInfo::name), legacyDisabled, busy) { name, disabled ->
                        apply({ viewModel.setMcpToolDisabled(active, name, disabled) })
                    }
                } else SettingsDetail(stringResource(R.string.tool_modes_mcp_save_failed))
                TextButton(onClick = { page = McpPage.SERVERS; failed = false }, enabled = !busy) {
                    Text(stringResource(R.string.tool_modes_mcp_back))
                }
            }
        }
    }
    consent?.let { request ->
        AlertDialog(
            onDismissRequest = { request.reply.complete(false) },
            title = { Text(stringResource(R.string.tool_modes_mcp_refresh)) },
            text = { Text(stringResource(R.string.tool_modes_mcp_consent, request.destination, request.method)) },
            dismissButton = { TextButton(onClick = { request.reply.complete(false) }) { Text(stringResource(R.string.common_cancel)) } },
            confirmButton = {
                TextButton(onClick = { request.reply.complete(true) }) { Text(stringResource(R.string.tool_modes_mcp_allow_once)) }
            },
        )
    }
    pendingDelete?.let { server ->
        McpConfirmation(R.string.tool_modes_mcp_delete, server.name,
            onDismiss = { pendingDelete = null }, onConfirm = {
                pendingDelete = null
                apply({ viewModel.removeMcpServer(server) })
            })
    }
    pendingLegacyRemoval?.let { name ->
        McpConfirmation(R.string.tool_modes_mcp_remove_rule, name,
            onDismiss = { pendingLegacyRemoval = null }, onConfirm = {
                pendingLegacyRemoval = null
                apply({ viewModel.removeLegacyMcpToolDisable(name) })
            })
    }
}

@Composable
private fun McpConfirmation(title: Int, name: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Text(name) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(title)) } },
    )
}

@Composable
private fun McpServerEditor(
    original: McpServerConfig?,
    busy: Boolean,
    onCancel: () -> Unit,
    onSave: (McpServerConfig?, McpServerConfig) -> Unit,
) {
    val id = remember(original) { original?.id ?: UUID.randomUUID().toString() }
    var name by remember(original) { mutableStateOf(original?.name.orEmpty()) }
    var url by remember(original) { mutableStateOf(original?.url.orEmpty()) }
    // Existing credentials are never put in the text field or instance state.
    var replacement by remember(original) { mutableStateOf("") }
    var removeKey by remember(original) { mutableStateOf(false) }
    var tested by remember(original) { mutableStateOf(false) }
    val effectiveKey = if (removeKey) null else replacement.takeIf(String::isNotEmpty) ?: original?.apiKey
    val cleanUrl = url.trim()
    val server = original?.copy(name = name.trim(), url = cleanUrl, apiKey = effectiveKey,
        enabled = original.enabled && original.url == cleanUrl)
        ?: McpServerConfig(id, name.trim(), cleanUrl, effectiveKey, enabled = false)
    val issue = McpConfigValidation.validate(server) ?: McpConfigIssue.KEY_FOR_CHANGED_URL.takeIf {
        McpConfigValidation.keyNeedsReview(original, cleanUrl, replacement, removeKey)
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 370.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        AppTextField(name, { name = it; tested = false }, Modifier.fillMaxWidth(), enabled = !busy,
            singleLine = true, isError = tested && issue == McpConfigIssue.NAME,
            label = { Text(stringResource(R.string.tool_modes_mcp_name)) })
        AppTextField(url, { url = it; tested = false }, Modifier.fillMaxWidth(), enabled = !busy,
            singleLine = true, isError = tested && issue == McpConfigIssue.URL,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            label = { Text(stringResource(R.string.tool_modes_mcp_url)) })
        if (original?.apiKey != null) {
            SettingsDetail(stringResource(R.string.tool_modes_mcp_keep_key_hint))
            GroupedSection {
                row { GroupedSwitchRow(stringResource(R.string.tool_modes_mcp_remove_key), removeKey,
                    { removeKey = it; replacement = ""; tested = false }, enabled = !busy) }
            }
        }
        if (!removeKey) AppTextField(replacement, { replacement = it; tested = false }, Modifier.fillMaxWidth(),
            enabled = !busy, singleLine = true, isError = tested && issue == McpConfigIssue.KEY,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            label = { Text(stringResource(R.string.tool_modes_mcp_key)) })
        SettingsDetail(stringResource(R.string.tool_modes_mcp_test_hint))
        TextButton(onClick = { tested = true }, enabled = !busy, modifier = Modifier.testTag("mcp-test")) {
            Text(stringResource(R.string.tool_modes_mcp_test))
        }
        if (tested) SettingsDetail(stringResource(when (issue) {
            McpConfigIssue.NAME -> R.string.tool_modes_mcp_error_name
            McpConfigIssue.URL -> R.string.tool_modes_mcp_error_url
            McpConfigIssue.KEY -> R.string.tool_modes_mcp_error_key
            McpConfigIssue.KEY_FOR_CHANGED_URL -> R.string.tool_modes_mcp_error_changed_url
            null -> R.string.tool_modes_mcp_test_pass
        }))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onCancel, enabled = !busy) { Text(stringResource(R.string.common_cancel)) }
        TextButton(onClick = { if (issue == null) onSave(original, server) else tested = true }, enabled = !busy) {
            Text(stringResource(R.string.common_save))
        }
    }
}

@Composable
private fun McpToolEditor(
    server: McpServerConfig,
    discovered: List<String>?,
    legacyDisabled: Set<String>,
    busy: Boolean,
    onSetDisabled: (String, Boolean) -> Unit,
) {
    var name by remember(server.id) { mutableStateOf("") }
    var query by remember(server.id) { mutableStateOf("") }
    val allNames = (discovered.orEmpty() + server.disabledTools).distinct().sorted()
    val names = allNames.filter { it.contains(query.trim(), true) || server.exposedName(it).contains(query.trim(), true) }
    val candidate = name.trim()
    SettingsDetail(stringResource(R.string.tool_modes_mcp_discovery_hint))
    AppTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(stringResource(R.string.tool_modes_search)) })
    SettingsDetail(stringResource(R.string.tool_modes_mcp_known_count, allNames.size))
    if (names.isEmpty()) SettingsDetail(stringResource(R.string.tool_modes_no_results))
    Column(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
        GroupedSection {
            names.forEach { remote ->
                val legacy = server.exposedName(remote) in legacyDisabled
                row {
                    ToolOptionSwitch(remote, if (legacy) stringResource(R.string.tool_modes_mcp_legacy_locked) else server.exposedName(remote),
                        checked = !server.isToolDisabled(remote, legacyDisabled), enabled = !busy && !legacy) { enabled ->
                        onSetDisabled(remote, !enabled)
                    }
                }
            }
        }
    }
    AppTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = !busy,
        label = { Text(stringResource(R.string.tool_modes_mcp_remote_name)) })
    TextButton(onClick = { onSetDisabled(candidate, true); name = "" }, modifier = Modifier.testTag("mcp-disabled"),
        enabled = !busy && candidate.isNotEmpty() && candidate.none(Char::isISOControl) && candidate !in server.disabledTools) {
        Text(stringResource(R.string.tool_modes_mcp_add_disabled))
    }
}
