package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.effects.GlowEngine
import dev.aiharness.core.ui.effects.GlowIntensity
import dev.aiharness.core.ui.effects.GlowPhase
import dev.aiharness.core.ui.effects.GlowState
import dev.aiharness.core.ui.effects.HomeTouchGlow
import dev.aiharness.core.ui.effects.RunGlowOverlay
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

/** 公共组件预览；示例操作只修改本页状态。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComponentGallery(
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
    contentWindowInsets: WindowInsets = ScaffoldDefaults.contentWindowInsets,
) {
    val routes = routeOptions()
    var route by rememberSaveable { mutableIntStateOf(RouteKind.LOCAL.ordinal) }
    var allowCloud by rememberSaveable { mutableStateOf(false) }
    var showRouteSheet by rememberSaveable { mutableStateOf(false) }
    var showDeleteDialog by rememberSaveable { mutableStateOf(false) }
    var hasDraft by rememberSaveable { mutableStateOf(true) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var glowEngine by rememberSaveable { mutableStateOf(GlowEngine.LOCAL) }
    var glowPhase by rememberSaveable { mutableStateOf(GlowPhase.STREAMING) }
    var glowIntensity by rememberSaveable { mutableStateOf(GlowIntensity.MEDIUM) }
    var thinGlow by rememberSaveable { mutableStateOf(false) }
    var glowError by rememberSaveable { mutableStateOf(false) }
    var showGlow by rememberSaveable { mutableStateOf(false) }
    val glowControls = @Composable { tag: String ->
        GalleryGlowControls(
            glowEngine, { glowEngine = it }, glowPhase, { glowPhase = it }, glowIntensity, { glowIntensity = it },
            thinGlow, { thinGlow = it }, glowError, { glowError = it }, tag,
        )
    }

    AppScaffold(
        title = stringResource(R.string.ds_gallery_title),
        windowInsets = windowInsets,
        contentWindowInsets = contentWindowInsets,
    ) { insets ->
        val direction = LocalLayoutDirection.current
        GroupedList(
            modifier = Modifier.testTag("component-gallery"),
            contentPadding = PaddingValues(
                start = insets.calculateStartPadding(direction) + Tokens.spaceLg,
                end = insets.calculateEndPadding(direction) + Tokens.spaceLg,
                top = insets.calculateTopPadding() + Tokens.spaceMd,
                bottom = insets.calculateBottomPadding() + Tokens.spaceXl,
            ),
        ) {
            item("routes") {
                Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
                    SegmentedControl(routes, route, { route = it })
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
                    ) {
                        RouteKind.entries.forEachIndexed { index, kind -> RouteChip(kind, routes[index]) }
                    }
                }
            }
            item("routing-settings") {
                GroupedSection(
                    header = stringResource(R.string.ds_gallery_routing),
                    footer = stringResource(R.string.ds_gallery_routing_footer),
                ) {
                    row {
                        NavRow(stringResource(R.string.ds_gallery_route), routes[route], tag = "gallery-route") {
                            showRouteSheet = true
                        }
                    }
                    row {
                        ValueRow(stringResource(R.string.ds_gallery_source), stringResource(R.string.ds_gallery_session))
                    }
                    row {
                        GroupedSwitchRow(
                            stringResource(R.string.ds_gallery_allow_cloud), allowCloud, { allowCloud = it },
                            tag = "gallery-cloud-switch",
                        )
                    }
                    row {
                        InfoRow(stringResource(R.string.ds_gallery_routing), stringResource(R.string.ds_gallery_route_details))
                    }
                }
            }
            item("progress") {
                GroupedSection {
                    row {
                        Row(
                            Modifier.fillMaxWidth().padding(Tokens.spaceLg),
                            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppSpinner()
                            GalleryProgressLabel(stringResource(R.string.ds_gallery_loading))
                        }
                    }
                    row { GalleryProgress(stringResource(R.string.ds_gallery_download), 0.6f) }
                    row { GalleryProgress(stringResource(R.string.ds_gallery_download_queued), null) }
                }
            }
            item("glow") {
                Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                    Text(stringResource(R.string.ds_glow_title), style = AppType.Headline)
                    glowControls("gallery-glow")
                    AppButton(
                        stringResource(R.string.ds_glow_open_demo), { showGlow = true },
                        AppButtonStyle.Filled, tag = "gallery-glow-open",
                    )
                    GalleryTouchGlow()
                }
            }
            item("draft") {
                if (hasDraft) {
                    Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
                        ConfirmWriteCard(
                            stringResource(R.string.ds_gallery_write_title),
                            listOf(stringResource(R.string.ds_gallery_file_title) to stringResource(R.string.ds_gallery_sample_draft)),
                            source = stringResource(R.string.ds_gallery_session),
                            onConfirm = { hasDraft = false },
                            onEdit = { editing = true },
                            onCancel = { hasDraft = false },
                        )
                        GroupedSection(header = stringResource(R.string.ds_gallery_draft)) {
                            row { ActionRow(stringResource(R.string.ds_edit), tag = "gallery-edit") { editing = true } }
                            row {
                                DestructiveRow(stringResource(R.string.ds_gallery_delete_draft), tag = "gallery-delete") {
                                    showDeleteDialog = true
                                }
                            }
                        }
                    }
                } else {
                    AppEmptyState(
                        AppIcons.Folder,
                        stringResource(R.string.ds_gallery_empty_title),
                        stringResource(R.string.ds_gallery_empty_message),
                        stringResource(R.string.ds_gallery_new_draft),
                        { hasDraft = true },
                    )
                }
            }
        }
    }
    if (showGlow) {
        var running by rememberSaveable { mutableStateOf(true) }
        Dialog(
            onDismissRequest = { showGlow = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                Column(
                    Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())
                        .padding(start = Tokens.spaceXl, end = Tokens.spaceXl, top = Tokens.spaceLg, bottom = 56.dp),
                    verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                ) {
                    AppButton(
                        stringResource(R.string.common_close), { showGlow = false },
                        AppButtonStyle.Plain, tag = "gallery-glow-close",
                    )
                    Text(stringResource(R.string.ds_glow_title), style = AppType.Headline)
                    glowControls("demo-glow")
                    AppButton(
                        stringResource(if (running) R.string.ds_glow_finish else R.string.ds_glow_restart),
                        { running = !running; if (running) glowError = false },
                        AppButtonStyle.Tinted, tag = "demo-glow-run",
                    )
                }
                RunGlowOverlay(
                    state = if (running) GlowState(glowEngine, glowPhase, thin = thinGlow) else null,
                    error = glowError,
                    intensity = glowIntensity,
                )
            }
        }
    }
    if (showRouteSheet) {
        AppSheet(onDismissRequest = { showRouteSheet = false }, title = stringResource(R.string.ds_gallery_choose_route)) {
            SegmentedControl(routes, route, { route = it }, tag = "gallery-sheet-route")
            AppButton(stringResource(R.string.ds_gallery_done), { showRouteSheet = false }, AppButtonStyle.Filled)
        }
    }
    if (editing) {
        AppSheet(onDismissRequest = { editing = false }, title = stringResource(R.string.ds_gallery_draft)) {
            ValueRow(stringResource(R.string.ds_gallery_file_title), stringResource(R.string.ds_gallery_sample_draft))
            AppButton(stringResource(R.string.ds_gallery_done), { editing = false }, AppButtonStyle.Filled)
        }
    }
    if (showDeleteDialog) {
        AppDialog(
            stringResource(R.string.ds_gallery_delete_draft),
            stringResource(R.string.ds_gallery_delete_details),
            confirm = { showDeleteDialog = false; hasDraft = false },
            dismiss = { showDeleteDialog = false },
            confirmLabel = stringResource(R.string.ds_delete),
            confirmStyle = AppButtonStyle.Destructive,
        )
    }
}

@Composable
private fun GalleryGlowControls(
    engine: GlowEngine,
    onEngine: (GlowEngine) -> Unit,
    phase: GlowPhase,
    onPhase: (GlowPhase) -> Unit,
    intensity: GlowIntensity,
    onIntensity: (GlowIntensity) -> Unit,
    thin: Boolean,
    onThin: (Boolean) -> Unit,
    error: Boolean,
    onError: (Boolean) -> Unit,
    tag: String,
) {
    GalleryGlowChoices(
        R.string.ds_glow_engine, "$tag-engine", engine, onEngine,
        GlowEngine.LOCAL to R.string.glow_engine_local, GlowEngine.CLOUD to R.string.glow_engine_cloud,
    )
    GalleryGlowChoices(
        R.string.ds_glow_phase, "$tag-phase", phase, onPhase,
        GlowPhase.PREPARING to R.string.ds_glow_preparing, GlowPhase.STREAMING to R.string.ds_glow_streaming,
        GlowPhase.TOOL to R.string.ds_glow_tool, GlowPhase.AWAITING_APPROVAL to R.string.ds_glow_awaiting_approval,
    )
    GalleryGlowChoices(
        R.string.ds_glow_intensity, "$tag-intensity", intensity, onIntensity,
        GlowIntensity.LOW to R.string.ds_glow_low, GlowIntensity.MEDIUM to R.string.ds_glow_medium,
        GlowIntensity.HIGH to R.string.ds_glow_high,
    )
    GroupedSection {
        row { GroupedSwitchRow(stringResource(R.string.ds_glow_thin), thin, onThin, tag = "$tag-thin") }
        row { GroupedSwitchRow(stringResource(R.string.ds_glow_error), error, onError, tag = "$tag-error") }
    }
}

@Composable
private fun <T : Enum<T>> GalleryGlowChoices(
    title: Int,
    tag: String,
    selected: T,
    onSelected: (T) -> Unit,
    vararg options: Pair<T, Int>,
) {
    Text(stringResource(title), style = AppType.Subhead)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        options.forEach { (option, label) ->
            FilterChip(
                selected = option == selected,
                onClick = { onSelected(option) },
                label = { Text(stringResource(label)) },
                modifier = Modifier.testTag("$tag-${option.name.lowercase()}"),
            )
        }
    }
}

@Composable
private fun GalleryTouchGlow() {
    var taps by rememberSaveable { mutableIntStateOf(0) }
    var text by rememberSaveable { mutableStateOf("") }
    HomeTouchGlow(
        enabled = true,
        modifier = Modifier.fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .testTag("gallery-glow-touch"),
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 220.dp).padding(Tokens.spaceLg),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        ) {
            Text(stringResource(R.string.ds_glow_touch_hint), style = AppType.Subhead)
            AppButton(
                stringResource(R.string.ds_glow_touch_button), { taps++ }, AppButtonStyle.Tinted,
                tag = "gallery-glow-touch-button",
            )
            Text(stringResource(R.string.ds_glow_touch_clicks, taps), style = AppType.Subhead)
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(stringResource(R.string.ds_glow_touch_input)) },
                modifier = Modifier.fillMaxWidth().testTag("gallery-glow-touch-input"),
                singleLine = true,
            )
        }
    }
}

@Composable
private fun GalleryProgress(label: String, progress: Float?) {
    Column(Modifier.padding(Tokens.spaceLg), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        GalleryProgressLabel(label)
        AppProgressBar(progress)
    }
}

@Composable
private fun GalleryProgressLabel(label: String) {
    Text(label, style = AppType.Subhead, color = AppTheme.extendedColors.secondaryLabel)
}

@Preview(widthDp = 390, heightDp = 844, locale = "zh-rCN")
@Preview(widthDp = 390, heightDp = 844, uiMode = UI_MODE_NIGHT_YES, locale = "zh-rCN")
@Composable
private fun ComponentGalleryPreview() = AiHarnessTheme { ComponentGallery() }
