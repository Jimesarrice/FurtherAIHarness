package dev.aiharness.ui.interpret

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import dev.aiharness.core.ui.R
import dev.aiharness.core.workspace.WorkspaceDoc
import dev.aiharness.feature.workspace.DocumentScreen
import javax.inject.Inject
import kotlinx.coroutines.CancellationException

internal fun isInterpretRecording(doc: WorkspaceDoc, expectedId: String): Boolean = doc.id == expectedId &&
    doc.id.startsWith("meeting-") && doc.title.startsWith("同声传译 ") && doc.content.lineSequence().firstOrNull() == "# 同声传译记录"

@HiltViewModel
internal class RecordingPreviewViewModel @Inject constructor(private val workspace: RoomWorkspaceStore) : ViewModel() {
    suspend fun read(id: String) = workspace.readDoc(id)?.takeIf { it.id == id }
}

/** Ordinary documents still use their editor. S9-a records open as plain text with no remote or share actions. */
@Composable
internal fun WorkspaceDocumentRoute(documentId: String) {
    if (!documentId.startsWith("meeting-")) {
        DocumentScreen(documentId)
        return
    }
    val vm: RecordingPreviewViewModel = hiltViewModel()
    var loading by remember(documentId) { mutableStateOf(true) }
    var doc by remember(documentId) { mutableStateOf<WorkspaceDoc?>(null) }
    LaunchedEffect(documentId, vm) {
        doc = try { vm.read(documentId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        loading = false
    }
    val result = doc
    when {
        loading -> Text(stringResource(R.string.interpret_loading_record), Modifier.padding(20.dp))
        result == null -> Text(stringResource(R.string.interpret_record_unavailable), Modifier.padding(20.dp))
        isInterpretRecording(result, documentId) -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
            Text(stringResource(R.string.interpret_local_record_only), style = MaterialTheme.typography.labelLarge)
            Text(result.content, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium)
        }
        else -> DocumentScreen(documentId)
    }
}
