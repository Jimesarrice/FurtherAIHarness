package dev.aiharness.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.agent.ApprovalMode
import dev.aiharness.core.data.settings.ContextPresets
import dev.aiharness.core.data.settings.Language
import dev.aiharness.core.data.settings.WebSearchMode
import dev.aiharness.core.data.settings.WebSearchProvider
import dev.aiharness.core.engine.PromptMode
import dev.aiharness.core.engine.Qwen3TtsVoices
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.LocalSettingsRowIcon
import dev.aiharness.core.ui.components.SettingsRowIcon
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.navigation.CONTEXT_PROBE_CHOICE
import dev.aiharness.navigation.Destination
import dev.aiharness.navigation.settingsRouteAvailable

internal enum class SettingsChoice(val category: String, val key: String, val titleRes: Int? = null, val title: String = "") {
    THEME("appearance", "theme", R.string.settings_theme),
    LANGUAGE("appearance", "language", R.string.settings_language),
    GLOW_INTENSITY("appearance", "glow-intensity", R.string.settings_glow_intensity),
    DEFAULT_ASSISTANT("assistants", "default-assistant", R.string.settings_default_assistant),
    DEEPSEEK_CONTEXT("chat", "deepseek-context", R.string.settings_deepseek_context),
    ONLINE_CONTEXT("chat", "online-context", R.string.settings_online_context),
    LOCAL_CONTEXT("chat", "local-context", R.string.settings_local_context),
    ONLINE_THINKING("chat", "online-thinking", R.string.settings_online_thinking),
    PROBE_MODEL("chat", CONTEXT_PROBE_CHOICE, R.string.settings_probe_model),
    SEARCH_MODE("privacy", "search-mode", R.string.settings_web_search_mode),
    SEARCH_PROVIDER("privacy", "search-provider", R.string.settings_web_search_provider),
    TTS_BACKEND("privacy", "tts-backend", R.string.s7_privacy_tts),
    QWEN_VOICE("voice", "qwen-voice", R.string.settings_qwen_voice),
    AUDIO_PROVIDER("voice", "audio-provider", R.string.settings_audio_provider),
    APPROVAL_MODE("tools", "approval-mode", R.string.settings_p1_approval),
    PARSE_ROUTE("privacy", "parse-route", R.string.settings_p1_parse_route),
    PROMPT_MODE("advanced", "prompt-mode", R.string.settings_prompt_mode),
    ;

    val route: String get() = "settings/$category/choice/$key"

    companion object {
        fun resolve(category: String?, key: String?): SettingsChoice? {
            if (!settingsRouteAvailable(Destination.SETTINGS_CHOICE, category, key)) return null
            val canonical = if (category == "voice" && key == TTS_BACKEND.key) "privacy" else SettingsIndex.category(category)?.id
            return entries.firstOrNull { it.category == canonical && it.key == key }
        }
    }
}

internal val RunGlowIntensityLabels = linkedMapOf(
    "low" to R.string.settings_thinking_low,
    "medium" to R.string.settings_thinking_medium,
    "high" to R.string.settings_thinking_high,
)
internal val ParsingRouteLabels = linkedMapOf(
    "local_only" to "默认本地",
    "ask_each_time" to "云端需显式选择",
    "cloud_allowed" to "自动允许云端",
)

internal fun approvalModeLabel(mode: ApprovalMode): String = when (mode) {
    ApprovalMode.MANUAL -> "全部手动"
    ApprovalMode.AUTOMATIC -> "自动审批"
    ApprovalMode.FULL -> "全部权限"
}

