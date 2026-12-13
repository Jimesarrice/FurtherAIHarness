package dev.aiharness.feature.workspace

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.aiharness.core.workspace.MeetingActionCandidate
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionEvidence
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingScheduleDraft.Endpoint
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.workspace.WorkspaceStore
import dev.aiharness.feature.workspace.MeetingScheduleField.*
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.ZoneOffset
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test

internal class SyntheticScheduleMeeting {
    val meeting = MeetingView("synthetic", "Synthetic meeting", "Meet next Monday.", "")
    val snapshot = MeetingTranscriptSnapshot.capture(meeting)
    val schedule = MeetingActionCandidate(MeetingActionKind.SCHEDULE, "Proposed event", null, "next Monday", emptyList(),
        listOf(MeetingActionEvidence(0, meeting.transcript.length, meeting.transcript)))
    val result = MeetingActionCandidates(snapshot.source, listOf(schedule.copy(kind = MeetingActionKind.TODO), schedule))
    val preview = MeetingActionPreviewState(MeetingActionPhase.PREVIEW, snapshot = snapshot, result = result, batchId = 1)
    val id = MeetingScheduleCandidateId(preview.batchId, snapshot.source, 1)
    var current: MeetingView? = meeting
    var read: suspend () -> MeetingView? = { current }
    var readCount = 0
        private set
    val store = object : WorkspaceStore by rejectOtherOperations() {
        override suspend fun readMeeting(idOrTitle: String?): MeetingView? {
            assertEquals(meeting.id, idOrTitle)
            readCount++
            return read()
        }
    }

    fun controller(scope: CoroutineScope, publish: (MeetingScheduleUiState) -> Unit) =
        MeetingScheduleController(meeting.id, store, scope, publish).apply { attachPage(); onPreview(preview) }

    private fun rejectOtherOperations() = Proxy.newProxyInstance(
        WorkspaceStore::class.java.classLoader, arrayOf(WorkspaceStore::class.java),
    ) { _, method, _ -> throw AssertionError("Unexpected workspace operation: ${method.name}") } as WorkspaceStore
}

@OptIn(ExperimentalCoroutinesApi::class)
class MeetingScheduleControllerTest {
    private val synthetic = SyntheticScheduleMeeting()
    private var state = MeetingScheduleUiState()
    private val editor get() = assertNotNull(state.editor)
    private val early = ZoneOffset.ofHours(-4)
    private val late = ZoneOffset.ofHours(-5)

    @Test fun `wrong kind index batch meeting and transcript are rejected before opening`() = runTest {
        val controller = controller()
        val id = synthetic.id
        listOf(id.copy(index = 0), id.copy(index = 2), id.copy(batch = 0),
            id.copy(source = id.source.copy(meetingId = "different")),
            id.copy(source = id.source.copy(transcriptSha256 = "other"))).forEach(controller::open)
        runCurrent()
        assertFalse(state.hasEditor)
        assertEquals(0, synthetic.readCount)
        controller.open(id)
        runCurrent()
        assertEquals(MeetingScheduleForm(synthetic.schedule.title), editor.form)
        assertEquals(synthetic.schedule.timeText, editor.draft.timeText)
        assertEquals(synthetic.schedule.evidence, editor.draft.evidence)
        assertTrue(controller.requestClose())
        assertNull(state.editor)
    }

