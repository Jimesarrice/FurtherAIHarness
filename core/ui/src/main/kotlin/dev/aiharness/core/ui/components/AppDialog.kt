package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens

/** 短确认弹窗；内容过高时可滚动。 */
@Composable
fun AppDialog(
    title: String,
    text: String? = null,
    confirm: () -> Unit,
    dismiss: () -> Unit,
    confirmLabel: String = stringResource(R.string.ds_confirm),
    confirmStyle: AppButtonStyle = AppButtonStyle.Filled,
) {
    val heightPx = LocalWindowInfo.current.containerSize.height
    val maxHeight = with(LocalDensity.current) { minOf(heightPx.toDp() * 0.7f, 560.dp) }
    ConfirmationHapticEffect(Unit)
    Dialog(onDismissRequest = dismiss) {
        DialogBody(title, text, confirm, dismiss, confirmLabel, confirmStyle, Modifier.heightIn(max = maxHeight))
    }
}

@Composable
private fun DialogBody(
    title: String,
    text: String?,
    confirm: () -> Unit,
    dismiss: () -> Unit,
    confirmLabel: String,
    confirmStyle: AppButtonStyle,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.extendedColors
    Surface(
        modifier = modifier.widthIn(max = 400.dp).fillMaxWidth().testTag("app-dialog"),
        shape = RoundedCornerShape(Radius.lg),
        color = colors.groupedCell,
        contentColor = colors.label,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(Tokens.spaceXl),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
        ) {
            Text(title, Modifier.semantics { heading() }, style = AppType.Title2)
            if (text != null) Text(text, style = AppType.Body, color = colors.secondaryLabel)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm, androidx.compose.ui.Alignment.End)) {
                AppButton(stringResource(R.string.ds_cancel), dismiss, AppButtonStyle.Plain, tag = "app-dialog-dismiss")
                AppButton(confirmLabel, confirm, confirmStyle, tag = "app-dialog-confirm")
            }
        }
    }
}

@Preview(widthDp = 320)
@Preview(widthDp = 320, uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun AppDialogPreview() = AiHarnessTheme {
    DialogBody(
        stringResource(R.string.ds_gallery_delete_draft),
        stringResource(R.string.ds_gallery_delete_details),
        {}, {}, stringResource(R.string.ds_delete), AppButtonStyle.Destructive,
    )
}
