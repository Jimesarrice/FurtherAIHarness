package dev.aiharness.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.aiharness.core.engine.TodoToolNames
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

/**
 * 工具调用确认卡片。
 *
 * 对 todo 写操作，把 [ApprovalPrompt.argumentsJson]（即 approvalSummary 格式化的 `key = value` 文本）
 * 解析成字段行逐条展示，标题、备注、截止时间等字段一目了然。其他工具退回原始文本展示。
 *
 * 只展示和确认，不支持在卡片内修改字段（修改后重发留到后续阶段）。
 */
@Composable
internal fun ToolApprovalCard(
    prompt: ApprovalPrompt,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    val isTodoWrite = remember(prompt) { prompt.toolName in TodoToolNames.writes }
    if (isTodoWrite) {
        TodoWriteCard(prompt, onAllow, onDeny)
    } else {
        GenericApprovalDialog(prompt, onAllow, onDeny)
    }
}

@Composable
private fun TodoWriteCard(
    prompt: ApprovalPrompt,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    // approvalSummary produces "key = value\n..." lines (plus an optional trailing note).
    val rows = remember(prompt.argumentsJson) { parseSummaryRows(prompt.argumentsJson) }
    val toolLabel = remember(prompt.toolName) { todoToolLabel(prompt.toolName) }

    Dialog(onDismissRequest = onDeny) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = AppTheme.extendedColors.groupedCell,
            tonalElevation = 2.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                // Header
                Column(Modifier.padding(horizontal = Tokens.spaceXl, vertical = Tokens.spaceLg)) {
                    Text(
                        text = stringResource(R.string.chat_approval_title),
                        style = AppType.Title2,
                        color = AppTheme.extendedColors.label,
                    )
                    Text(
                        text = toolLabel,
                        style = AppType.Subhead,
                        color = AppTheme.extendedColors.secondaryLabel,
                    )
                }
                HorizontalDivider()
                // Field rows
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = Tokens.spaceXl, vertical = Tokens.spaceMd),
                    verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
                ) {
                    rows.forEach { (key, value) ->
                        FieldRow(key = key, value = value)
                    }
                }
                HorizontalDivider()
                // Buttons
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceSm, vertical = Tokens.spaceXs),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDeny) {
                        Text(stringResource(R.string.chat_deny), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    AppButton(stringResource(R.string.chat_allow), onAllow, AppButtonStyle.Filled)
                }
            }
        }
    }
}

@Composable
private fun FieldRow(key: String, value: String) {
    val labelKey = todoFieldLabel(key)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = labelKey,
            style = AppType.Footnote,
            color = AppTheme.extendedColors.secondaryLabel,
            modifier = Modifier.weight(0.35f),
        )
        Text(
            text = value,
            style = AppType.Body,
            color = AppTheme.extendedColors.label,
            modifier = Modifier.weight(0.65f),
        )
    }
}

/** Falls back to the existing AlertDialog for non-todo tools. */
@Composable
private fun GenericApprovalDialog(
    prompt: ApprovalPrompt,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        containerColor = MaterialTheme.colorScheme.surface,
        onDismissRequest = onDeny,
        title = {
            Text(
                when (prompt.kind) {
                    ApprovalKind.LOCAL_CONTENT -> stringResource(dev.aiharness.core.ui.R.string.s7_privacy_approval_title)
                    ApprovalKind.MEETING_ACTION -> "审阅会议行动项候选"
                    else -> stringResource(R.string.chat_approval_title)
                },
            )
        },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            ) {
                if (prompt.kind == ApprovalKind.TOOL) {
                    Text(stringResource(R.string.chat_approval_message, prompt.toolName))
                }
                Text(
                    // The gate prefixes the risk level (e.g. "L2"); people only need the summary.
                    text = prompt.argumentsJson.replaceFirst(Regex("^L\\d+\n"), ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onAllow) { Text(stringResource(R.string.chat_allow)) }
        },
        dismissButton = {
            TextButton(onClick = onDeny) { Text(stringResource(R.string.chat_deny)) }
        },
    )
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

/**
 * Parse "key = value\n..." summary lines produced by [TodoTools.approvalSummary].
 * Lines that don't contain " = " are shown as a continuation note under the last field.
 */
internal fun parseSummaryRows(text: String): List<Pair<String, String>> {
    val result = mutableListOf<Pair<String, String>>()
    for (line in text.lines()) {
        val eq = line.indexOf(" = ")
        if (eq >= 0) {
            result += line.substring(0, eq).trim() to line.substring(eq + 3).trim()
        } else if (line.isNotBlank() && result.isNotEmpty()) {
            // Append note lines to the last field's value.
            val (k, v) = result.last()
            result[result.lastIndex] = k to "$v\n${line.trim()}"
        } else if (line.isNotBlank()) {
            result += "note" to line.trim()
        }
    }
    return result
}

private fun todoToolLabel(toolName: String): String = when (toolName) {
    TodoToolNames.CREATE   -> "新建待办"
    TodoToolNames.UPDATE   -> "修改待办"
    TodoToolNames.COMPLETE -> "完成待办"
    TodoToolNames.DELETE   -> "删除待办"
    TodoToolNames.UNDO     -> "撤销操作"
    else                   -> toolName
}

private fun todoFieldLabel(key: String): String = when (key) {
    "title"             -> "标题"
    "note"              -> "备注"
    "due_at"            -> "截止时间"
    "priority"          -> "优先级"
    "tags"              -> "标签"
    "source"            -> "来源"
    "subtasks"          -> "子任务"
    "recurrence_rule"   -> "重复规则"
    "todo_id"           -> "待办 ID"
    "version"           -> "版本"
    "undo_token"        -> "令牌"
    "scope"             -> "范围"
    else                -> key
}
