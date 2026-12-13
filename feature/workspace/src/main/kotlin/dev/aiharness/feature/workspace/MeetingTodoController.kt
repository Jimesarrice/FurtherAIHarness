package dev.aiharness.feature.workspace

import dev.aiharness.core.data.todo.TodoChange
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.data.todo.TodoRepository
import dev.aiharness.core.data.todo.TodoSource
import dev.aiharness.core.workspace.MeetingActionCandidate
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingActionSource
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.WorkspaceStore
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Stable only for this extraction batch and this ViewModel lifetime, not persistent idempotency. */
data class MeetingTodoCandidateId(val batch: Long, val source: MeetingActionSource, val index: Int)

/** Memory-only identity of one rendered review, independent of candidate identity or fields. */
class MeetingTodoReviewIdentity internal constructor()

enum class MeetingTodoStatus { READY, CHECKING, CREATING, CREATED, UNKNOWN, INVALID }
enum class MeetingTodoIssue { SOURCE_CHANGED, BATCH_EXPIRED, CHECK_FAILED }

data class MeetingTodoSubmission(
    val status: MeetingTodoStatus,
    val change: TodoChange? = null,
)

data class MeetingTodoEditor(
    val id: MeetingTodoCandidateId,
    val original: MeetingActionCandidate,
    val title: String = original.title,
    // Literal wording only: never resolve the time or assign the model's owner to the current user.
    val note: String = original.timeText.orEmpty(),
    val reviewing: Boolean = false,
    val discardPending: Boolean = false,
    val status: MeetingTodoStatus = MeetingTodoStatus.READY,
    val issue: MeetingTodoIssue? = null,
    val reviewIdentity: MeetingTodoReviewIdentity? = null,
) {
    val busy: Boolean get() = status == MeetingTodoStatus.CHECKING || status == MeetingTodoStatus.CREATING
    val dirty: Boolean get() = title != original.title || note != original.timeText.orEmpty()
    val sourceRef: String get() = "meeting:${URLEncoder.encode(id.source.meetingId, "UTF-8")}#sha256=${id.source.transcriptSha256}"
    val canReview: Boolean get() = status == MeetingTodoStatus.READY && issue == null && title.isNotBlank()
    val canCreate: Boolean get() = canReview && reviewing && reviewIdentity != null && !discardPending

    /** Every non-editable default is disclosed on the final review screen. */
    fun finalDetails(): TodoDetails = TodoDetails(
        title = title.trim(), note = note, dueAt = null, source = TodoSource.MEETING, sourceRef = sourceRef,
    )
}

data class MeetingTodoUiState(
    val batch: Long? = null,
    val submissions: Map<Int, MeetingTodoSubmission> = emptyMap(),
    val editor: MeetingTodoEditor? = null,
    val opening: Boolean = false,
    val issue: MeetingTodoIssue? = null,
    val hasRetainedDraft: Boolean = false,
    val hasUnknownWrites: Boolean = false,
)