    @Test fun `empty fields and invalid ISO date time and zone get specific feedback without defaults`() = runTest {
        val controller = open()
        controller.edit(TITLE, " ")
        controller.review(); runCurrent()
        assertNull(editor.review)
        assertEquals(MeetingScheduleField.entries.associateWith { MeetingScheduleInputError.REQUIRED }, editor.feedback.errors)
        controller.edit(TITLE, "Bad\u0000 title")
        controller.edit(ZONE, "not/a/zone")
        controller.edit(START_DATE, "2026-02-29")
        controller.edit(START_TIME, "24:00")
        controller.edit(END_DATE, "11/01/2026")
        controller.edit(END_TIME, "1:30")
        controller.review(); runCurrent()
        assertNull(editor.review)
        assertEquals(mapOf(TITLE to MeetingScheduleInputError.INVALID_TITLE, ZONE to MeetingScheduleInputError.INVALID_ZONE,
            START_DATE to MeetingScheduleInputError.INVALID_DATE, END_DATE to MeetingScheduleInputError.INVALID_DATE,
            START_TIME to MeetingScheduleInputError.INVALID_TIME, END_TIME to MeetingScheduleInputError.INVALID_TIME), editor.feedback.errors)
    }

    @Test fun `New York spring gap is highlighted separately at each endpoint`() = runTest {
        val controller = open()
        fill(controller, date = "2026-03-08", start = "02:30", end = "02:45")
        controller.review(); runCurrent()
        assertNull(editor.review)
        assertEquals(mapOf(START_TIME to MeetingScheduleInputError.GAP, END_TIME to MeetingScheduleInputError.GAP), editor.feedback.errors)
        assertTrue(editor.feedback.offsets.isEmpty())
    }

    @Test fun `New York fall overlap exposes both offsets per endpoint and retains only current choices`() = runTest {
        val controller = open()
        fill(controller)
        assertEquals(Endpoint.entries.associateWith { listOf(early, late) }, editor.feedback.offsets)
        controller.chooseOffset(Endpoint.END, ZoneOffset.UTC)
        assertNull(editor.form.endOffset)
        controller.chooseOffset(Endpoint.END, late)
        controller.review(); runCurrent()
        assertNull(editor.review)
        assertEquals(MeetingScheduleInputError.CHOOSE_OFFSET, editor.feedback.errors[START_TIME])
        controller.chooseOffset(Endpoint.START, early)
        controller.edit(START_TIME, "01:45")
        assertNull(editor.form.startOffset)
        assertEquals(late, editor.form.endOffset)
        controller.edit(ZONE, "UTC")
        assertNull(editor.form.endOffset)
        assertTrue(editor.feedback.offsets.isEmpty())
        controller.edit(ZONE, "America/New_York")
        controller.chooseOffset(Endpoint.START, early)
        controller.chooseOffset(Endpoint.END, early)
        controller.review(); runCurrent()
        assertNull(editor.review)
        assertEquals(MeetingScheduleInputError.END_NOT_AFTER_START, editor.feedback.errors[END_TIME])
    }

    @Test fun `review uses actual instants is read only and dirty cancel can keep or discard`() = runTest {
        val controller = open()
        fill(controller, start = "01:45", end = "01:30")
        controller.edit(TITLE, "  Reviewed event  ")
        controller.chooseOffset(Endpoint.START, early)
        controller.chooseOffset(Endpoint.END, late)
        controller.review()
        assertTrue(editor.busy)
        assertFalse(controller.requestClose())
        controller.review()
        runCurrent()
        val review = assertNotNull(editor.review)
        assertEquals(2, synthetic.readCount)
        assertEquals("Reviewed event", review.title)
        assertEquals(Instant.parse("2026-11-01T05:45:00Z").toEpochMilli(), review.startEpochMillis)
        assertEquals(Instant.parse("2026-11-01T06:30:00Z").toEpochMilli(), review.endEpochMillis)
        controller.edit(TITLE, "Not accepted in review")
        controller.chooseOffset(Endpoint.END, early)
        assertEquals(review, editor.review)
        assertEquals("  Reviewed event  ", editor.form.title)
        assertEquals(late, editor.form.endOffset)
        assertFalse(controller.requestClose())
        assertTrue(editor.discardPending)
        controller.keepEditing()
        assertEquals(review, editor.review)
        controller.backToEdit()
        assertNull(editor.review)
        assertFalse(controller.requestClose())
        controller.discard()
        assertFalse(state.hasEditor)
        controller.open(synthetic.id); runCurrent()
        assertEquals(MeetingScheduleForm(synthetic.schedule.title), editor.form)
    }

