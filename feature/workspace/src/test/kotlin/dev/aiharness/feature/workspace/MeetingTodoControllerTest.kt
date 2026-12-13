package dev.aiharness.feature.workspace

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import dev.aiharness.core.data.todo.TodoDetails
import dev.aiharness.core.data.todo.TodoPriority
import dev.aiharness.core.data.todo.TodoSource
import dev.aiharness.core.workspace.MeetingActionCandidate
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionEvidence
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.workspace.WorkspaceStore
import java.lang.reflect.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MeetingTodoControllerTest {
    private var meeting: MeetingView? = MeetingView("synthetic:/会议", "Synthetic title", "Plan on Friday.", "Existing minutes")
    private val snapshot = MeetingTranscriptSnapshot.capture(requireNotNull(meeting))
    private val candidate = MeetingActionCandidate(MeetingActionKind.TODO, "Original proposed title", "Other speaker", "Friday",
        listOf("Owner not confirmed"), listOf(MeetingActionEvidence(0, 4, "Plan")))
    private var current = MeetingTodoUiState()
    private val repo = FakeMeetingTodoRepository()
    private var workspaceWrites = 0
    private var reads = 0
    private var readGate: CompletableDeferred<Unit>? = null
    private val store = Proxy.newProxyInstance(WorkspaceStore::class.java.classLoader, arrayOf(WorkspaceStore::class.java)) { _, method, _ ->
        if (method.name != "readMeeting") { workspaceWrites++; error("Unexpected workspace write") }
        reads++
        meeting
    } as WorkspaceStore

    private fun preview(batch: Long = 1L, items: List<MeetingActionCandidate> = listOf(candidate)) =
        MeetingActionPreviewState(MeetingActionPhase.PREVIEW, snapshot = snapshot,
            result = MeetingActionCandidates(snapshot.source, items), batchId = batch)

    private fun TestScope.controller() = MeetingTodoController(store, repo, backgroundScope) { current = it }.also { it.onPreview(preview()) }
    private fun assertOnlyCreates() { assertEquals(0, workspaceWrites); assertEquals(0, repo.otherCalls) }

    private fun TestScope.assertRejected(c: MeetingTodoController, vararg reviews: MeetingTodoReviewIdentity?) {
        val before = current
        val beforeReads = reads
        val beforeWrites = repo.calls.size
        for (review in reviews) {
            c.confirmCreate(review)
            assertEquals(before, current) // Nothing was reserved or consumed synchronously.
            runCurrent()
            assertEquals(beforeReads, reads)
            assertEquals(beforeWrites, repo.calls.size)
            assertEquals(before, current)
        }
        assertOnlyCreates()
    }

    @Test fun `preview open edit review back and discard are zero writes`() = runTest {
        val c = controller()
        assertTrue(repo.calls.isEmpty())
        c.open(0); runCurrent()
        assertEquals(1, reads)
        assertEquals("Original proposed title", current.editor?.title)
        assertEquals("Friday", current.editor?.note)
        c.edit(title = "New title", note = "Reviewed note")
        c.review(); c.backToEdit()
        assertFalse(c.requestClose())
        assertTrue(requireNotNull(current.editor).discardPending)
        c.keepEditing()
        assertEquals("New title", current.editor?.title)
        assertFalse(c.requestClose())
        c.discard()
        assertNull(current.editor)
        assertTrue(repo.calls.isEmpty())
        assertOnlyCreates()
    }

    @Test fun `no edit clean cancel closes without write and review is mandatory`() = runTest {
        val c = controller()
        c.open(0); runCurrent()
        c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertTrue(repo.calls.isEmpty())
        assertTrue(c.requestClose())
        assertNull(current.editor)
        c.open(0); runCurrent()
        assertNotNull(current.editor)
        assertOnlyCreates()
    }

    @Test fun `explicit final confirm uses visible exact fields and meeting provenance no deadline`() = runTest {
        val c = controller()
        c.open(0); runCurrent()
        c.edit(title = "  Edited title  ", note = "Friday as said; verify with speaker")
        c.review()
        val reviewed = requireNotNull(current.editor)
        assertEquals("Edited title", reviewed.title)
        assertTrue(repo.calls.isEmpty())
        c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        val fields = repo.calls.single()
        assertEquals(reviewed.finalDetails(), fields)
        assertEquals("Edited title", fields.title)
        assertEquals("Friday as said; verify with speaker", fields.note)
        assertEquals(TodoSource.MEETING, fields.source)
        assertEquals("meeting:synthetic%3A%2F%E4%BC%9A%E8%AE%AE#sha256=${snapshot.source.transcriptSha256}", fields.sourceRef)
        assertNull(fields.dueAt)
        assertEquals(TodoPriority.NORMAL, fields.priority)
        assertTrue(fields.tags.isEmpty() && fields.subtasks.isEmpty())
        assertNull(fields.recurrenceRule); assertNull(fields.recurrenceAnchor)
        assertFalse(fields.note.contains("Other speaker"))
        assertEquals("Plan", current.editor?.original?.evidence?.single()?.quote)
        assertEquals("Original proposed title", current.editor?.original?.title)
        assertEquals(MeetingTodoStatus.CREATED, current.editor?.status)
        assertEquals("synthetic-undo-token", current.submissions[0]?.change?.undoToken)
        assertEquals("Existing minutes", meeting?.summary)
        assertEquals(2, reads)
        assertOnlyCreates()
    }

    @Test fun `schedule and invalid index never open or write`() = runTest {
        val c = controller()
        c.onPreview(preview(items = listOf(candidate.copy(kind = MeetingActionKind.SCHEDULE))))
        c.open(0); c.open(-1); c.open(10); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertNull(current.editor)
        assertTrue(repo.calls.isEmpty())
        assertEquals(0, reads)
        assertOnlyCreates()
    }

    @Test fun `double confirm success then reopening old candidate only creates once`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.review()
        c.confirmCreate(current.editor?.reviewIdentity); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertEquals(1, repo.calls.size)
        assertTrue(c.requestClose())
        c.open(0); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertEquals(1, repo.calls.size)
        assertNull(current.editor)
        assertEquals(MeetingTodoStatus.CREATED, current.submissions[0]?.status)
        assertOnlyCreates()
    }

    @Test fun `same batch refresh does not reset success and different candidates keep independent identity`() = runTest {
        val items = listOf(candidate, candidate.copy(title = "Second proposal"))
        val c = controller()
        c.onPreview(preview(items = items))
        c.open(0); runCurrent(); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent(); c.requestClose()
        c.onPreview(preview(items = items)); c.open(0); runCurrent()
        assertNull(current.editor)
        c.open(1); runCurrent(); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertEquals(listOf("Original proposed title", "Second proposal"), repo.calls.map { it.title })
        assertEquals(2, current.submissions.size)
        assertOnlyCreates()
    }

    @Test fun `source changed before opening rejects editor with explanatory error`() = runTest {
        val c = controller()
        meeting = meeting?.copy(transcript = "Changed before opening")
        c.open(0); runCurrent()
        assertNull(current.editor)
        assertEquals(MeetingTodoIssue.SOURCE_CHANGED, current.issue)
        assertEquals(MeetingTodoStatus.INVALID, current.submissions[0]?.status)
        assertTrue(repo.calls.isEmpty())
        assertOnlyCreates()
    }

    @Test fun `source changed before confirmation preserves draft but removes write qualification`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.edit(title = "Keep my draft"); c.review()
        meeting = meeting?.copy(transcript = "Changed before final write")
        c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertEquals("Keep my draft", current.editor?.title)
        assertEquals(MeetingTodoIssue.SOURCE_CHANGED, current.editor?.issue)
        assertEquals(MeetingTodoStatus.INVALID, current.editor?.status)
        c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertTrue(repo.calls.isEmpty())
        assertOnlyCreates()
    }

    @Test fun `polling source invalidation keeps draft but cannot reauthorize it`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.edit(note = "Keep edited note"); c.review()
        val review = assertNotNull(current.editor?.reviewIdentity)
        c.onPreview(MeetingActionPreviewState(MeetingActionPhase.FAILED, error = MeetingActionError.SOURCE_CHANGED, batchId = 2))
        assertEquals("Keep edited note", current.editor?.note)
        assertEquals(MeetingTodoIssue.SOURCE_CHANGED, current.editor?.issue)
        assertNull(current.editor?.reviewIdentity)
        c.review()
        assertRejected(c, review, null)
        assertTrue(repo.calls.isEmpty())
    }

    @Test fun `repository failure or cancellation is unknown and never automatically retried`() = runTest {
        val c = controller()
        for ((batch, failure) in listOf(1L to IllegalStateException("May have committed"), 2L to CancellationException("Unknown cancellation"))) {
            c.onPreview(preview(batch))
            repo.createResult = { throw failure }
            c.open(0); runCurrent(); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
            assertEquals(MeetingTodoStatus.UNKNOWN, current.editor?.status)
            assertTrue(current.hasUnknownWrites)
            c.confirmCreate(current.editor?.reviewIdentity); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
            c.requestClose(); c.open(0); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
            assertEquals(batch.toInt(), repo.calls.size)
        }
        assertOnlyCreates()
    }

    @Test fun `new extraction cannot claim persistent deduplication after unknown`() = runTest {
        val c = controller()
        repo.createResult = { error("Unknown result") }
        c.open(0); runCurrent(); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent(); c.requestClose()
        c.onPreview(preview(2))
        c.open(0); runCurrent()
        assertNotNull(current.editor)
        assertTrue(current.hasUnknownWrites)
        assertTrue(repo.calls.size == 1) // New batch still requires separate final confirmation.
        assertOnlyCreates()
    }

    @Test fun `saving refuses cancel discard edit and duplicate confirmation`() = runTest {
        val c = controller()
        val done = CompletableDeferred<Unit>()
        repo.createResult = { details -> done.await(); repo.applied(details) }
        c.open(0); runCurrent(); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertEquals(MeetingTodoStatus.CREATING, current.editor?.status)
        assertFalse(c.requestClose())
        c.discard(); c.edit(title = "Should not change"); c.backToEdit(); c.confirmCreate(current.editor?.reviewIdentity)
        assertEquals("Original proposed title", current.editor?.title)
        assertTrue(requireNotNull(current.editor).reviewing)
        done.complete(Unit); runCurrent()
        assertEquals(MeetingTodoStatus.CREATED, current.editor?.status)
        assertEquals(1, repo.calls.size)
        assertOnlyCreates()
    }

    @Test fun `source invalidation cannot cancel an in flight database create or report unwritten`() = runTest {
        val c = controller()
        val done = CompletableDeferred<Unit>()
        repo.createResult = { details -> done.await(); repo.applied(details) }
        c.open(0); runCurrent(); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        c.onPreview(MeetingActionPreviewState(MeetingActionPhase.FAILED, error = MeetingActionError.SOURCE_CHANGED, batchId = 2))
        assertEquals(MeetingTodoStatus.CREATING, current.editor?.status)
        assertFalse(c.requestClose())
        done.complete(Unit); runCurrent()
        assertEquals(MeetingTodoStatus.CREATED, current.editor?.status)
        assertEquals(MeetingTodoIssue.SOURCE_CHANGED, current.editor?.issue)
        assertEquals(1, repo.calls.size)
        assertOnlyCreates()
    }

    @Test fun `page close while saving settles old identity without populating next batch`() = runTest {
        val c = controller()
        val done = CompletableDeferred<Unit>()
        repo.createResult = { details -> done.await(); repo.applied(details) }
        c.open(0); runCurrent(); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        c.detachPage()
        c.onPreview(MeetingActionPreviewState(batchId = 2))
        c.attachPage(); c.onPreview(preview(3))
        c.open(0); runCurrent()
        assertEquals(3, current.editor?.id?.batch)
        done.complete(Unit); runCurrent()
        assertEquals(3, current.editor?.id?.batch)
        assertEquals(MeetingTodoStatus.READY, current.editor?.status)
        assertTrue(current.submissions.isEmpty())
        assertEquals(1, repo.calls.size)
        assertOnlyCreates()
    }

    @Test fun `parent cancellation after invocation still records applied outcome without retry`() = runTest {
        val child = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + kotlinx.coroutines.Job())
        val c = MeetingTodoController(store, repo, child) { current = it }
        c.onPreview(preview())
        val done = CompletableDeferred<Unit>()
        repo.createResult = { details -> done.await(); repo.applied(details) }
        c.open(0); runCurrent(); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        child.cancel()
        done.complete(Unit); runCurrent()
        assertEquals(MeetingTodoStatus.CREATED, current.editor?.status)
        assertEquals(1, repo.calls.size)
        assertOnlyCreates()
    }

    @Test fun `detach before queued final validation does not invoke repository and retains draft`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.edit(title = "Retained unsaved"); c.review(); c.confirmCreate(current.editor?.reviewIdentity)
        c.detachPage(); c.onPreview(MeetingActionPreviewState(batchId = 2)); runCurrent(); c.attachPage(); c.restoreDraft()
        assertEquals("Retained unsaved", current.editor?.title)
        assertEquals(MeetingTodoStatus.INVALID, current.editor?.status)
        assertFalse(requireNotNull(current.editor).canCreate)
        assertTrue(repo.calls.isEmpty())
        assertOnlyCreates()
    }

    @Test fun `blank title cannot review or create and editing after review requires review again`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.edit(title = " \n"); c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertFalse(requireNotNull(current.editor).canReview)
        assertTrue(repo.calls.isEmpty())
        c.edit(title = "Reviewed title"); c.review(); c.edit(note = "Changed after review"); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertFalse(requireNotNull(current.editor).reviewing)
        assertTrue(repo.calls.isEmpty())
        assertOnlyCreates()
    }

    @Test fun `parent cancellation before validation starts clears reserved saving state without write`() = runTest {
        val child = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + kotlinx.coroutines.Job())
        val c = MeetingTodoController(store, repo, child) { current = it }
        c.onPreview(preview())
        c.open(0); runCurrent(); c.review(); c.confirmCreate(current.editor?.reviewIdentity)
        assertEquals(MeetingTodoStatus.CHECKING, current.editor?.status)
        child.cancel(); runCurrent()
        assertEquals(MeetingTodoStatus.INVALID, current.editor?.status)
        assertEquals(MeetingTodoIssue.CHECK_FAILED, current.editor?.issue)
        assertFalse(requireNotNull(current.editor).busy)
        assertTrue(repo.calls.isEmpty())
        assertOnlyCreates()
    }

    @Test fun `new batch clears old opening error without granting stale candidate authority`() = runTest {
        val c = controller()
        val original = meeting
        meeting = null
        c.open(0); runCurrent()
        assertEquals(MeetingTodoIssue.SOURCE_CHANGED, current.issue)
        meeting = original
        c.onPreview(preview(2L))
        assertNull(current.issue)
        assertTrue(current.submissions.isEmpty())
        c.open(0); runCurrent()
        assertNotNull(current.editor)
        assertEquals(2L, current.editor?.id?.batch)
        assertTrue(repo.calls.isEmpty())
        assertOnlyCreates()
    }

    @Test fun `meeting viewmodel routes final review to injected local repository only`() = runTest {
        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val extractor = object : MeetingActionExtractor {
            override suspend fun prepare() = object : PreparedMeetingActionExtraction {
                override val target = MeetingActionTarget("Synthetic provider", "fake-model", "https://endpoint.invalid")
                override suspend fun extract(snapshot: MeetingTranscriptSnapshot) = MeetingActionCandidates(snapshot.source, listOf(candidate))
            }
        }
        val vm = MeetingDetailViewModel(androidx.lifecycle.SavedStateHandle(mapOf("meetingId" to snapshot.source.meetingId)),
            store, DocumentAiRunner { error("Old generation must not run") }, FakeOnlineAudio(), extractor, repo)
        try {
            runCurrent()
            vm.attachActions(); vm.prepareActions(); runCurrent()
            vm.confirmActions(checkNotNull(vm.state.value.actions.confirmationIdentity)); runCurrent()
            assertTrue(repo.calls.isEmpty())
            vm.editCandidateTodo(0); runCurrent(); vm.editTodoTitle("Final explicit title")
            vm.editTodoNote("Reviewed literal time"); vm.reviewCandidateTodo()
            assertTrue(repo.calls.isEmpty())
            val review = assertNotNull(vm.state.value.meetingTodos.editor?.reviewIdentity)
            vm.confirmCandidateTodo(review); vm.confirmCandidateTodo(review); runCurrent()
            assertEquals("Final explicit title", repo.calls.single().title)
            assertEquals(TodoSource.MEETING, repo.calls.single().source)
            assertEquals(MeetingTodoStatus.CREATED, vm.state.value.meetingTodos.editor?.status)
            assertEquals("Existing minutes", vm.state.value.summary)
            vm.requestCloseTodoEditor(); vm.editCandidateTodo(0); runCurrent()
            assertEquals(1, repo.calls.size)
            assertOnlyCreates()
        } finally {
            vm.closeActions()
            vm.viewModelScope.cancel()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test fun `wrong or missing review identity cannot reserve a valid review`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.review()
        val review = assertNotNull(current.editor?.reviewIdentity)
        assertRejected(c, null, MeetingTodoReviewIdentity())
        c.confirmCreate(review)
        assertEquals(MeetingTodoStatus.CHECKING, current.editor?.status)
        assertNull(current.editor?.reviewIdentity)
        assertEquals(1, reads)
        c.confirmCreate(review); runCurrent()
        assertEquals(MeetingTodoStatus.CREATED, current.editor?.status)
        assertTrue(requireNotNull(current.editor).reviewing)
        assertEquals(2, reads)
        assertEquals(1, repo.calls.size)
    }

    @Test fun `candidate and batch switches reject stale reviews without consuming the new one`() = runTest {
        val c = controller()
        c.onPreview(preview(items = listOf(candidate, candidate)))
        c.open(0); runCurrent(); c.review()
        val first = assertNotNull(current.editor?.reviewIdentity)
        assertTrue(c.requestClose())
        c.open(1); runCurrent(); c.review()
        val second = assertNotNull(current.editor?.reviewIdentity)
        assertRejected(c, first)
        c.onPreview(preview(batch = 2L, items = listOf(candidate, candidate)))
        assertNull(current.editor)
        c.open(1); runCurrent(); c.review()
        val latest = assertNotNull(current.editor?.reviewIdentity)
        assertRejected(c, first, second)
        val reviewed = requireNotNull(current.editor).finalDetails()
        c.confirmCreate(latest); runCurrent()
        assertEquals(listOf(reviewed), repo.calls)
        assertEquals(MeetingTodoStatus.CREATED, current.submissions[1]?.status)
    }

    @Test fun `closing and reopening the same candidate requires a new review identity`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.review()
        val first = requireNotNull(current.editor)
        assertTrue(c.requestClose())
        c.open(0); runCurrent()
        assertEquals(first.id, current.editor?.id)
        assertFalse(requireNotNull(current.editor).reviewing)
        assertNull(current.editor?.reviewIdentity)
        assertRejected(c, first.reviewIdentity)
        c.review()
        val second = requireNotNull(current.editor)
        assertEquals(first.finalDetails(), second.finalDetails())
        assertRejected(c, first.reviewIdentity)
        c.confirmCreate(second.reviewIdentity); runCurrent()
        assertEquals(listOf(second.finalDetails()), repo.calls)
    }

    @Test fun `back and editing to identical fields revoke the earlier review`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.review()
        val first = requireNotNull(current.editor)
        c.backToEdit()
        assertNull(current.editor?.reviewIdentity)
        assertRejected(c, first.reviewIdentity)
        c.review()
        val beforeEdit = assertNotNull(current.editor?.reviewIdentity)
        c.edit(title = "A different title", note = "A different note")
        c.edit(title = first.title, note = first.note)
        assertNull(current.editor?.reviewIdentity)
        c.review()
        val latest = requireNotNull(current.editor)
        assertEquals(first.finalDetails(), latest.finalDetails())
        assertRejected(c, first.reviewIdentity, beforeEdit)
        c.confirmCreate(latest.reviewIdentity); runCurrent()
        assertEquals(listOf(latest.finalDetails()), repo.calls)
    }

    @Test fun `detach clears review and discard prompt but retains both edited fields`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.edit(title = "Retained title", note = "Retained note"); c.review()
        val first = requireNotNull(current.editor)
        assertFalse(c.requestClose())
        c.detachPage(); c.attachPage(); c.restoreDraft()
        val restored = requireNotNull(current.editor)
        assertEquals(first.finalDetails(), restored.finalDetails())
        assertFalse(restored.discardPending)
        assertFalse(restored.reviewing)
        assertRejected(c, first.reviewIdentity)
        c.review()
        val latest = requireNotNull(current.editor)
        assertRejected(c, first.reviewIdentity)
        c.confirmCreate(latest.reviewIdentity); runCurrent()
        assertEquals(listOf(first.finalDetails()), repo.calls)
    }

    @Test fun `discard prompt blocks current review until keep and actual discard revokes it`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.edit(note = "Edited note"); c.review()
        val first = assertNotNull(current.editor?.reviewIdentity)
        assertFalse(c.requestClose())
        assertTrue(requireNotNull(current.editor).discardPending)
        assertFalse(requireNotNull(current.editor).canCreate)
        assertRejected(c, first)
        c.keepEditing()
        assertTrue(requireNotNull(current.editor).canCreate)
        assertTrue(first === current.editor?.reviewIdentity)
        assertFalse(c.requestClose())
        assertRejected(c, first)
        c.discard()
        assertNull(current.editor)
        assertFalse(current.hasRetainedDraft)
        c.open(0); runCurrent(); c.edit(note = "Edited note"); c.review()
        val latest = requireNotNull(current.editor)
        assertRejected(c, first)
        assertFalse(c.requestClose())
        assertRejected(c, latest.reviewIdentity)
        c.keepEditing()
        c.confirmCreate(latest.reviewIdentity); runCurrent()
        assertEquals(listOf(latest.finalDetails()), repo.calls)
    }

    @Test fun `navigation keeps dirty draft without treating it as current batch authority`() = runTest {
        val c = controller()
        c.open(0); runCurrent(); c.edit(title = "Keep across navigation")
        c.detachPage(); c.onPreview(MeetingActionPreviewState(batchId = 2)); c.attachPage()
        assertTrue(current.hasRetainedDraft)
        c.restoreDraft()
        assertEquals("Keep across navigation", current.editor?.title)
        assertEquals(MeetingTodoIssue.BATCH_EXPIRED, current.editor?.issue)
        c.review(); c.confirmCreate(current.editor?.reviewIdentity); runCurrent()
        assertTrue(repo.calls.isEmpty())
        assertOnlyCreates()
    }
}
