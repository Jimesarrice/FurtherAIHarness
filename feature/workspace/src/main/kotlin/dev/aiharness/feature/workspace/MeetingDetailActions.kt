package dev.aiharness.feature.workspace

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.MeetingButton
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.icons.MeetingIcons
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class MeetingDetailAvailability(
    val hasTranscript: Boolean,
    val canSummarize: Boolean,
    val canReadAloud: Boolean,
    val canExtract: Boolean,
    val canAddToCalendar: Boolean,
)

internal fun MeetingDetailUiState.availability(): MeetingDetailAvailability {
    val hasTranscript = !meeting?.transcript.isNullOrBlank()
    val snapshotMatches = actions.snapshot?.let { snapshot ->
        meeting != null && snapshot.source.meetingId == meeting.id && snapshot.transcript == meeting.transcript &&
            snapshot.source == actions.result?.source
    } == true
    val candidateReady = actions.phase == MeetingActionPhase.PREVIEW && snapshotMatches &&
        actions.result?.candidates?.any { it.kind == MeetingActionKind.SCHEDULE } == true
    val editorOpen = meetingTodos.editor != null || meetingTodos.opening || meetingSchedule.hasEditor
    return MeetingDetailAvailability(
        hasTranscript = hasTranscript,
        canSummarize = hasTranscript && !generating && !deleting,
        canReadAloud = (hasTranscript || summary.isNotBlank()) && !speaking && ttsAudio == null && !deleting,
        canExtract = hasTranscript && !editorOpen && !deleting && actions.phase !in setOf(
            MeetingActionPhase.PREPARING, MeetingActionPhase.CONFIRM, MeetingActionPhase.RUNNING,
        ),
        canAddToCalendar = hasTranscript && !deleting && candidateReady && !meetingSchedule.sourceUnavailable,
    )
}

@Composable
internal fun MeetingDetailButtons(
    state: MeetingDetailUiState,
    onTranscript: () -> Unit,
    onSummary: () -> Unit,
    onActions: () -> Unit,
    onCalendar: () -> Unit,
    onAsk: (() -> Unit)?,
    onExport: (() -> Unit)?,
    onShare: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    val available = state.availability()
    val textReady = available.hasTranscript && !state.deleting
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
            MeetingButton(stringResource(R.string.meetings_transcript), MeetingIcons.Transcript, onTranscript,
                Modifier.testTag("meeting-detail-transcript"), enabled = textReady)
            MeetingButton(stringResource(R.string.meetings_summary), AppIcons.Assistant, onSummary,
                Modifier.testTag("meeting-detail-summary"), enabled = textReady || state.summary.isNotBlank())
            MeetingButton(stringResource(CoreR.string.s7_meeting_action_items), MeetingIcons.Checklist, onActions,
                Modifier.testTag("meeting-detail-actions"), enabled = textReady)
            MeetingButton(stringResource(CoreR.string.s7_meeting_calendar), MeetingIcons.Calendar, onCalendar,
                Modifier.testTag("meeting-detail-calendar"), enabled = available.canAddToCalendar)
            if (onAsk != null) MeetingButton(stringResource(CoreR.string.s7_meeting_ask), AppIcons.Chat, onAsk, enabled = textReady)
            if (onExport != null) MeetingButton(stringResource(CoreR.string.s7_meeting_export), MeetingIcons.Export, onExport, enabled = textReady)
            if (onShare != null) MeetingButton(stringResource(CoreR.string.s7_meeting_share), AppIcons.Share, onShare, enabled = textReady)
            if (onDelete != null) MeetingButton(stringResource(R.string.workspace_delete), AppIcons.Delete, onDelete,
                enabled = state.meeting != null && !state.deleting && !state.generating && !state.speaking && state.ttsAudio == null)
        }
        val reason = when {
            state.deleting -> CoreR.string.s7_meeting_busy
            !textReady -> CoreR.string.s7_meeting_no_transcript
            !available.canAddToCalendar && state.meetingSchedule.sourceUnavailable -> R.string.meeting_schedule_source_changed
            !available.canAddToCalendar && state.actions.phase == MeetingActionPhase.PREVIEW -> CoreR.string.s7_meeting_calendar_none
            !available.canAddToCalendar -> CoreR.string.s7_meeting_calendar_empty
            else -> null
        }
        reason?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
    }
}

