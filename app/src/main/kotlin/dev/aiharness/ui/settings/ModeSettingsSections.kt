package dev.aiharness.ui.settings

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import dev.aiharness.core.ui.components.AppButton as Button
import androidx.compose.material3.MaterialTheme
import dev.aiharness.core.ui.components.AppTextField as OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.BuildConfig
import dev.aiharness.agent.CustomSkillCodec
import dev.aiharness.agent.McpConfigCodec
import dev.aiharness.agent.McpDiscoveryCatalog
import dev.aiharness.agent.SkillCatalog
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.WebSearchMode
import dev.aiharness.core.data.settings.WebSearchProvider
import dev.aiharness.core.engine.PromptMode
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.StorageAccessManager
import dev.aiharness.engine.cloud.DeepSeekSupport
import dev.aiharness.feature.chat.ToolModeSelection
import kotlinx.serialization.decodeFromString
import androidx.compose.runtime.saveable.rememberSaveable
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.core.ui.components.ActionRow
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.components.ValueRow
import dev.aiharness.core.ui.components.DestructiveRow
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ContextSettingsSection(
    settings: AppSettings,
    viewModel: SettingsViewModel,
    choose: (SettingsChoice) -> Unit,
) {
    val probe = if (BuildConfig.DEBUG) viewModel.probe.collectAsStateWithLifecycle().value else null
    val localModels = if (BuildConfig.DEBUG) viewModel.localModels.collectAsStateWithLifecycle().value else emptyList()
    val probeModel = localModels.firstOrNull { it.name == viewModel.probeModelName } ?: localModels.firstOrNull()

    GroupedSection(header = stringResource(R.string.settings_group_context), footer = stringResource(R.string.settings_local_context_warning)) {
        row {
            NavRow(
                title = stringResource(R.string.settings_deepseek_context),
                value = kbLabel(settings.deepSeekContextLimit),
                onClick = { choose(SettingsChoice.DEEPSEEK_CONTEXT) },
            )
        }
        row {
            NavRow(
                title = stringResource(R.string.settings_online_context),
                value = kbLabel(settings.onlineContextLimit),
                onClick = { choose(SettingsChoice.ONLINE_CONTEXT) },
            )
        }
        row {
            NavRow(
                title = stringResource(R.string.settings_local_context),
                value = kbLabel(settings.localContextLimit),
                onClick = { choose(SettingsChoice.LOCAL_CONTEXT) },
            )
        }
        if (probe != null) {
            row {
                NavRow(
                    title = stringResource(R.string.settings_probe_model),
                    value = probeModel?.name ?: stringResource(R.string.settings_probe_no_model),
                    onClick = { if (localModels.isNotEmpty()) choose(SettingsChoice.PROBE_MODEL) },
                )
            }
            row {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
                        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { probeModel?.let { viewModel.probeContext(it.name) } },
                            enabled = probeModel != null && !probe.running,
                        ) {
                            Text(stringResource(R.string.settings_probe_run))
                        }
                        if (probe.running || probe.message.isNotBlank()) {
                            Text(
                                probe.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        row {
            NavRow(
                title = stringResource(R.string.settings_online_thinking),
                value = stringResource(ThinkingLevel.fromWire(settings.onlineThinkingLevel).labelRes()),
                onClick = { choose(SettingsChoice.ONLINE_THINKING) },
            )
        }
    }

    probe?.result?.let { result ->
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = viewModel::dismissProbe,
            title = { Text(stringResource(R.string.settings_probe_result_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                    Text(result.note)
                    result.stableContext?.let {
                        Text(stringResource(R.string.settings_probe_stable, kbLabel(it)))
                    }
                }
            },
            confirmButton = {
                if (result.stableContext != null) {
                    TextButton(onClick = viewModel::applyProbedContext) {
                        Text(stringResource(R.string.settings_probe_apply))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissProbe) {
                    Text(stringResource(R.string.settings_probe_keep))
                }
            },
        )
    }
}

@Composable
internal fun SearchSettingsSection(
    settings: AppSettings,
    viewModel: SettingsViewModel,
    choose: (SettingsChoice) -> Unit,
) {
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    val mode = WebSearchMode.fromStorage(settings.webSearchMode)
    val provider = WebSearchProvider.fromStorage(settings.webSearchProvider)
    val needsKey = provider != WebSearchProvider.DEEPSEEK && provider != WebSearchProvider.SEARXNG
    val defaultEndpoint = when (provider) {
        WebSearchProvider.DEEPSEEK -> "DeepSeek 官方"
        WebSearchProvider.TAVILY -> "https://api.tavily.com"
        WebSearchProvider.BRAVE -> "https://api.search.brave.com"
        WebSearchProvider.BOCHA -> "https://api.bochaai.com"
        WebSearchProvider.SEARXNG -> "https://your-searxng.example"
    }

    GroupedSection(header = stringResource(R.string.settings_group_search), footer = stringResource(R.string.settings_web_search_hint)) {
        row {
            NavRow(
                title = stringResource(R.string.settings_web_search_mode),
                value = webSearchModeLabel(mode),
                onClick = { choose(SettingsChoice.SEARCH_MODE) },
            )
        }
        row {
            NavRow(
                title = stringResource(R.string.settings_web_search_provider),
                value = webSearchProviderLabel(provider),
                onClick = { choose(SettingsChoice.SEARCH_PROVIDER) },
            )
        }
        if (provider != WebSearchProvider.DEEPSEEK) {
            row {
                NavRow(
                    title = stringResource(R.string.settings_web_search_endpoint),
                    value = settings.webSearchEndpoint.ifBlank { defaultEndpoint },
                    onClick = { dialog = "endpoint" },
                )
            }
        }
        if (needsKey) {
            row {
                NavRow(
                    title = stringResource(R.string.settings_web_search_key),
                    value = if (settings.webSearchKeyRef.isBlank()) {
                        stringResource(R.string.settings_web_search_key_unset)
                    } else {
                        stringResource(R.string.settings_web_search_key_set)
                    },
                    onClick = { dialog = "key" },
                )
            }
        }
    }

    if (dialog == "endpoint") {
        SettingsTextEditor(
            title = stringResource(R.string.settings_web_search_endpoint),
            initial = settings.webSearchEndpoint,
            hint = defaultEndpoint,
            onDismiss = { dialog = null },
            onConfirm = { viewModel.setWebSearchEndpoint(it); dialog = null },
        )
    }
    if (dialog == "key") {
        SettingsTextEditor(
            initial = "",
            secret = true,
            hint = stringResource(R.string.settings_web_search_key_hint),
            title = stringResource(R.string.settings_web_search_key),
            onDismiss = { dialog = null },
            onConfirm = { viewModel.saveWebSearchApiKey(it); dialog = null },
        )
    }
}

@Composable
internal fun VoiceSettingsSection(
    settings: AppSettings,
    viewModel: SettingsViewModel,
    choose: (SettingsChoice) -> Unit,
    onNavigate: (String) -> Unit,
) {
    val providers by viewModel.providerOptions.collectAsStateWithLifecycle()
    val speechRoute by viewModel.speechRoute.collectAsStateWithLifecycle()
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedProvider = providers.firstOrNull { it.id == settings.audioProviderId }
    val providerName = selectedProvider?.name ?: stringResource(R.string.settings_audio_provider_auto)
    val deepSeekVoice = selectedProvider?.baseUrl?.let { DeepSeekSupport.isDeepSeek(it) } == true
    val voiceSummary = if (deepSeekVoice && settings.ttsVoice !in listOf("stella", "tide")) {
        "stella（DeepSeek）"
    } else {
        settings.ttsVoice
    }

    val qwenVoice=dev.aiharness.core.engine.Qwen3TtsVoices.resolve(settings.qwenTtsVoice)
    val customVoice=qwenVoice.customVoice
    val voiceHint = if (customVoice) "音色版模型约 1.67 GB。" else "默认模型约 2.18 GB。"
    GroupedSection("端侧语音合成 · Qwen3-TTS", "${ttsRouteSummary(speechRoute)}\n$voiceHint") {
        row { NavRow("合成音色", "${qwenVoice.label} · ${qwenVoice.description}") { choose(SettingsChoice.QWEN_VOICE) } }
        row {
            val pack = if (customVoice) dev.aiharness.device.SpeechAssets.ModelPack.CUSTOM_TTS
                else dev.aiharness.device.SpeechAssets.ModelPack.TTS
            ModelDownloadLink(pack.target, onNavigate, ready = speechPackReady(viewModel.speechAssets, pack))
        }
    }
    GroupedSection(header = stringResource(R.string.settings_group_audio), footer = stringResource(R.string.settings_audio_hint)) {
        row {
            NavRow(
                title = stringResource(R.string.settings_audio_provider),
                value = providerName,
                onClick = { choose(SettingsChoice.AUDIO_PROVIDER) },
            )
        }
        row {
            NavRow(
                title = stringResource(R.string.settings_asr_model),
                value = settings.asrModel,
                onClick = { dialog = "asr" },
            )
        }
        row {
            NavRow(
                title = stringResource(R.string.settings_tts_model),
                value = settings.ttsModel,
                onClick = { dialog = "tts" },
            )
        }
        row {
            NavRow(
                title = stringResource(R.string.settings_tts_voice),
                value = voiceSummary,
                onClick = { dialog = "voice" },
            )
        }
    }

    // Voice input is press-and-hold on the mic button and always runs on the device.
    GroupedSection(header = stringResource(R.string.settings_dictation_default)) {
        dev.aiharness.core.data.settings.DictationRoutePreference.entries.filter {
            it != dev.aiharness.core.data.settings.DictationRoutePreference.CLOUD_SENTENCES &&
                it != dev.aiharness.core.data.settings.DictationRoutePreference.CLOUD_REALTIME
        }.forEach { route ->
            row {
                val label = stringResource(dictationRouteLabel(route))
                val tag = "settings-dictation-route-${route.wireKey}"
                if (route == dev.aiharness.core.data.settings.DictationRoutePreference.CLOUD_REALTIME && !settings.realtimeDictation.configured) {
                    ValueRow(label, stringResource(R.string.settings_dictation_realtime_disabled), tag = tag)
                } else {
                    NavRow(label, value = stringResource(R.string.settings_dictation_selected)
                        .takeIf { settings.defaultDictationRoute == route }, tag = tag) {
                        viewModel.setDefaultDictationRoute(route)
                    }
                }
            }
        }
    }
    GroupedSection {
        row {
            GroupedSwitchRow(stringResource(R.string.settings_dictation_streaming_only), settings.dictationStreamingOnly,
                viewModel::setDictationStreamingOnly, tag = "settings-dictation-streaming-only")
        }
    }

    if (dialog == "asr") {
        SettingsTextEditor(
            title = stringResource(R.string.settings_asr_model),
            initial = settings.asrModel,
            onDismiss = { dialog = null },
            onConfirm = { viewModel.setAsrModel(it); dialog = null },
        )
    }
    if (dialog == "tts") {
        SettingsTextEditor(
            title = stringResource(R.string.settings_tts_model),
            initial = settings.ttsModel,
            onDismiss = { dialog = null },
            onConfirm = { viewModel.setTtsModel(it); dialog = null },
        )
    }
    if (dialog == "voice") {
        SettingsTextEditor(
            title = stringResource(R.string.settings_tts_voice),
            initial = settings.ttsVoice,
            hint = if (deepSeekVoice) "DeepSeek：stella（女声）或 tide（男声）" else "alloy / nova / shimmer …",
            onDismiss = { dialog = null },
            onConfirm = { viewModel.setTtsVoice(it); dialog = null },
        )
    }
}

@Composable
internal fun webSearchModeLabel(mode: WebSearchMode): String = stringResource(
    when (mode) {
        WebSearchMode.API -> R.string.settings_web_search_mode_api
        WebSearchMode.LOCAL_PROXY -> R.string.settings_web_search_mode_local
    }
)

@Composable
internal fun webSearchProviderLabel(provider: WebSearchProvider): String = stringResource(
    when (provider) {
        WebSearchProvider.DEEPSEEK -> R.string.settings_web_search_provider_deepseek
        WebSearchProvider.TAVILY -> R.string.settings_web_search_provider_tavily
        WebSearchProvider.BRAVE -> R.string.settings_web_search_provider_brave
        WebSearchProvider.BOCHA -> R.string.settings_web_search_provider_bocha
        WebSearchProvider.SEARXNG -> R.string.settings_web_search_provider_searxng
    }
)

@Composable
fun StorageSettingsSection() {
    val context = LocalContext.current
    val manager = remember { StorageAccessManager(context) }
    val scope = rememberCoroutineScope()
    var granted by remember { mutableStateOf(manager.hasFileAccess()) }
    var status by remember { mutableStateOf("") }
    var pendingZip by remember { mutableStateOf<File?>(null) }
    // 回调在组合之外执行，资源文本必须在组合期取好，避免 LocalContext 查询。
    val importedFormat = stringResource(R.string.settings_storage_imported, "%s")
    val failedText = stringResource(R.string.settings_storage_failed)

    fun report(error: Exception) {
        if (error is kotlinx.coroutines.CancellationException) throw error
        status = "$failedText: ${error.message ?: error.javaClass.simpleName}"
    }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val zip = pendingZip
        pendingZip = null
        if (zip != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    try {
                        if (uri != null) {
                            val out = checkNotNull(context.contentResolver.openOutputStream(uri))
                            out.use { stream -> zip.inputStream().use { it.copyTo(stream) } }
                        }
                    } finally { zip.delete() }
                }
            } catch (error: Exception) { report(error) }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "imported.bin"
                    manager.importToWorkspace(uri, name)
                }
                status = if (file != null) importedFormat.replace("%s", file.name) else failedText
            } catch (error: Exception) { report(error) }
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted = manager.hasFileAccess() }

    GroupedSection(header = stringResource(R.string.settings_group_storage), footer = stringResource(R.string.settings_storage_hint)) {
        row {
            Column {
                Text(
                    stringResource(
                        if (granted) R.string.settings_storage_granted else R.string.settings_storage_private_only
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
                    horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
                ) {
                    if (dev.aiharness.BuildConfig.SIDELOAD) Button(onClick = {
                        val intent = manager.allFilesSettingsIntent()
                        if (intent != null) {
                            try { context.startActivity(intent) } catch (error: Exception) { report(error) }
                        } else {
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.READ_EXTERNAL_STORAGE,
                                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                                )
                            )
                        }
                    }) {
                        Text(
                            stringResource(
                                if (granted) R.string.settings_storage_manage else R.string.settings_storage_grant
                            )
                        )
                    }
                    TextButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) {
                        Text(stringResource(R.string.settings_storage_import))
                    }
                    TextButton(onClick = {
                        scope.launch {
                            try {
                                val zip = withContext(Dispatchers.IO) { manager.exportWorkspaceZip() }
                                if (zip == null) status = failedText else {
                                    pendingZip = zip
                                    exportLauncher.launch("agent-files.zip")
                                }
                            } catch (error: Exception) { report(error) }
                        }
                    }) {
                        Text(stringResource(R.string.settings_storage_export))
                    }
                }
                if (status.isNotBlank()) {
                    Text(
                        status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
                    )
                }
            }
        }

    }
}