    @Test fun `open verifies meeting id and review rereads exact current transcript`() = runTest {
        val controller = controller()
        synthetic.current = synthetic.meeting.copy(id = "different")
        controller.open(synthetic.id); runCurrent()
        assertFalse(state.hasEditor)
        assertTrue(state.sourceUnavailable)
        controller.onPreview(synthetic.preview.copy(batchId = 2))
        synthetic.current = synthetic.meeting
        controller.open(synthetic.id.copy(batch = 2)); runCurrent()
        fill(controller, zone = "UTC", end = "02:30")
        synthetic.current = synthetic.meeting.copy(transcript = synthetic.meeting.transcript + "\n")
        controller.review(); runCurrent()
        assertTrue(editor.invalid)
        assertNull(editor.review)
        synthetic.current = synthetic.meeting
        controller.review(); runCurrent()
        assertNull(editor.review)
        assertEquals(3, synthetic.readCount)
    }

    @Test fun `loaded source change revokes visible review and newer batch blocks stale callbacks`() = runTest {
        val controller = open()
        fill(controller, zone = "UTC", end = "02:30")
        controller.review(); runCurrent()
        assertNotNull(editor.review)
        controller.sourceLoaded(synthetic.meeting.copy(summary = "Updated minutes"))
        assertNotNull(editor.review)
        controller.sourceLoaded(synthetic.meeting.copy(transcript = "Edited"))
        assertNull(editor.review)
        assertTrue(editor.invalid)
        controller.onPreview(synthetic.preview.copy(batchId = 2))
        controller.onPreview(synthetic.preview)
        controller.open(synthetic.id); runCurrent()
        assertNull(state.editor)
        controller.open(synthetic.id.copy(batch = 2)); runCurrent()
        assertEquals(2L, editor.id.batch)
    }

    @Test fun `noncooperative open cannot replace a newer batch and review cannot return after leaving`() = runTest {
        val controller = controller()
        lateinit var pending: Continuation<MeetingView?>
        synthetic.read = { suspendCoroutine { pending = it } }
        controller.open(synthetic.id); runCurrent()
        assertTrue(state.opening)
        controller.onPreview(synthetic.preview.copy(batchId = 2))
        synthetic.read = { synthetic.meeting }
        controller.open(synthetic.id.copy(batch = 2)); runCurrent()
        pending.resume(synthetic.meeting); runCurrent()
        assertEquals(2L, editor.id.batch)
        fill(controller, zone = "UTC", end = "02:30")
        synthetic.read = { suspendCoroutine { pending = it } }
        controller.review(); runCurrent()
        assertTrue(editor.busy)
        controller.detachPage(); controller.attachPage()
        pending.resume(synthetic.meeting); runCurrent()
        assertFalse(state.hasEditor)
    }

