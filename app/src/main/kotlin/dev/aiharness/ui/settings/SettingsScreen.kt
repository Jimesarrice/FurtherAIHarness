package dev.aiharness.ui.settings

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.BuildConfig
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.core.ui.components.LocalSettingsRowIcon
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.components.SettingsIcon
import dev.aiharness.core.ui.components.SettingsRowGlyph
import dev.aiharness.core.ui.components.ValueRow
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.LocalLiquidGlassEnabled
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.ui.theme.liquidGlass
import dev.aiharness.device.CapabilityBroker
import dev.aiharness.navigation.DIAGNOSTICS_CATEGORY
import dev.aiharness.navigation.Destination
import dev.aiharness.navigation.settingsRouteAvailable
import dev.aiharness.ui.device.DeviceViewModel

private val DEEPSEEK_SKILLS = listOf(
    "deepseek_search", "deepseek_fetch", "deepseek_ocr", "deepseek_file_analyze",
    "deepseek_files", "deepseek_file_delete", "deepseek_balance", "deepseek_models",
)
private val HOST_TOOLS = listOf(
    "file_read", "file_write", "file_list", "file_search", "view_image", "script_register", "script_list", "script_remove",
    "termux_status", "termux_run", "termux_cancel", "apk_toolchain_status", "apk_project_create", "apk_project_file",
    "apk_test", "apk_build", "apk_install", "apk_app_status", "apk_run",
)

@Composable
internal fun settingsCategoryTitle(id: String?): String? =
    SettingsIndex.category(if (id == "local-models") "local-chat" else id)?.let { stringResource(it.title) }

internal fun settingsCategoryRoute(id: String): String = SettingsIndex.category(id)?.route ?: "settings/$id"

@Composable
internal fun SettingsScreen(onNavigate: (String) -> Unit, capabilities: CapabilityBroker?, viewModel: SettingsViewModel) {
    val deepSeekConfigured by viewModel.deepSeekConfigured.collectAsStateWithLifecycle()
    val checklist = rememberSetupChecklist(viewModel.hostTools, capabilities)
    SettingsHome(onNavigate, BuildConfig.SIDELOAD, deepSeekConfigured, checklist.pendingLabel())
}