@Composable
internal fun PromptModeSection(
    settings: AppSettings,
    viewModel: SettingsViewModel,
    @Suppress("UNUSED_PARAMETER") tools: List<String>,
    choose: (SettingsChoice) -> Unit,
) {
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    var editingMode by rememberSaveable { mutableStateOf<String?>(null) }
    val mode = PromptMode.fromStorage(settings.promptMode)
    val customSkills = remember(settings.customSkillsJson) { CustomSkillCodec.decode(settings.customSkillsJson) }
    val skills = SkillCatalog.builtIn.map { it.id to it.name } + customSkills.map { "custom:${it.id}" to it.name }
    val selectedSkills = ToolModeSelection.decode(settings.geekSkills) ?: skills.mapTo(linkedSetOf()) { it.first }
    val mcpServers = remember(settings.mcpServersJson) { McpConfigCodec.decodeForEditing(settings.mcpServersJson) }
    val legacyDisabled = ToolModeSelection.decode(settings.mcpDisabledTools).orEmpty()
    val discoveries by McpDiscoveryCatalog.tools.collectAsStateWithLifecycle()

    GroupedSection(header = stringResource(R.string.settings_group_prompt), footer = stringResource(R.string.tool_modes_auto_hint)) {
        row { NavRow(stringResource(R.string.settings_prompt_mode), value = promptModeLabel(mode), tag = "prompt-mode") {
            choose(SettingsChoice.PROMPT_MODE)
        } }
    }
    GroupedSection(header = stringResource(R.string.tool_modes_title)) {
        configurableToolModes.forEach { target ->
            val selected = ToolModeSelection.forMode(settings, target)
            row {
                NavRow(title = stringResource(toolModeLabel(target)),
                    value = if (selected == null) stringResource(R.string.tool_modes_follow_default)
                    else stringResource(R.string.tool_modes_selected_count, selected.size),
                    tag = toolModeAnchor(target)) { editingMode = target.storageKey }
            }
        }
    }
    GroupedSection(header = promptModeLabel(PromptMode.GEEK)) {
        row { NavRow(stringResource(R.string.settings_geek_prompt),
            value = stringResource(if (settings.geekSystemPrompt.isBlank()) R.string.tool_modes_follow_default else R.string.tool_modes_custom),
            tag = "geek-prompt") { dialog = "geek_prompt" } }
        row { NavRow(stringResource(R.string.settings_geek_skills),
            value = stringResource(R.string.tool_modes_selected_count, selectedSkills.size),
            tag = "geek-skills") { dialog = "geek_skills" } }
        row { NavRow(stringResource(R.string.settings_geek_custom_skills),
            value = stringResource(R.string.settings_geek_custom_skills_count, customSkills.size),
            tag = "custom-skills") { dialog = "custom_skills" } }
    }
    GroupedSection(header = stringResource(R.string.tool_modes_category_mcp)) {
        row { NavRow(stringResource(R.string.settings_geek_mcp),
            value = stringResource(R.string.tool_modes_mcp_server_count, mcpServers.count { it.enabled }, mcpServers.size),
            subtitle = stringResource(R.string.tool_modes_mcp_entry_hint), tag = "mcp-config") { dialog = "mcp" } }
    }

    editingMode?.let { raw ->
        val target = PromptMode.fromStorage(raw)
        var definitions by remember(raw) { mutableStateOf<List<ToolDefinition>?>(null) }
        var loadFailed by remember(raw) { mutableStateOf(false) }
        LaunchedEffect(raw, viewModel) {
            try {
                definitions = viewModel.loadToolModeDefinitions()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                loadFailed = true
            }
        }
        val assistants by viewModel.assistants.collectAsStateWithLifecycle()
        val assistantTools = remember(assistants) {
            assistants.flatMap { assistant ->
                runCatching { kotlinx.serialization.json.Json.decodeFromString<List<String>>(assistant.toolSetJson) }
                    .getOrDefault(emptyList())
            }.toSet()
        }
        ToolModeSheet(target, definitions, loadFailed, assistantTools, mcpServers, discoveries, legacyDisabled,
            ToolModeSelection.forMode(settings, target), onDismiss = { editingMode = null },
            onSave = { viewModel.setModeTools(target, it); editingMode = null })
    }
    when (dialog) {
        "geek_prompt" -> GeekSystemPromptSheet(settings.geekSystemPrompt, onDismiss = { dialog = null },
            onSave = { viewModel.setGeekSystemPrompt(it); dialog = null })
        "geek_skills" -> MultiSelectSheet(stringResource(R.string.settings_geek_skills), skills,
            selectedSkills, onDismiss = { dialog = null },
            onConfirm = { viewModel.setGeekSkills(it); dialog = null })
        "custom_skills" -> SettingsTextEditor(
            multiline = true,
            title = stringResource(R.string.settings_geek_custom_skills),
            initial = settings.customSkillsJson,
            onDismiss = { dialog = null },
            onConfirm = { raw ->
                viewModel.setCustomSkillsJson(CustomSkillCodec.encode(CustomSkillCodec.decode(raw)))
                dialog = null
            },
        )
        "mcp" -> McpSettingsSheet(mcpServers, discoveries, legacyDisabled, viewModel, onDismiss = { dialog = null })
    }
}

