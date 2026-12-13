package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.LocalLiquidGlassEnabled
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.Motion
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.ui.theme.liquidGlass
import kotlin.math.roundToInt

/** 页面骨架；将内容内边距传给滚动容器，以免内容被顶栏遮挡。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScaffold(
    title: String,
    largeTitle: Boolean = true,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
    contentWindowInsets: WindowInsets = ScaffoldDefaults.contentWindowInsets,
    titleLeading: (@Composable () -> Unit)? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    val scrollBehavior = when {
        !largeTitle -> TopAppBarDefaults.pinnedScrollBehavior()
        LocalReducedMotion.current -> TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
            snapAnimationSpec = null,
            flingAnimationSpec = null,
        )
        else -> TopAppBarDefaults.exitUntilCollapsedScrollBehavior(snapAnimationSpec = Motion.springDefault())
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = AppTheme.extendedColors.groupedBackground,
        contentColor = AppTheme.extendedColors.label,
        contentWindowInsets = contentWindowInsets,
        topBar = {
            LargeTitleTopBar(title, navigationIcon, actions, scrollBehavior, largeTitle, windowInsets, titleLeading)
        },
        content = content,
    )
}

/** 可折叠的大标题顶栏；不对顶栏内容施加模糊。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LargeTitleTopBar(
    title: String,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    scrollBehavior: TopAppBarScrollBehavior? = null,
    largeTitle: Boolean = true,
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
    titleLeading: (@Composable () -> Unit)? = null,
    frostedNavigation: Boolean = false,
    containerColor: Color = AppTheme.extendedColors.groupedBackground,
) {
    val colors = AppTheme.extendedColors
    val state = scrollBehavior?.state
    val smallTitleVisible = !largeTitle || (state?.collapsedFraction ?: 0f) >= 0.5f
    val background = if (frostedNavigation && LocalLiquidGlassEnabled.current) {
        Modifier.liquidGlass(RoundedCornerShape(bottomStart = Radius.md, bottomEnd = Radius.md))
    } else Modifier.background(containerColor)

    Column(
        Modifier.fillMaxWidth()
            .then(background)
            .drawWithContent {
                drawContent()
                if (state != null && (state.collapsedFraction > 0f || state.contentOffset < 0f)) {
                    val y = size.height - 0.5f
                    drawLine(colors.separator, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                }
            }
            .windowInsetsPadding(windowInsets),
    ) {
        CenterAlignedTopAppBar(
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (smallTitleVisible) titleLeading?.invoke()
                    Text(
                        title,
                        modifier = Modifier
                            .graphicsLayer { alpha = if (smallTitleVisible) 1f else 0f }
                            .titleHeading(smallTitleVisible),
                        style = AppType.Headline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            navigationIcon = navigationIcon,
            actions = actions,
            windowInsets = WindowInsets(0),
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = Color.Transparent,
                navigationIconContentColor = colors.label,
                titleContentColor = colors.label,
                actionIconContentColor = colors.label,
            ),
        )
        if (largeTitle) {
            // 以实际文字高度为折叠范围，兼容系统字体缩放。
            Text(
                title,
                modifier = Modifier
                    .fillMaxWidth()
                    .clipToBounds()
                    .layout { measurable, constraints ->
                        val full = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                        val limit = -full.height.toFloat()
                        if (state != null && state.heightOffsetLimit != limit) {
                            val fraction = state.collapsedFraction
                            state.heightOffsetLimit = limit
                            state.heightOffset = limit * fraction
                        }
                        val offset = state?.heightOffset?.roundToInt() ?: 0
                        val height = (full.height + offset).coerceIn(constraints.minHeight, constraints.maxHeight)
                        layout(full.width, height) { full.placeRelative(0, height - full.height) }
                    }
                    .graphicsLayer { alpha = if (smallTitleVisible) 0f else 1f }
                    .titleHeading(!smallTitleVisible)
                    .padding(start = Tokens.spaceLg, end = Tokens.spaceLg, bottom = Tokens.spaceMd),
                style = AppType.LargeTitle.copy(fontWeight = FontWeight.SemiBold),
                color = colors.label,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun Modifier.titleHeading(visible: Boolean): Modifier = if (visible) {
    semantics { heading() }
} else {
    clearAndSetSemantics { hideFromAccessibility() }
}

@Preview
@Preview(uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun AppScaffoldPreview() = AiHarnessTheme {
    AppScaffold(title = stringResource(R.string.ds_gallery_title)) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            InfoRow(stringResource(R.string.ds_gallery_routing), stringResource(R.string.ds_gallery_route_details))
        }
    }
}