@Composable
internal fun SettingsHome(
    onNavigate: (String) -> Unit,
    sideload: Boolean,
    deepSeekConfigured: Boolean,
    pendingLabel: String,
    modifier: Modifier = Modifier,
    debug: Boolean = BuildConfig.DEBUG,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val resources = LocalResources.current
    val results = remember(query, sideload, deepSeekConfigured, debug, resources, LocalConfiguration.current) {
        SettingsIndex.search(query, sideload, deepSeekConfigured, debug, resources::getString)
    }
    CompositionLocalProvider(LocalSettingsRowIcon provides { _, tag -> SettingsIndex.homeIcon(tag) }) {
        GroupedList(modifier) {
            item("title") {
                Text(
                    stringResource(Destination.SETTINGS.labelRes),
                    modifier = Modifier.semantics { heading() },
                    style = AppType.LargeTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = AppTheme.extendedColors.label,
                )
            }
            item("search") { SettingsSearchField(query, onChange = { query = it }) }
            if (query.isBlank()) {
                item("setup") {
                    GroupedSection {
                        row {
                            NavRow(stringResource(SettingsIndex.setup.title), pendingLabel, tag = "settings-setup") {
                                onNavigate(SettingsIndex.setup.route)
                            }
                        }
                    }
                }
                SettingsIndex.groups.forEach { group ->
                    val categories = group.categories.filter { it.visibility.allows(sideload, deepSeekConfigured, debug) }
                    if (categories.isNotEmpty()) {
                        item(group.id) {
                            GroupedSection(header = stringResource(group.title)) {
                                categories.forEach { category ->
                                    row {
                                        NavRow(stringResource(category.title), tag = "settings-${category.id}") {
                                            onNavigate(category.route)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (results.isEmpty()) {
                item { Text(stringResource(R.string.settings_p1_search_empty), style = AppType.Body, color = AppTheme.extendedColors.secondaryLabel) }
            } else {
                results.groupBy { it.categoryId }.forEach { (categoryId, entries) ->
                    val category = checkNotNull(SettingsIndex.category(categoryId))
                    item(categoryId) {
                        GroupedSection(header = stringResource(category.title)) {
                            entries.forEach { setting ->
                                row {
                                    val displayTitle = setting.titleRes?.let { stringResource(it) } ?: setting.title
                                    val displaySubtitle = setting.locationNoteRes?.let { stringResource(it) }
                                    NavRow(displayTitle, subtitle = displaySubtitle, tag = "setting-${setting.id}") {
                                        onNavigate(SettingsIndex.routeFor(setting))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSearchField(query: String, onChange: (String) -> Unit) {
    val label = stringResource(R.string.settings_p1_search)
    val shape = MaterialTheme.shapes.medium
    val glass = LocalLiquidGlassEnabled.current
    val colors = AppTheme.extendedColors
    val glassModifier = if (glass) Modifier.liquidGlass(shape) else Modifier
    val container = if (glass) Color.Transparent else MaterialTheme.colorScheme.surfaceContainer
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        placeholder = { Text(label, style = AppType.Callout) },
        leadingIcon = { SettingsRowGlyph(SettingsIcon.Search, Modifier.size(20.dp)) },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onChange("") }) {
                    Icon(AppIcons.Close, contentDescription = stringResource(R.string.settings_p1_clear_search))
                }
            }
        } else null,
        singleLine = true,
        textStyle = AppType.Body,
        shape = shape,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = container,
            unfocusedContainerColor = container,
            focusedTextColor = colors.label,
            unfocusedTextColor = colors.label,
            focusedLeadingIconColor = colors.secondaryLabel,
            unfocusedLeadingIconColor = colors.secondaryLabel,
            focusedPlaceholderColor = colors.secondaryLabel,
            unfocusedPlaceholderColor = colors.secondaryLabel,
            unfocusedBorderColor = if (glass) Color.Transparent else colors.separator,
        ),
        modifier = Modifier.fillMaxWidth().then(glassModifier).testTag("settings-search")
            .semantics { contentDescription = label },
    )
}

@Composable
internal fun SettingsRowAppearance(categoryId: String, content: @Composable () -> Unit) {
    val resources = LocalResources.current
    val icon = SettingsIndex.category(categoryId)?.icon ?: SettingsIcon.Sliders
    val byTitle = remember(categoryId, resources, LocalConfiguration.current) {
        SettingsIndex.items.filter { it.categoryId == categoryId }.buildTitleIcons(resources::getString)
    }
    CompositionLocalProvider(LocalSettingsRowIcon provides { title, tag ->
        SettingsIndex.item(tag.removePrefix("setting-"))?.let(SettingsIndex::iconFor)
            ?: byTitle[title]
            ?: icon
    }, content = content)
}

private fun List<SettingsItem>.buildTitleIcons(resolve: (Int) -> String): Map<String, SettingsIcon> = buildMap {
    for (setting in this@buildTitleIcons) {
        val icon = SettingsIndex.iconFor(setting)
        put(setting.title, icon)
        setting.titleRes?.let { put(resolve(it), icon) }
    }
}

/** Device and local-model pages intentionally share the selected self-test model. */
@Composable
internal fun deviceSettingsViewModel(): DeviceViewModel = hiltViewModel(
    viewModelStoreOwner = checkNotNull(LocalActivity.current as? ComponentActivity),
)

@Composable
internal fun SettingsCategoryScreen(
    categoryId: String?,
    onNavigate: (String) -> Unit,
    capabilities: CapabilityBroker?,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    if (!settingsRouteAvailable(Destination.SETTINGS_CATEGORY, categoryId)) return
    val category = SettingsIndex.category(categoryId) ?: return
    SettingsRowAppearance(category.id) {
        SettingsCategoryContent(category, onNavigate, capabilities, viewModel)
    }
}

@Composable
private fun SettingsCategoryContent(
    category: SettingsCategory,
    onNavigate: (String) -> Unit,
    capabilities: CapabilityBroker?,
    viewModel: SettingsViewModel,
) {
    if (category.id == "storage-space") {
        StorageManagementScreen(onNavigate)
        return
    }
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val host = viewModel.hostTools
    val navigateChoice: (SettingsChoice) -> Unit = { onNavigate(it.route) }
    if (category.id == "trash") {
        UnifiedTrashScreen()
        return
    }
    if (category.id == "local-models" || category.id == "local-chat") {
        LocalModelsScreen(viewModel = deviceSettingsViewModel(), onNavigate = onNavigate)
        return
    }
    GroupedList {
        // Keep launchers and editor state alive even when their section scrolls out of view.
        item(category.id) {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceXl)) {
                when (category.id) {
                    "setup" -> SetupChecklistSection(host, capabilities, open = onNavigate)
                    "providers", "assistants" -> GroupedSection {
                        row { NavRow(stringResource(category.title)) { onNavigate(category.route) } }
                    }
                    "deepseek" -> DeepSeekSettings(viewModel, onNavigate)
                    "chat" -> {
                        ContextSettingsSection(settings, viewModel, navigateChoice)
                        GroupedSection { row { NavRow(stringResource(R.string.s7_local_chat_settings)) { onNavigate("settings/local-models") } } }
                    }
                    "appearance" -> AppearanceSettings(settings, viewModel, navigateChoice)
                    "voice" -> {
                        VoiceSettingsSection(settings, viewModel, navigateChoice, onNavigate)
                        MeetingSpeechModelSections(onNavigate)
                        PrivacyLink(onNavigate)
                    }
                    "media" -> {
                        MediaSettingsSection()
                        PrivacyLink(onNavigate)
                    }
                    "local-image" -> LocalImageSettingsSection(onNavigate)
                    "interpret" -> {
                        dev.aiharness.ui.interpret.InterpretSettingsSection()
                        val speechAssets = viewModel.speechAssets
                        GroupedSection {
                            row {
                                ModelDownloadLink(dev.aiharness.device.SpeechAssets.ModelPack.VAD.target, onNavigate,
                                    stringResource(R.string.s7_model_vad), speechPackReady(speechAssets, dev.aiharness.device.SpeechAssets.ModelPack.VAD))
                            }
                            row {
                                ModelDownloadLink(dev.aiharness.device.SpeechAssets.ModelPack.SENSEVOICE.target, onNavigate,
                                    stringResource(R.string.s7_model_sensevoice), speechPackReady(speechAssets, dev.aiharness.device.SpeechAssets.ModelPack.SENSEVOICE))
                            }
                            row { NavRow(stringResource(R.string.s7_model_downloads)) { onNavigate(MODEL_DOWNLOADS_ROUTE) } }
                        }
                        PrivacyLink(onNavigate)
                    }
                    "tools" -> ToolApprovalSection(host, navigateChoice)
                    "privacy" -> PrivacySettingsSection(settings, viewModel, navigateChoice)
                    "permissions" -> capabilities?.let { CapabilitySection(it) }
                    "ocr" -> OcrSettingsSection(viewModel.speechAssets, onNavigate) { onNavigate(Destination.OCR_REVIEW.route) }
                    "storage" -> {
                        GroupedSection {
                            row { NavRow(stringResource(R.string.s7_storage_space_title)) { onNavigate(STORAGE_SPACE_ROUTE) } }
                        }
                        StorageSettingsSection()
                        FileWorkspaceSettingsSection(capabilities, host) { onNavigate(UNIFIED_TRASH_ROUTE) }
                        SemanticIndexSection(host, viewModel.speechAssets, onNavigate)
                    }
                    "development" -> DevelopmentSettingsSection(host, onNavigate)
                    "advanced" -> PromptModeSection(
                        settings, viewModel,
                        dev.aiharness.feature.assistants.ASSISTANT_TOOLS + DEEPSEEK_SKILLS + HOST_TOOLS +
                            listOf(dev.aiharness.core.session.TASK_LIST_TOOL_NAME) + host.scripts.list().map { it.name },
                        navigateChoice,
                    )
                    DIAGNOSTICS_CATEGORY -> {
                        GroupedSection(stringResource(R.string.settings_hardware_diagnostics)) {
                            row { NavRow(stringResource(Destination.DEVICE.labelRes)) { onNavigate(Destination.DEVICE.route) } }
                            row { NavRow(stringResource(R.string.ds_gallery_title)) { onNavigate(Destination.COMPONENT_GALLERY.route) } }
                        }
                        DiagnosticsSettingsSection(host)
                    }
                    "about" -> AboutSettings()
                }
            }
        }
    }
}

@Composable
internal fun DefaultAssistantHeader(viewModel: SettingsViewModel, onNavigate: (String) -> Unit) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val assistants by viewModel.assistants.collectAsStateWithLifecycle()
    GroupedSection {
        row {
            NavRow(
                stringResource(R.string.settings_default_assistant),
                assistants.firstOrNull { it.id == settings.defaultAssistantId }?.name
                    ?: stringResource(R.string.settings_default_assistant_none),
            ) { onNavigate(SettingsChoice.DEFAULT_ASSISTANT.route) }
        }
    }
}

@Composable
private fun DeepSeekSettings(viewModel: SettingsViewModel, open: (String) -> Unit) {
    val configured by viewModel.deepSeekConfigured.collectAsStateWithLifecycle()
    if (!configured) return
    GroupedSection {
        row { NavRow(stringResource(R.string.nav_deepseek_tools)) { open(Destination.DEEPSEEK_TOOLS.route) } }
    }
    PrivacyLink(open)
}

@Composable
private fun AppearanceSettings(settings: AppSettings, viewModel: SettingsViewModel, choose: (SettingsChoice) -> Unit) {
    val dynamicHint = if (viewModel.dynamicColorSupported) R.string.settings_dynamic_color_summary else R.string.settings_dynamic_color_unavailable
    GroupedSection(footer = stringResource(R.string.settings_liquid_glass_summary)) {
        row {
            GroupedSwitchRow(
                stringResource(R.string.settings_liquid_glass),
                settings.liquidGlassEnabled,
                viewModel::setLiquidGlassEnabled,
                tag = "setting-liquid-glass",
                glassStyle = true,
            )
        }
    }
    GroupedSection(stringResource(R.string.settings_interface), stringResource(dynamicHint)) {
        row {
            NavRow(stringResource(R.string.settings_theme), stringResource(ThemeMode.fromStorage(settings.themeMode).labelRes())) {
                choose(SettingsChoice.THEME)
            }
        }
        row {
            GroupedSwitchRow(stringResource(R.string.settings_dynamic_color), settings.dynamicColor, viewModel::setDynamicColor,
                enabled = viewModel.dynamicColorSupported)
        }
        row {
            NavRow(stringResource(R.string.settings_language), stringResource(settings.languageEnum.labelRes())) {
                choose(SettingsChoice.LANGUAGE)
            }
        }
        row { ValueRow(stringResource(R.string.settings_p1_reduce_motion), stringResource(R.string.settings_p1_follow_system_motion)) }
        row { GroupedSwitchRow(stringResource(R.string.settings_chat_pet), settings.chatPetEnabled, viewModel::setChatPetEnabled) }
    }
    GroupedSection(stringResource(R.string.settings_glow), stringResource(R.string.settings_glow_hint)) {
        row { GroupedSwitchRow(stringResource(R.string.settings_run_glow), settings.runGlowEnabled, viewModel::setRunGlowEnabled) }
        if (settings.runGlowEnabled) {
            row { NavRow(stringResource(R.string.settings_glow_intensity), RunGlowIntensityLabels[settings.runGlowIntensity]?.let { stringResource(it) }) { choose(SettingsChoice.GLOW_INTENSITY) } }
        }
        row { GroupedSwitchRow(stringResource(R.string.settings_home_glow), settings.homeTouchGlowEnabled, viewModel::setHomeTouchGlowEnabled) }
    }
}

@Composable
internal fun AboutSettings() {
    var showAgreement by rememberSaveable { mutableStateOf(false) }
    GroupedSection(stringResource(R.string.settings_p1_about)) {
        row {
            val edition = stringResource(if (BuildConfig.SIDELOAD) R.string.settings_edition_sideload else R.string.settings_edition_play)
            ValueRow(stringResource(R.string.settings_p1_version), "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · $edition")
        }
        row { ValueRow(stringResource(R.string.settings_project_rightsholder), stringResource(R.string.settings_author_value)) }
        row { ValueRow(stringResource(R.string.settings_project), stringResource(R.string.settings_project_value)) }
        row { ValueRow(stringResource(R.string.settings_project_license), stringResource(R.string.settings_project_license_value)) }
        row { NavRow(stringResource(R.string.agreement_open)) { showAgreement = true } }
    }
    ModelLicensesSection()
    if (showAgreement) dev.aiharness.ui.UsageAgreementSheet { showAgreement = false }
}