/** Only meeting text is exported or shared; original audio stays behind its playback gate. */
@Composable
internal fun MeetingTransferActions(meeting: MeetingView?, content: @Composable (() -> Unit, () -> Unit) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showFormats by rememberSaveable { mutableStateOf(false) }
    val current by rememberUpdatedState(meeting)
    val successText = stringResource(R.string.document_export_success)
    val failText = stringResource(R.string.document_export_failed)
    val shareFailed = stringResource(CoreR.string.s7_meeting_share_failed)
    val summaryHeading = stringResource(R.string.meetings_summary)
    val transcriptHeading = stringResource(R.string.meetings_transcript)
    fun MeetingView.markdown() = buildString {
        appendLine("# $title")
        appendLine()
        if (summary.isNotBlank()) {
            appendLine("## $summaryHeading")
            appendLine()
            appendLine(summary)
            appendLine()
        }
        appendLine("## $transcriptHeading")
        appendLine()
        append(transcript)
    }
    fun write(uri: Uri?, bytes: (MeetingView, String) -> ByteArray) {
        val snapshot = current ?: return
        if (uri == null) return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val generated = bytes(snapshot, snapshot.markdown())
                    context.contentResolver.openOutputStream(uri)?.use { it.write(generated) }
                        ?: error("Cannot open export destination")
                }.isSuccess
            }
            Toast.makeText(context, if (ok) successText else failText, Toast.LENGTH_SHORT).show()
        }
    }
    val md = rememberLauncherForActivityResult(CreateDocument("text/markdown")) { uri ->
        write(uri) { _, text -> text.toByteArray(Charsets.UTF_8) }
    }
    val docx = rememberLauncherForActivityResult(CreateDocument("application/vnd.openxmlformats-officedocument.wordprocessingml.document")) { uri ->
        write(uri) { _, text -> SimpleDocxWriter.write(text) }
    }
    val pdf = rememberLauncherForActivityResult(CreateDocument("application/pdf")) { uri ->
        write(uri) { snapshot, text -> SimplePdfWriter.write(snapshot.title, text) }
    }
    val shareLabel = stringResource(CoreR.string.s7_meeting_share)
    content({ showFormats = true }, {
        current?.let { snapshot ->
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, snapshot.title)
                .putExtra(Intent.EXTRA_TEXT, snapshot.markdown())
            runCatching { context.startActivity(Intent.createChooser(intent, shareLabel)) }
                .onFailure { Toast.makeText(context, shareFailed, Toast.LENGTH_SHORT).show() }
        }
    })
    if (showFormats && meeting != null) {
        AppSheet(onDismissRequest = { showFormats = false }, title = stringResource(CoreR.string.s7_meeting_export)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                val base = meeting.title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(96).trim().ifBlank { "meeting" }
                listOf(DocumentExport.MD to md, DocumentExport.DOCX to docx, DocumentExport.PDF to pdf).forEach { (format, launcher) ->
                    MeetingButton(stringResource(format.label), MeetingIcons.Export, {
                        showFormats = false
                        launcher.launch("$base.${format.extension}")
                    }, Modifier.fillMaxWidth().padding(vertical = Tokens.spaceXs))
                }
            }
        }
    }
}

@Composable
internal fun MeetingDeleteConfirmation(meeting: MeetingView?, onDismiss: () -> Unit, onDelete: () -> Unit) {
    if (meeting == null) return
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.meetings_delete_title)) },
        text = { Text(stringResource(R.string.meetings_delete_message, meeting.title)) },
        confirmButton = { TextButton(onClick = onDelete) { Text(stringResource(R.string.workspace_delete)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(CoreR.string.common_cancel)) } },
    )
}