    @Test fun `load and polling revoke review and both editors exclude new extraction and each other`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scheduled = synthetic
        var preparations = 0
        val repo = FakeMeetingTodoRepository()
        val vm = MeetingDetailViewModel(SavedStateHandle(mapOf("meetingId" to scheduled.meeting.id)), scheduled.store,
            DocumentAiRunner { error("No generation") }, FakeOnlineAudio(), object : MeetingActionExtractor {
                override suspend fun prepare(): PreparedMeetingActionExtraction {
                    preparations++
                    return object : PreparedMeetingActionExtraction {
                        override val target = MeetingActionTarget("Synthetic", "fake", "https://endpoint.invalid")
                        override suspend fun extract(snapshot: MeetingTranscriptSnapshot) = scheduled.result
                    }
                }
            }, repo)
        try {
            fun extract() {
                vm.prepareActions(); runCurrent()
                vm.confirmActions(checkNotNull(vm.state.value.actions.confirmationIdentity)); runCurrent()
            }
            vm.attachActions(); runCurrent(); extract()
            fun id() = scheduled.id.copy(batch = vm.state.value.actions.batchId)
            vm.editCandidateTodo(0)
            vm.editCandidateSchedule(id()); runCurrent()
            assertNotNull(vm.state.value.meetingTodos.editor)
            assertFalse(vm.state.value.meetingSchedule.hasEditor)
            assertTrue(vm.requestCloseTodoEditor())
            vm.editCandidateSchedule(id())
            vm.editCandidateTodo(0); vm.restoreTodoDraft(); vm.prepareActions(); runCurrent()
            assertNull(vm.state.value.meetingTodos.editor)
            assertNotNull(vm.state.value.meetingSchedule.editor)
            assertEquals(1, preparations)
            fun review() {
                mapOf(ZONE to "UTC", START_DATE to "2026-11-01", END_DATE to "2026-11-01",
                    START_TIME to "01:30", END_TIME to "02:30").forEach(vm::editScheduleField)
                vm.reviewCandidateSchedule(); runCurrent()
                assertNotNull(vm.state.value.meetingSchedule.editor?.review)
            }
            review()
            scheduled.read = { error("Load failed") }
            vm.load(); runCurrent()
            assertTrue(assertNotNull(vm.state.value.meetingSchedule.editor).invalid)
            assertNull(vm.state.value.meetingSchedule.editor?.review)
            scheduled.read = { scheduled.current }
            assertFalse(vm.requestCloseScheduleEditor()); vm.discardScheduleDraft(); extract()
            vm.editCandidateSchedule(id()); runCurrent(); review()
            scheduled.current = scheduled.meeting.copy(transcript = "Changed while previewing")
            advanceTimeBy(501); runCurrent()
            assertTrue(assertNotNull(vm.state.value.meetingSchedule.editor).invalid)
            assertNull(vm.state.value.meetingSchedule.editor?.review)
            assertEquals(MeetingActionError.SOURCE_CHANGED, vm.state.value.actions.error)
            assertTrue(repo.calls.isEmpty())
            assertEquals(0, repo.otherCalls)
        } finally {
            vm.closeActions(); vm.viewModelScope.cancel(); Dispatchers.resetMain()
        }
    }

    @Test fun `calendar handoff requires a current one-shot confirmation and fresh read`() = runTest {
        val controller = open()
        val calls = mutableListOf<dev.aiharness.core.workspace.MeetingScheduleDraft.Validated>()
        val handoff = MeetingScheduleCalendarHandoff({ true }, { {} }) { calls += it; null }
        controller.requestCalendarHandoff(editor)
        assertNull(editor.calendarConfirmation)
        review(controller)
        val accepted = assertNotNull(editor.review)
        controller.requestCalendarHandoff(editor)
        val cancelled = assertNotNull(editor.calendarConfirmation)
        controller.dismissCalendarHandoff(cancelled)
        controller.requestCalendarHandoff(editor)
        val next = assertNotNull(editor.calendarConfirmation)
        controller.confirmCalendarHandoff(cancelled, handoff)
        controller.dismissCalendarHandoff(cancelled)
        runCurrent()
        assertEquals(2, synthetic.readCount)
        assertTrue(calls.isEmpty())
        controller.confirmCalendarHandoff(next, handoff)
        assertTrue(editor.checkingCalendar)
        controller.confirmCalendarHandoff(next, handoff)
        runCurrent()
        controller.confirmCalendarHandoff(next, handoff)
        runCurrent()
        assertEquals(3, synthetic.readCount)
        assertEquals(listOf(accepted), calls)
        assertTrue(calls.single() === accepted)
        assertEquals(accepted, editor.review)
        assertFalse(editor.checkingCalendar)
    }

    @Test fun `fresh handoff read rejects another meeting or changed transcript without relying on polling`() = runTest {
        val controller = open()
        val handoff = noLaunch()
        for ((i, invalid) in listOf(synthetic.meeting.copy(id = "other"), synthetic.meeting.copy(transcript = "New transcript")).withIndex()) {
            val batch = i + 1L
            if (i > 0) {
                synthetic.current = synthetic.meeting
                controller.onPreview(synthetic.preview.copy(batchId = batch))
                controller.open(synthetic.id.copy(batch = batch)); runCurrent()
            }
            review(controller)
            controller.requestCalendarHandoff(editor)
            synthetic.current = invalid
            controller.confirmCalendarHandoff(assertNotNull(editor.calendarConfirmation), handoff); runCurrent()
            assertNull(editor.review)
            assertTrue(editor.invalid)
            assertFalse(editor.checkingCalendar)
            assertEquals("Proposed event", editor.form.title)
        }
    }

    @Test fun `late read cannot launch after pause and resume edit discard batch source update or detach and reattach`() = runTest {
        for (interrupt in listOf<(MeetingScheduleController) -> Unit>(
            { it.cancelCalendarHandoff() }, // Host observes pause before resume, even if the page is current again.
            { it.backToEdit(); it.edit(TITLE, "Changed") },
            { it.requestClose(); it.discard() },
            { it.onPreview(synthetic.preview.copy(batchId = 2)) },
            { it.sourceLoaded(synthetic.meeting.copy(transcript = "Updated")) },
            { it.detachPage(); it.attachPage() },
        )) {
            synthetic.read = { synthetic.meeting }
            val controller = open()
            review(controller)
            controller.requestCalendarHandoff(editor)
            lateinit var pending: Continuation<MeetingView?>
            synthetic.read = { suspendCoroutine { pending = it } }
            controller.confirmCalendarHandoff(assertNotNull(editor.calendarConfirmation), noLaunch()); runCurrent()
            interrupt(controller)
            pending.resume(synthetic.meeting); runCurrent()
            assertTrue(state.editor?.checkingCalendar != true)
            assertNull(state.editor?.calendarConfirmation)
        }
    }

    @Test fun `final page guard rejects an otherwise valid read and launch failures keep review`() = runTest {
        val controller = open()
        review(controller)
        val accepted = assertNotNull(editor.review)
        var currentPage = true
        controller.requestCalendarHandoff(editor)
        controller.confirmCalendarHandoff(assertNotNull(editor.calendarConfirmation), noLaunch { currentPage })
        currentPage = false
        runCurrent()
        assertFalse(editor.checkingCalendar)
        assertEquals(accepted, editor.review)
        val form = editor.form
        for (failure in MeetingScheduleCalendarLaunchResult.entries) {
            controller.requestCalendarHandoff(editor)
            controller.confirmCalendarHandoff(assertNotNull(editor.calendarConfirmation), MeetingScheduleCalendarHandoff({ true }, { {} }) {
                assertEquals(accepted, it)
                failure
            })
            runCurrent()
            assertEquals(failure, editor.calendarFailure)
            assertEquals(form, editor.form)
            assertEquals(accepted, editor.review)
            assertNull(editor.calendarConfirmation)
        }
    }

    private fun noLaunch(isCurrentPage: () -> Boolean = { true }) = MeetingScheduleCalendarHandoff(isCurrentPage, { {} }) {
        throw AssertionError("Stale or unconfirmed calendar handoff")
    }

    private fun TestScope.review(controller: MeetingScheduleController) {
        fill(controller, zone = "UTC", end = "02:30")
        controller.review(); runCurrent()
        assertNotNull(editor.review)
    }

    private fun TestScope.controller() = synthetic.controller(backgroundScope) { state = it }
    private fun TestScope.open() = controller().also { it.open(synthetic.id); runCurrent() }

    private fun fill(controller: MeetingScheduleController, zone: String = "America/New_York", date: String = "2026-11-01",
        start: String = "01:30", end: String = "01:30") {
        mapOf(ZONE to zone, START_DATE to date, START_TIME to start, END_DATE to date, END_TIME to end)
            .forEach(controller::edit)
    }
}