@Composable
private fun MultiSelectSheet(
    title: String,
    options: List<Pair<String, String>>,
    selected: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
) {
    var current by remember { mutableStateOf(selected) }
    AppSheet(onDismissRequest = onDismiss, title = title) {
        Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
            GroupedSection {
                options.forEach { (id, label) ->
                    row {
                        GroupedSwitchRow(label, id in current, { checked ->
                            current = if (checked) current + id else current - id
                        })
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            TextButton(onClick = { onConfirm(current) }) { Text(stringResource(R.string.common_save)) }
        }
    }
}

@Composable
internal fun promptModeLabel(mode: PromptMode): String = stringResource(
    when (mode) {
        PromptMode.AUTO -> R.string.settings_prompt_auto
        PromptMode.STANDARD -> R.string.settings_prompt_standard
        PromptMode.MINIMAL -> R.string.settings_prompt_minimal
        PromptMode.GEEK -> R.string.settings_prompt_geek
    }
)

internal fun kbLabel(value: Int): String {
    val k = value / 1000
    return if (k >= 1000) "${k / 1000}M" else "${k}K"
}

@Composable
internal fun SettingsAction(title: String, enabled: Boolean = true, onClick: () -> Unit) {
    if (enabled) {
        ActionRow(title, onClick = onClick)
    } else {
        TextButton(onClick = onClick, enabled = false, modifier = Modifier.padding(start = Tokens.spaceSm)) {
            Text(title)
        }
    }
}

@Composable
internal fun SettingsTextEditor(
    title: String,
    initial: String,
    hint: String? = null,
    secret: Boolean = false,
    multiline: Boolean = false,
    confirmLabel: String = stringResource(R.string.common_save),
    requireNonBlank: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    // Credential drafts (including optional MCP keys) should not be saved to instance state.
    var text by remember { mutableStateOf(initial) }
    AppSheet(onDismissRequest = onDismiss, title = title) {
        hint?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.fillMaxWidth().then(
                if (multiline) Modifier.heightIn(min = 120.dp, max = 320.dp) else Modifier,
            ),
            singleLine = !multiline,
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            TextButton(onClick = { onConfirm(text) }, enabled = !requireNonBlank || text.isNotBlank()) {
                Text(confirmLabel)
            }
        }
    }
}

@androidx.annotation.StringRes
private fun dictationRouteLabel(route: dev.aiharness.core.data.settings.DictationRoutePreference): Int = when (route) {
    dev.aiharness.core.data.settings.DictationRoutePreference.SYSTEM -> R.string.settings_dictation_system
    dev.aiharness.core.data.settings.DictationRoutePreference.QWEN -> R.string.settings_dictation_qwen
    dev.aiharness.core.data.settings.DictationRoutePreference.SENSEVOICE ->
        dev.aiharness.feature.chat.R.string.chat_dictation_sensevoice_select
    dev.aiharness.core.data.settings.DictationRoutePreference.STREAMING -> R.string.settings_dictation_streaming
    dev.aiharness.core.data.settings.DictationRoutePreference.CLOUD_SENTENCES -> R.string.settings_cloud_dictation
    dev.aiharness.core.data.settings.DictationRoutePreference.CLOUD_REALTIME -> R.string.settings_dictation_realtime
}