/** Local writes are isolated from extraction jobs and source polling cancellation. */
internal class MeetingTodoController(
    private val store: WorkspaceStore,
    private val repository: TodoRepository,
    private val scope: CoroutineScope,
    private val publish: (MeetingTodoUiState) -> Unit,
) {
    private var preview = MeetingActionPreviewState()
    private val drafts = linkedMapOf<MeetingTodoCandidateId, MeetingTodoEditor>()
    private val submissions = mutableMapOf<MeetingTodoCandidateId, MeetingTodoSubmission>()
    private var editorId: MeetingTodoCandidateId? = null
    private var opening = false
    private var issue: MeetingTodoIssue? = null
    private var epoch = 0L
    private var attached = true

    val hasEditor: Boolean get() = editorId != null || opening

    fun onPreview(next: MeetingActionPreviewState) {
        val previousBatch = preview.batchId
        preview = next
        if (previousBatch != next.batchId) {
            epoch++
            opening = false
            issue = null
            // Source invalidation keeps the editor (including in-flight status) visible and explains it.
            // A new extraction may never inherit an old editor or write result.
            if (next.error != MeetingActionError.SOURCE_CHANGED) hideEditor()
        }
        drafts.replaceAll { id, draft ->
            if (!matchesPreview(id) && draft.issue == null) draft.copy(
                issue = if (next.error == MeetingActionError.SOURCE_CHANGED) MeetingTodoIssue.SOURCE_CHANGED else MeetingTodoIssue.BATCH_EXPIRED,
                reviewIdentity = null,
            ) else draft
        }
        emit()
    }

    fun attachPage() {
        attached = true
        emit()
    }

    fun detachPage() {
        epoch++
        attached = false
        opening = false
        hideEditor()
        // Keep drafts and in-flight submissions. A navigation event never cancels a database write.
    }

    private fun hideEditor() {
        val draft = editor() ?: return
        // An unsubmitted review reopens in edit mode; an admitted review keeps its presentation.
        drafts[draft.id] = draft.copy(
            reviewing = draft.reviewing && draft.status != MeetingTodoStatus.READY,
            reviewIdentity = null,
            discardPending = false,
        )
        editorId = null
    }

    fun open(index: Int) {
        if (!attached || hasEditor || preview.phase != MeetingActionPhase.PREVIEW) return
        val result = preview.result ?: return
        val candidate = result.candidates.getOrNull(index)?.takeIf { it.kind == MeetingActionKind.TODO } ?: return
        val snapshot = preview.snapshot ?: return
        val id = MeetingTodoCandidateId(preview.batchId, result.source, index)
        if (submissions[id]?.status in setOf(MeetingTodoStatus.CHECKING, MeetingTodoStatus.CREATING,
                MeetingTodoStatus.CREATED, MeetingTodoStatus.UNKNOWN, MeetingTodoStatus.INVALID)) return
        val token = epoch
        opening = true
        issue = null
        emit()
        scope.launch {
            try {
                requireSource(snapshot.source)
                currentCoroutineContext().ensureActive()
                if (!attached || token != epoch || !matchesPreview(id)) return@launch
                drafts.putIfAbsent(id, MeetingTodoEditor(id, candidate))
                editorId = id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (token == epoch) {
                    submissions[id] = MeetingTodoSubmission(MeetingTodoStatus.INVALID)
                    issue = MeetingTodoIssue.SOURCE_CHANGED
                }
            } finally {
                if (token == epoch) { opening = false; emit() }
            }
        }
    }

    fun restoreDraft() {
        if (!attached || hasEditor) return
        editorId = drafts.keys.lastOrNull { submissions[it]?.status != MeetingTodoStatus.CREATED }
        emit()
    }

    fun edit(title: String? = null, note: String? = null) {
        val draft = editor() ?: return
        if (draft.busy || draft.status in setOf(MeetingTodoStatus.CREATED, MeetingTodoStatus.UNKNOWN)) return
        drafts[draft.id] = draft.copy(title = title ?: draft.title, note = note ?: draft.note,
            reviewing = false, reviewIdentity = null)
        emit()
    }

    fun review() {
        val draft = editor()?.takeIf { it.canReview } ?: return
        drafts[draft.id] = draft.copy(title = draft.title.trim(), reviewing = true, reviewIdentity = MeetingTodoReviewIdentity())
        emit()
    }

    fun backToEdit() {
        val draft = editor()?.takeUnless { it.busy } ?: return
        drafts[draft.id] = draft.copy(reviewing = false, reviewIdentity = null)
        emit()
    }

    /** Back, Cancel, swipe and scrim all use this same guard. */
    fun requestClose(): Boolean {
        val draft = editor() ?: return true
        if (draft.busy) return false
        if (draft.dirty && draft.status !in setOf(MeetingTodoStatus.CREATED, MeetingTodoStatus.UNKNOWN)) {
            drafts[draft.id] = draft.copy(discardPending = true)
            emit()
            return false
        }
        hideEditor()
        emit()
        return true
    }

    fun keepEditing() {
        val draft = editor() ?: return
        drafts[draft.id] = draft.copy(discardPending = false)
        emit()
    }

    fun discard() {
        val draft = editor()?.takeIf { it.discardPending && !it.busy } ?: return
        drafts.remove(draft.id)
        editorId = null
        emit()
    }

    fun confirmCreate(review: MeetingTodoReviewIdentity?) {
        val current = editor() ?: return
        if (current.discardPending || !current.canCreate || current.reviewIdentity !== review ||
            !matchesPreview(current.id)) return
        val draft = current.copy(reviewIdentity = null)
        val id = draft.id
        val token = epoch
        val details = draft.finalDetails()
        // Consume review authority without changing the UI stage; reserve before launching.
        drafts[id] = draft
        submissions[id] = MeetingTodoSubmission(MeetingTodoStatus.CHECKING)
        emit()
        scope.launch {
            try {
                requireSource(id.source)
                currentCoroutineContext().ensureActive()
                if (!attached || token != epoch || !matchesPreview(id)) {
                    submissions[id] = MeetingTodoSubmission(MeetingTodoStatus.INVALID)
                    drafts[id] = drafts[id]?.copy(issue = drafts[id]?.issue ?: MeetingTodoIssue.BATCH_EXPIRED)
                        ?: draft.copy(issue = MeetingTodoIssue.BATCH_EXPIRED)
                    emit()
                    return@launch
                }
            } catch (cancelled: CancellationException) {
                submissions[id] = MeetingTodoSubmission(MeetingTodoStatus.INVALID)
                drafts[id] = draft.copy(issue = MeetingTodoIssue.CHECK_FAILED)
                throw cancelled
            } catch (_: Exception) {
                submissions[id] = MeetingTodoSubmission(MeetingTodoStatus.INVALID)
                drafts[id] = draft.copy(issue = MeetingTodoIssue.SOURCE_CHANGED)
                if (token == epoch) emit()
                return@launch
            } finally {
                if (token == epoch && submissions[id]?.status == MeetingTodoStatus.INVALID) emit()
            }
            // Once invoked, let the repository settle even if navigation/source polling cancels reading.
            // Record outcomes inside NonCancellable so prompt cancellation cannot discard an Applied result.
            withContext(NonCancellable) {
                submissions[id] = MeetingTodoSubmission(MeetingTodoStatus.CREATING)
                if (token == epoch) emit()
                try {
                    val applied = repository.create(details)
                    submissions[id] = MeetingTodoSubmission(MeetingTodoStatus.CREATED, applied.change)
                } catch (_: Exception) {
                    // Includes CancellationException. A throw does not prove that the transaction did not commit.
                    submissions[id] = MeetingTodoSubmission(MeetingTodoStatus.UNKNOWN)
                }
                emit()
            }
        }.invokeOnCompletion { failure ->
            // A launch cancelled before its first instruction never enters the try/catch above.
            if (failure is CancellationException && submissions[id]?.status == MeetingTodoStatus.CHECKING) {
                submissions[id] = MeetingTodoSubmission(MeetingTodoStatus.INVALID)
                drafts[id] = drafts[id]?.copy(issue = MeetingTodoIssue.CHECK_FAILED) ?: draft.copy(issue = MeetingTodoIssue.CHECK_FAILED)
                emit()
            }
        }
    }

    private suspend fun requireSource(source: MeetingActionSource) {
        val current = store.readMeeting(source.meetingId)
        check(current?.id == source.meetingId && MeetingTranscriptSnapshot.capture(current).source == source)
    }

    private fun matchesPreview(id: MeetingTodoCandidateId): Boolean = preview.phase == MeetingActionPhase.PREVIEW &&
        preview.batchId == id.batch && preview.result?.source == id.source && preview.snapshot?.source == id.source

    private fun editor(): MeetingTodoEditor? = editorId?.let { id ->
        drafts[id]?.copy(status = submissions[id]?.status ?: MeetingTodoStatus.READY)
    }

    private fun emit() {
        if (!attached) return
        publish(MeetingTodoUiState(
            batch = preview.batchId,
            submissions = submissions.filterKeys { it.batch == preview.batchId }.mapKeys { it.key.index },
            editor = editor(), opening = opening, issue = issue,
            hasRetainedDraft = drafts.any { (id, _) -> id != editorId && submissions[id]?.status != MeetingTodoStatus.CREATED },
            hasUnknownWrites = submissions.values.any { it.status == MeetingTodoStatus.UNKNOWN },
        ))
    }
}
