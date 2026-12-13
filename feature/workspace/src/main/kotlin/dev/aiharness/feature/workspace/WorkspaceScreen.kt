package dev.aiharness.feature.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppButton as Button
import dev.aiharness.core.ui.components.AppTextField as OutlinedTextField
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.workspace.WorkspaceDoc
import java.text.DateFormat
import java.util.Date

/** 工作区首页；应用层提供可选的文件、工程和视频分段。 */
@Composable
fun WorkspaceScreen(
    onOpenDocument: (String) -> Unit,
    onOpenMeeting: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    projects: (@Composable () -> Unit)? = null,
    videos: (@Composable () -> Unit)? = null,
    files: (@Composable () -> Unit)? = null,
) {
    WorkspaceHome(
        documents = { DocumentsTab(onOpenDocument) },
        meetings = { MeetingsTab(onOpenMeeting) },
        library = { LibraryTab() },
        projects = projects,
        videos = videos,
        modifier = modifier,
        files = files,
    )
}

@Composable
fun DocumentsTab(
    onOpenDocument: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: WorkspaceViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var pendingDelete by remember { mutableStateOf<WorkspaceDoc?>(null) }

    // 文档由 AI 工具写入时不会触发列表 Flow（WorkspaceStore.listDocs 是 suspend 查询）；
    // 每次 tab 回到前台刷新一次，避免「AI 写了文档但列表还是旧的」。
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    Column(modifier = modifier.fillMaxSize()) {
        state.error?.let {
            Text(
                text = workspaceErrorText(it),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(Tokens.spaceLg),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 页面标题由 app 顶栏统一提供，这里只放操作，避免真机上出现两个「工作区」。
            Button(onClick = viewModel::startCreate) {
                Text(stringResource(R.string.workspace_new))
            }
        }
        if (state.docs.isEmpty()) {
            Text(
                text = stringResource(R.string.workspace_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg),
            )
        } else {
            WorkspaceList(modifier = Modifier.weight(1f)) {
                items(state.docs, key = { it.id }) { doc ->
                    DocCard(
                        doc = doc,
                        onOpen = { onOpenDocument(doc.id) },
                        onDelete = { pendingDelete = doc },
                    )
                }
            }
        }
    }

    if (state.creating) {
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = viewModel::cancelCreate,
            title = { Text(stringResource(R.string.workspace_create_title)) },
            text = {
                OutlinedTextField(
                    value = state.newTitle,
                    onValueChange = viewModel::updateNewTitle,
                    label = { Text(stringResource(R.string.workspace_title_hint)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.create(onOpenDocument) }) {
                    Text(stringResource(R.string.workspace_create))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelCreate) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }

    pendingDelete?.let { doc ->
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.workspace_delete_title)) },
            text = {
                val message = stringResource(R.string.workspace_delete_message, doc.title)
                val audioNotice = if (doc.id.startsWith("meeting-")) {
                    "\n" + stringResource(R.string.workspace_delete_meeting_copy_notice)
                } else ""
                Text(message + audioNotice)
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(doc)
                    pendingDelete = null
                }) { Text(stringResource(R.string.workspace_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun DocCard(doc: WorkspaceDoc, onOpen: () -> Unit, onDelete: () -> Unit) {
    WorkspaceListCard(
        title = doc.title,
        metadata = DateFormat.getDateTimeInstance().format(Date(doc.updatedAt)),
        onOpen = onOpen,
        onDelete = onDelete,
    )
}

@Composable
internal fun workspaceErrorText(error: WorkspaceError): String = stringResource(
    when (error) {
        WorkspaceError.TITLE_REQUIRED -> R.string.workspace_error_title
        WorkspaceError.LOAD_FAILED -> R.string.workspace_error_load
        WorkspaceError.SAVE_FAILED -> R.string.workspace_error_save
    }
)
