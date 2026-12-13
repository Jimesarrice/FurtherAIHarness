package dev.aiharness.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import dev.aiharness.core.ui.components.AppTextField as OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import dev.aiharness.core.data.settings.ContextLimit
import dev.aiharness.core.ui.R

/**
 * 上下文上限的数值输入（计划书 §4.4「滑杆 + 数值输入」的后半）。
 *
 * 只收数字、最多 7 位（上界 1048576 正好 7 位），从输入层面挡掉非法字符；
 * 越界值不报错而是钳制到边界，并在提示里说明 —— 用户填 2000000 时想要的是「尽可能大」，
 * 直接拒绝不如给他 MAX 并告诉他发生了什么。
 */
@Composable
fun ContextLimitDialog(
    current: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var text by remember { mutableStateOf(current.toString()) }
    val parsed: Int? = text.trim().toIntOrNull()
    val valid = parsed != null && parsed > 0

    AlertDialog(
        containerColor = MaterialTheme.colorScheme.surface,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_context_limit_dialog_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { input -> text = input.filter { it.isDigit() }.take(7) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.settings_context_limit)) },
                    singleLine = true,
                    isError = !valid,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { if (parsed != null && parsed > 0) onConfirm(ContextLimit.clamp(parsed)) },
                    ),
                )
                Text(
                    text = if (valid) {
                        stringResource(R.string.settings_context_limit_hint)
                    } else {
                        stringResource(R.string.settings_context_limit_invalid)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (valid) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = { if (parsed != null && parsed > 0) onConfirm(ContextLimit.clamp(parsed)) },
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}