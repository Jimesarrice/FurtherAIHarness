package dev.aiharness.feature.workspace

import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import dev.aiharness.core.ui.components.SegmentedControl
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

private enum class WorkspaceSegment(@StringRes val label: Int) {
    DOCUMENTS(R.string.tab_documents),
    MEETINGS(R.string.tab_meetings),
    LIBRARY(R.string.tab_library),
    PROJECTS(R.string.tab_projects),
    VIDEOS(R.string.tab_videos),
    FILES(R.string.tab_files),
}

@Composable
internal fun WorkspaceHome(
    documents: @Composable () -> Unit,
    meetings: @Composable () -> Unit,
    library: @Composable () -> Unit,
    projects: (@Composable () -> Unit)?,
    videos: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    files: (@Composable () -> Unit)? = null,
) {
    val segments = WorkspaceSegment.entries.filter {
        when (it) {
            WorkspaceSegment.FILES -> files != null
            WorkspaceSegment.PROJECTS -> projects != null
            WorkspaceSegment.VIDEOS -> videos != null
            else -> true
        }
    }
    var selectedName by rememberSaveable {
        mutableStateOf(WorkspaceSegment.DOCUMENTS.name)
    }
    // The saved identity is independent of a slot's position. A missing slot falls back to
    // Documents rather than selecting a different destination that now occupies its index.
    val selected = segments.firstOrNull { it.name == selectedName } ?: WorkspaceSegment.DOCUMENTS
    SideEffect { if (selectedName != selected.name) selectedName = selected.name }

    Column(modifier = modifier.fillMaxSize()) {
        WorkspaceSegments(
            options = segments.map { stringResource(it.label) },
            selectedIndex = segments.indexOf(selected),
            onSelect = { selectedName = segments[it].name },
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (selected) {
                WorkspaceSegment.FILES -> files?.invoke()
                WorkspaceSegment.DOCUMENTS -> documents()
                WorkspaceSegment.MEETINGS -> meetings()
                WorkspaceSegment.LIBRARY -> library()
                WorkspaceSegment.PROJECTS -> projects?.invoke()
                WorkspaceSegment.VIDEOS -> videos?.invoke()
            }
        }
    }
}

@Composable
private fun WorkspaceSegments(options: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    BoxWithConstraints(
        Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs),
    ) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val selectedStyle = AppType.Subhead.copy(fontWeight = AppType.Headline.fontWeight)
        // Match the shared control's insets; size all segments for the widest rendered label.
        val outerInsetPx = with(density) { Tokens.spaceXs.roundToPx() }
        val labelInsetsPx = with(density) { 2 * Tokens.spaceSm.roundToPx() }
        val minTargetPx = with(density) { Tokens.minTouchTarget.roundToPx() }
        val viewportPx = constraints.maxWidth
        val labelStyles = listOf(AppType.Subhead, selectedStyle)
        val widestLabelPx = options.maxOf { label ->
            labelStyles.maxOf { style ->
                measurer.measure(label, style = style, softWrap = false, maxLines = 1).size.width
            }
        }
        // If even one label needs the full viewport, allow that label to wrap rather than
        // making a segment wider than the viewport or reducing the requested font size.
        val cellPx = maxOf(minTargetPx, widestLabelPx + labelInsetsPx)
            .coerceAtMost((viewportPx - 2 * outerInsetPx).coerceAtLeast(minTargetPx))
        val controlPx = maxOf(viewportPx, 2 * outerInsetPx + options.size * cellPx)
        val scroll = rememberScrollState()
        LaunchedEffect(scroll, selectedIndex, options.size, controlPx, viewportPx) {
            // Wait for the scroll container to measure, including after restoration or resize.
            snapshotFlow { scroll.maxValue }.collect { maxScroll ->
                if (maxScroll == Int.MAX_VALUE || maxScroll == 0) return@collect
                val actualCellPx = (controlPx - 2 * outerInsetPx) / options.size
                val start = outerInsetPx + selectedIndex * actualCellPx
                val end = start + actualCellPx
                val current = scroll.value
                val target = when {
                    start < current -> start
                    end > current + viewportPx -> end - viewportPx
                    else -> current
                }
                if (target != current) scroll.scrollTo(target)
            }
        }
        SegmentedControl(
            options = options,
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            modifier = Modifier.horizontalScroll(scroll).width(with(density) { controlPx.toDp() }),
            tag = "workspace-segments",
        )
    }
}
