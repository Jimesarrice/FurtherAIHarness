package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens

/** 写入前展示字段与来源，由调用方处理确认、修改和取消。 */
@Composable
fun ConfirmWriteCard(
    title: String,
    fields: List<Pair<String, String>>,
    source: String? = null,
    onConfirm: () -> Unit,
    onEdit: () -> Unit,
    onCancel: () -> Unit,
    tag: String = "confirm-write",
) {
    val colors = AppTheme.extendedColors
    Surface(
        Modifier.fillMaxWidth().testTag(tag),
        shape = RoundedCornerShape(Radius.md),
        color = colors.groupedCell,
        contentColor = colors.label,
    ) {
        Column {
            Text(title, Modifier.padding(Tokens.spaceLg).semantics { heading() }, style = AppType.Title3)
            fields.forEach { (label, value) ->
                HorizontalDivider(Modifier.padding(start = Tokens.spaceLg), thickness = Dp.Hairline, color = colors.separator)
                ValueRow(label, value)
            }
            if (source != null) {
                Text(
                    stringResource(R.string.ds_write_source, source),
                    Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
                    style = AppType.Footnote,
                    color = colors.secondaryLabel,
                )
            }
            FlowRow(
                Modifier.padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
            ) {
                AppButton(stringResource(R.string.ds_confirm), onConfirm, AppButtonStyle.Filled, tag = "$tag-confirm")
                AppButton(stringResource(R.string.ds_edit), onEdit, AppButtonStyle.Tinted, tag = "$tag-edit")
                AppButton(stringResource(R.string.ds_cancel), onCancel, AppButtonStyle.Plain, tag = "$tag-cancel")
            }
        }
    }
}

@Preview(widthDp = 356)
@Preview(widthDp = 356, uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun ConfirmWriteCardPreview() = AiHarnessTheme {
    ConfirmWriteCard(
        stringResource(R.string.ds_gallery_write_title),
        listOf(stringResource(R.string.ds_gallery_file_title) to stringResource(R.string.ds_gallery_sample_draft)),
        source = stringResource(R.string.ds_gallery_session),
        onConfirm = {}, onEdit = {}, onCancel = {},
    )
}