@Composable
internal fun SettingsChoiceScreen(choice: SettingsChoice, viewModel: SettingsViewModel, onBack: () -> Unit) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val host = viewModel.hostTools
    val title = choice.titleRes?.let { stringResource(it) } ?: choice.title
    when (choice) {
        SettingsChoice.THEME -> SettingsChoicePage(title, ThemeMode.entries, ThemeMode.fromStorage(settings.themeMode),
            { stringResource(it.labelRes()) }) { viewModel.setThemeMode(it); onBack() }
        SettingsChoice.LANGUAGE -> SettingsChoicePage(title, Language.entries, settings.languageEnum,
            { stringResource(it.labelRes()) }) { viewModel.setLanguage(it); onBack() }
        SettingsChoice.GLOW_INTENSITY -> SettingsChoicePage(title, RunGlowIntensityLabels.keys.toList(), settings.runGlowIntensity,
            { stringResource(RunGlowIntensityLabels.getValue(it)) }) { viewModel.setRunGlowIntensity(it); onBack() }
        SettingsChoice.DEFAULT_ASSISTANT -> {
            val assistants by viewModel.assistants.collectAsStateWithLifecycle()
            SettingsChoicePage(title, listOf<String?>(null) + assistants.map { it.id }, settings.defaultAssistantId,
                { id -> assistants.firstOrNull { it.id == id }?.name ?: stringResource(R.string.settings_default_assistant_none) },
            ) { viewModel.setDefaultAssistant(it); onBack() }
        }
        SettingsChoice.DEEPSEEK_CONTEXT -> SettingsChoicePage(title, ContextPresets.DEEPSEEK, settings.deepSeekContextLimit,
            { kbLabel(it) }) { viewModel.setDeepSeekContextLimit(it); onBack() }
        SettingsChoice.ONLINE_CONTEXT -> SettingsChoicePage(title, ContextPresets.ONLINE, settings.onlineContextLimit,
            { kbLabel(it) }) { viewModel.setOnlineContextLimit(it); onBack() }
        SettingsChoice.LOCAL_CONTEXT -> SettingsChoicePage(title, ContextPresets.LOCAL, settings.localContextLimit,
            { kbLabel(it) }) { viewModel.setLocalContextLimit(it); onBack() }
        SettingsChoice.ONLINE_THINKING -> SettingsChoicePage(title, ThinkingLevel.entries, ThinkingLevel.fromWire(settings.onlineThinkingLevel),
            { stringResource(it.labelRes()) }) { viewModel.setOnlineThinkingLevel(it); onBack() }
        SettingsChoice.PROBE_MODEL -> {
            val models by viewModel.localModels.collectAsStateWithLifecycle()
            val names = models.map { it.name }
            SettingsChoicePage(title, names, viewModel.probeModelName?.takeIf { it in names } ?: names.firstOrNull(), { it }) {
                viewModel.probeModelName = it
                onBack()
            }
        }
        SettingsChoice.SEARCH_MODE -> SettingsChoicePage(title, WebSearchMode.entries, WebSearchMode.fromStorage(settings.webSearchMode),
            { webSearchModeLabel(it) }) { viewModel.setWebSearchMode(it); onBack() }
        SettingsChoice.SEARCH_PROVIDER -> SettingsChoicePage(title, WebSearchProvider.entries, WebSearchProvider.fromStorage(settings.webSearchProvider),
            { webSearchProviderLabel(it) }) { viewModel.setWebSearchProvider(it); onBack() }
        SettingsChoice.TTS_BACKEND -> SettingsChoicePage(title, listOf("online", "qwen3-local"),
            settings.ttsBackend.takeIf { settings.ttsBackendExplicit },
            { stringResource(if (it == "online") R.string.s7_privacy_online else R.string.s7_privacy_tts_local) }) { viewModel.setTtsBackend(it); onBack() }
        SettingsChoice.QWEN_VOICE -> SettingsChoicePage(title, Qwen3TtsVoices.all, Qwen3TtsVoices.resolve(settings.qwenTtsVoice),
            { "${it.label} · ${it.description}" }) { viewModel.setQwenTtsVoice(it.id); onBack() }
        SettingsChoice.AUDIO_PROVIDER -> {
            val providers by viewModel.providerOptions.collectAsStateWithLifecycle()
            SettingsChoicePage(title, listOf<String?>(null) + providers.map { it.id }, settings.audioProviderId.ifBlank { null },
                { id -> providers.firstOrNull { it.id == id }?.name ?: stringResource(R.string.settings_audio_provider_auto) },
            ) { viewModel.setAudioProviderId(it); onBack() }
        }
        SettingsChoice.APPROVAL_MODE -> {
            var confirmFull by rememberSaveable { mutableStateOf(false) }
            SettingsChoicePage(title, ApprovalMode.entries, host.approvalMode(), { approvalModeLabel(it) }) { mode ->
                if (mode == ApprovalMode.FULL) {
                    confirmFull = true
                } else {
                    host.setApprovalMode(mode)
                    onBack()
                }
            }
            if (confirmFull) {
                AlertDialog(
                    onDismissRequest = { confirmFull = false },
                    title = { Text("启用全部权限") },
                    text = { Text("模型调用的删除、覆盖、外部分享、云端上传等工具将不再弹出应用内审批。文件边界、回收站保留、云配额及Android系统授权仍生效。可随时在这里改回。") },
                    confirmButton = {
                        TextButton(onClick = {
                            host.setApprovalMode(ApprovalMode.FULL)
                            confirmFull = false
                            onBack()
                        }) { Text("启用全部权限") }
                    },
                    dismissButton = { TextButton(onClick = { confirmFull = false }) { Text(stringResource(R.string.common_cancel)) } },
                )
            }
        }
        SettingsChoice.PARSE_ROUTE -> SettingsChoicePage(title, ParsingRouteLabels.keys.toList(), host.route,
            { ParsingRouteLabels.getValue(it) }) { host.route = it; onBack() }
        SettingsChoice.PROMPT_MODE -> SettingsChoicePage(title, PromptMode.entries, PromptMode.fromStorage(settings.promptMode),
            { promptModeLabel(it) }) { viewModel.setPromptMode(it); onBack() }
    }
}

@Composable
internal fun <T> SettingsChoicePage(
    title: String,
    options: List<T>,
    selected: T?,
    optionLabel: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    GroupedList(Modifier.selectableGroup()) {
        item {
            GroupedSection(header = title) {
                if (options.isEmpty()) row { Text(stringResource(R.string.settings_p1_no_choices), Modifier.padding(Tokens.spaceLg)) }
                options.forEachIndexed { index, option ->
                    row { SettingsChoiceRow(optionLabel(option), option == selected, tag = "choice-$index") { onSelect(option) } }
                }
            }
        }
    }
}

@Composable
internal fun SettingsChoiceRow(title: String, selected: Boolean, tag: String = title, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = Tokens.minTouchTarget).testTag(tag)
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
    ) {
        LocalSettingsRowIcon.current?.invoke(title, tag)?.let { SettingsRowIcon(it) }
        Text(title, Modifier.weight(1f), style = AppType.Body)
        if (selected) Icon(AppIcons.Check, contentDescription = null, modifier = Modifier.size(Tokens.iconSm), tint = MaterialTheme.colorScheme.primary)
    }
}
