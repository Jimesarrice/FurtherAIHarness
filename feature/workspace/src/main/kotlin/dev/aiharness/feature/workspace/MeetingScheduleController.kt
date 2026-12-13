package dev.aiharness.feature.workspace

import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingActionSource
import dev.aiharness.core.workspace.MeetingScheduleDraft
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.workspace.WorkspaceStore
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

data class MeetingScheduleCandidateId(val batch: Long, val source: MeetingActionSource, val index: Int)

data class MeetingScheduleUiState(
    val editor: MeetingScheduleEditor? = null,
    val opening: Boolean = false,
    val sourceUnavailable: Boolean = false,
) {
    val hasEditor: Boolean get() = opening || editor != null
}

/** Only reads the meeting store. A check can publish only for the request, page and batch that started it. */
internal class MeetingScheduleController(
    private val meetingId: String,
    private val readExact: suspend (String) -> MeetingView?,
    private val scope: CoroutineScope,
    private val publish: (MeetingScheduleUiState) -> Unit,
) {
    constructor(meetingId: String, store: WorkspaceStore, scope: CoroutineScope, publish: (MeetingScheduleUiState) -> Unit) :
        this(meetingId, store::readMeeting, scope, publish)

    private var preview = MeetingActionPreviewState()
    private var state = MeetingScheduleUiState()
    private var attached = false
    private var epoch = 0L
    private var check: Job? = null

    val hasEditor: Boolean get() = state.hasEditor

    fun attachPage() { attached = true }

    fun detachPage() {
        attached = false
        cancelCheck()
        set(MeetingScheduleUiState())
    }

    fun onPreview(next: MeetingActionPreviewState) {
        if (next.batchId < preview.batchId) return
        val changedBatch = next.batchId != preview.batchId || next.result !== preview.result
        preview = next
        if (!attached) return
        if (next.error == MeetingActionError.SOURCE_CHANGED && hasEditor) {
            invalidateSource()
        } else if (changedBatch || state.editor?.let { !matches(it.id) } == true) {
            cancelCheck()
            set(MeetingScheduleUiState())
        }
    }

    fun sourceLoaded(meeting: MeetingView?) {
        if (!attached || preview.phase != MeetingActionPhase.PREVIEW) return
        val bound = preview.snapshot?.source ?: return
        val current = meeting?.let { runCatching { MeetingTranscriptSnapshot.capture(it) }.getOrNull() }
        if (current?.source != bound) invalidateSource()
    }

    fun open(id: MeetingScheduleCandidateId) {
        if (!attached || hasEditor || state.sourceUnavailable || !matches(id)) return
        val batch = preview.result ?: return
        set(state.copy(opening = true))
        readCurrent(id) { current ->
            val draft = MeetingScheduleDraft.prepare(batch, id.index, current)
            set(MeetingScheduleUiState(editor = MeetingScheduleEditor(id, draft)))
        }
    }

    fun edit(field: MeetingScheduleField, value: String) = updateForm { it.edit(field, value) }

    fun chooseOffset(endpoint: MeetingScheduleDraft.Endpoint, offset: ZoneOffset) {
        val editor = editable() ?: return
        if (offset !in editor.feedback.offsets[endpoint].orEmpty()) return
        updateForm { it.withOffset(endpoint, offset) }
    }

    private fun updateForm(change: (MeetingScheduleForm) -> MeetingScheduleForm) {
        val editor = editable() ?: return
        val updated = editor.copy(form = change(editor.form))
        if (updated.form == editor.form) return
        val current = preview.snapshot ?: return
        // Editing feedback is advisory; entering the review always rereads and validates the source.
        set(state.copy(editor = updated.copy(feedback = updated.validate(current).feedback)))
    }

    fun review() {
        val editor = editable() ?: return
        set(state.copy(editor = editor.copy(busy = true)))
        readCurrent(editor.id) { current ->
            val (feedback, review) = editor.validate(current)
            set(state.copy(editor = editor.copy(
                feedback = feedback, review = review, failedReviews = editor.failedReviews + if (review == null) 1 else 0,
            )))
        }
    }

    fun requestCalendarHandoff(displayed: MeetingScheduleEditor) {
        val editor = state.editor ?: return
        val review = editor.review ?: return
        if (displayed !== editor || !attached || !matches(editor.id) || state.sourceUnavailable || editor.invalid ||
            editor.busy || editor.discardPending || editor.checkingCalendar || editor.calendarConfirmation != null) return
        set(state.copy(editor = editor.copy(
            calendarConfirmation = MeetingScheduleCalendarConfirmation(review), calendarFailure = null,
        )))
    }

    fun dismissCalendarHandoff(confirmation: MeetingScheduleCalendarConfirmation) {
        val editor = state.editor ?: return
        if (editor.calendarConfirmation === confirmation) cancelCalendarHandoff()
    }

    fun cancelCalendarHandoff() {
        val editor = state.editor ?: return
        if (!editor.checkingCalendar && editor.calendarConfirmation == null) return
        if (editor.checkingCalendar) cancelCheck()
        set(state.copy(editor = editor.copy(calendarConfirmation = null, checkingCalendar = false)))
    }

    fun confirmCalendarHandoff(
        confirmation: MeetingScheduleCalendarConfirmation,
        handoff: MeetingScheduleCalendarHandoff,
    ) {
        val editor = state.editor ?: return
        if (editor.calendarConfirmation !== confirmation) return
        if (!attached || !matches(editor.id) || state.sourceUnavailable || editor.review !== confirmation.review ||
            !handoff.isCurrentPage()) {
            cancelCalendarHandoff()
            return
        }
        // Consume the dialog synchronously. This exact editor instance owns the in-flight check.
        val checking = editor.copy(calendarConfirmation = null, checkingCalendar = true)
        set(state.copy(editor = checking))
        readCurrent(editor.id) { current ->
            if (state.editor !== checking) return@readCurrent
            val (feedback, revalidated) = checking.validate(current)
            if (revalidated != confirmation.review) {
                set(state.copy(editor = checking.copy(checkingCalendar = false, feedback = feedback, review = null)))
                return@readCurrent
            }
            val result = if (handoff.isCurrentPage()) handoff.launch(confirmation.review) else null
            // A synchronous launch can itself pause the page. Never restore state it invalidated.
            if (state.editor === checking) {
                set(state.copy(editor = checking.copy(checkingCalendar = false, calendarFailure = result)))
            }
        }
    }

    fun backToEdit() {
        if (state.editor?.let { it.review != null && !it.discardPending && !it.busy } != true) return
        cancelCalendarHandoff()
        set(state.copy(editor = state.editor?.copy(review = null, calendarFailure = null)))
    }

    /** The explicit cancel button and every sheet dismissal path use this guard. */
    fun requestClose(): Boolean {
        if (state.opening || state.editor?.busy == true) return false
        cancelCalendarHandoff()
        val editor = state.editor ?: return true
        if (editor.dirty) {
            set(state.copy(editor = editor.copy(discardPending = true)))
            return false
        }
        clearEditor()
        return true
    }

    fun keepEditing() {
        val editor = state.editor?.takeIf { it.discardPending } ?: return
        set(state.copy(editor = editor.copy(discardPending = false)))
    }

    fun discard() {
        if (state.editor?.discardPending == true) clearEditor()
    }

    private fun clearEditor() {
        cancelCheck()
        set(state.copy(editor = null, opening = false))
    }

    private fun editable(): MeetingScheduleEditor? = state.editor?.takeIf {
        attached && !state.sourceUnavailable && !it.invalid && !it.busy && !it.discardPending && it.review == null && matches(it.id)
    }

    private fun matches(id: MeetingScheduleCandidateId): Boolean =
        id.source.meetingId == meetingId && preview.phase == MeetingActionPhase.PREVIEW && preview.batchId == id.batch &&
            preview.snapshot?.source == id.source && preview.result?.source == id.source &&
            preview.result?.candidates?.getOrNull(id.index)?.kind == MeetingActionKind.SCHEDULE

    private fun readCurrent(id: MeetingScheduleCandidateId, onMatch: (MeetingTranscriptSnapshot) -> Unit) {
        val token = ++epoch
        fun active() = attached && token == epoch && matches(id)
        check = scope.launch {
            try {
                val meeting = readExact(meetingId)
                val current = meeting?.let(MeetingTranscriptSnapshot::capture)
                currentCoroutineContext().ensureActive()
                if (!active()) return@launch
                if (current == null || current.source != id.source) invalidateSource()
                else onMatch(current)
            } catch (e: CancellationException) {
                if (active()) invalidateSource()
                throw e
            } catch (_: Exception) {
                if (active()) invalidateSource()
            }
        }
    }

    private fun invalidateSource() {
        cancelCheck()
        set(MeetingScheduleUiState(
            editor = state.editor?.copy(
                invalid = true, busy = false, review = null,
                calendarConfirmation = null, checkingCalendar = false, calendarFailure = null,
            ),
            sourceUnavailable = true,
        ))
    }

    private fun cancelCheck() {
        epoch++
        check?.cancel()
        check = null
    }

    private fun set(next: MeetingScheduleUiState) {
        state = next
        publish(next)
    }
}
