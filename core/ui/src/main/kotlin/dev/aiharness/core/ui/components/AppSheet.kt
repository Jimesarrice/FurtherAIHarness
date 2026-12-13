package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.activity.compose.BackHandler
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens

private val SheetShape = RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet)
private val SheetMaxWidth = 640.dp

/**
 * 底部弹层；减少动效时原地显示和关闭。
 *
 * [confirmDismiss] 在返回键、点遮罩或下滑关闭前调用；返回 false 时弹层保持展开，
 * 调用方可借此先收起键盘或确认放弃未保存的内容。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSheet(
    onDismissRequest: () -> Unit,
    title: String? = null,
    confirmDismiss: (() -> Boolean)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = AppTheme.extendedColors
    val currentConfirm by rememberUpdatedState(confirmDismiss ?: { true })
    if (LocalReducedMotion.current) {
        StaticSheet({ if (currentConfirm()) onDismissRequest() }) { SheetBody(title, content) }
    } else {
        val sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            // Scrim taps and swipes consult this; Material3 1.4 Back does not, see BackHandler below.
            confirmValueChange = { it != SheetValue.Hidden || currentConfirm() },
        )
        val scope = rememberCoroutineScope()
        val currentDismiss by rememberUpdatedState(onDismissRequest)
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            modifier = Modifier.testTag("app-sheet"),
            sheetState = sheetState,
            sheetMaxWidth = SheetMaxWidth,
            shape = SheetShape,
            containerColor = colors.groupedCell,
            contentColor = colors.label,
            scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.45f),
            dragHandle = { SheetHandle() },
            properties = ModalBottomSheetProperties(shouldDismissOnBackPress = confirmDismiss == null),
        ) {
            if (confirmDismiss != null) {
                // Registered on the sheet dialog's own dispatcher.
                BackHandler {
                    if (currentConfirm()) {
                        scope.launch { sheetState.hide() }.invokeOnCompletion {
                            if (!sheetState.isVisible) currentDismiss()
                        }
                    }
                }
            }
            SheetBody(title, content)
        }
    }
}

@Composable
private fun StaticSheet(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
    val colors = AppTheme.extendedColors
    val close = stringResource(R.string.ds_cancel)
    val dismissDistance = with(LocalDensity.current) { Tokens.minTouchTarget.toPx() }
    var dragDistance by remember { mutableFloatStateOf(0f) }
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            window?.setWindowAnimations(0)
            window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Box(
                Modifier.matchParentSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.45f))
                    .clickable(onClickLabel = close, role = Role.Button, onClick = onDismissRequest)
                    .testTag("app-sheet-scrim"),
            )
            Surface(
                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .widthIn(max = SheetMaxWidth).fillMaxWidth().testTag("app-sheet")
                    .semantics { dismiss { onDismissRequest(); true } },
                shape = SheetShape,
                color = colors.groupedCell,
                contentColor = colors.label,
            ) {
                Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
                    SheetHandle(
                        Modifier.fillMaxWidth().draggable(
                            state = rememberDraggableState { delta ->
                                dragDistance = (dragDistance + delta).coerceAtLeast(0f)
                            },
                            orientation = Orientation.Vertical,
                            onDragStarted = { dragDistance = 0f },
                            onDragStopped = { if (dragDistance >= dismissDistance) onDismissRequest() },
                        ),
                    )
                    content()
                }
            }
        }
    }
}

@Composable
private fun SheetHandle(modifier: Modifier = Modifier) {
    Box(modifier.padding(vertical = Tokens.spaceLg), contentAlignment = Alignment.Center) {
        Box(Modifier.size(Tokens.spaceXxl, Tokens.spaceXs)
            .background(AppTheme.extendedColors.tertiaryLabel, RoundedCornerShape(Radius.pill)))
    }
}

@Composable
private fun SheetBody(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(start = Tokens.spaceXl, end = Tokens.spaceXl, bottom = Tokens.spaceXl),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
        content = {
            if (title != null) {
                Text(title, Modifier.semantics { heading() }, color = AppTheme.extendedColors.label, style = AppType.Title2)
            }
            content()
        },
    )
}

@Preview
@Preview(uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun AppSheetPreview() = AiHarnessTheme {
    Surface(shape = SheetShape, color = AppTheme.extendedColors.groupedCell) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            SheetHandle()
            SheetBody(stringResource(R.string.ds_gallery_choose_route)) {
                ValueRow(stringResource(R.string.ds_gallery_route), stringResource(R.string.ds_route_local))
            }
        }
    }
}
