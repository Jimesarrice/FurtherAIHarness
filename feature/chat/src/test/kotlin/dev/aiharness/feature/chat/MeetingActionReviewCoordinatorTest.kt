package dev.aiharness.feature.chat

import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.feature.chat.MeetingActionReviewCoordinator.State
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class MeetingActionReviewCoordinatorTest {
    private val quote = "Draft the sample summary."
    private val meeting = MeetingView("synthetic-meeting", "Sample", "$quote\nNo date set.", "")
    private val original = snapshot()
    private val other = snapshot(meeting.copy(id = "other-synthetic-meeting"))
    private val edited = snapshot(meeting.copy(transcript = "$quote\nNo date yet."))

    @Test
    fun `generation uses original snapshot and must wait for independent exact ID reread`() = runTest {
        val fake = Fixture(this)
        val generation = LateValue<String>()
        val reread = LateValue<MeetingTranscriptSnapshot?>()
        fake.read = { if (fake.readIds.size == 1) original else reread.await() }
        fake.generate = { generation.await() }

        fake.start()
        assertEquals(listOf(meeting.id), fake.readIds)
        assertSame(original, fake.generatedFor.single())
        assertEquals(State.Loading, fake.state)

        generation.returnValue(response())
        runCurrent()
        assertEquals(listOf(meeting.id, meeting.id), fake.readIds)
        assertEquals(State.Loading, fake.state)

        reread.returnValue(snapshot(meeting.copy(title = "Renamed after generation")))
        runCurrent()
        val result = assertIs<State.Ready>(fake.state).proposals
        assertEquals(original.source, result.source)
        assertEquals(quote, result.candidates.single().evidence.single().quote)
        assertFailsWith<UnsupportedOperationException> { (result.candidates as MutableList).clear() }
    }

    @Test
    fun `missing or wrong initial ID never starts generation even when text matches`() = runTest {
        val fake = Fixture(this)
        for (bad in listOf(null, other)) {
            fake.read = { bad }
            fake.start()
            assertEquals(State.Unavailable, fake.state)
        }
        assertEquals(listOf(meeting.id, meeting.id), fake.readIds)
        assertTrue(fake.generatedFor.isEmpty())
    }

    @Test
    fun `missing wrong ID or edited transcript at final reread rejects proposals`() = runTest {
        for (bad in listOf(null, other, edited)) {
            val fake = Fixture(this)
            fake.read = { if (fake.readIds.size == 1) original else bad }
            fake.start()
            assertEquals(listOf(meeting.id, meeting.id), fake.readIds)
            assertSame(original, fake.generatedFor.single())
            assertEquals(State.Unavailable, fake.state)
        }
    }

    @Test
    fun `strict parser rejects fenced response and a model claimed alternate target`() = runTest {
        val fake = Fixture(this)
        for (bad in listOf("```json\n${response()}\n```", response(other))) {
            fake.generate = { bad }
            fake.start()
            assertEquals(State.Unavailable, fake.state)
        }
        assertEquals(List(4) { meeting.id }, fake.readIds)
    }

    @Test
    fun `cancel during initial read prevents late generation and allows retry`() = runTest {
        val fake = Fixture(this)
        val initial = LateValue<MeetingTranscriptSnapshot?>()
        fake.read = { initial.await() }
        fake.start()
        fake.coordinator.cancel(fake.page)
        assertEquals(State.Idle, fake.state)

        initial.returnValue(original)
        runCurrent()
        assertTrue(initial.returned)
        assertEquals(State.Idle, fake.state)
        assertTrue(fake.generatedFor.isEmpty())
        fake.read = { original }
        fake.start()
        assertIs<State.Ready>(fake.state)
    }

    @Test
    fun `cancel drops loading and a generation that returns despite cancellation cannot reread`() = runTest {
        val fake = Fixture(this)
        val late = LateValue<String>()
        fake.generate = { late.await() }
        fake.start()
        assertEquals(State.Loading, fake.state)
        fake.coordinator.cancel(fake.page)
        assertEquals(State.Idle, fake.state)

        late.returnValue(response())
        runCurrent()
        assertTrue(late.returned)
        assertEquals(listOf(meeting.id), fake.readIds)
        assertEquals(State.Idle, fake.state)
    }

    @Test
    fun `superseding with identical input ignores old completion without clearing new loading`() = runTest {
        val fake = Fixture(this)
        val old = LateValue<String>()
        val next = LateValue<String>()
        fake.generate = { if (fake.generatedFor.size == 1) old.await() else next.await() }
        fake.start()
        fake.start()

        old.returnValue(response())
        runCurrent()
        assertTrue(old.returned)
        assertEquals(State.Loading, fake.state)
        assertEquals(listOf(meeting.id, meeting.id), fake.readIds)
        next.returnValue(response())
        runCurrent()
        assertIs<State.Ready>(fake.state)
        assertEquals(List(3) { meeting.id }, fake.readIds)
    }

    @Test
    fun `old final reread after leaving and reopening same chat cannot replace fresh proposals`() = runTest {
        val fake = Fixture(this)
        val late = LateValue<MeetingTranscriptSnapshot?>()
        fake.read = { if (fake.readIds.size == 2) late.await() else original }
        fake.start()
        assertEquals(State.Loading, fake.state)
        fake.coordinator.leave(fake.page)
        assertEquals(State.Idle, fake.state)
        fake.coordinator.start(fake.page, meeting.id)
        assertEquals(2, fake.readIds.size)

        val reopened = fake.coordinator.activate(fake.page.sessionId)
        fake.generate = { response(title = "New proposal") }
        fake.coordinator.start(reopened, meeting.id)
        val current = assertIs<State.Ready>(fake.state)
        fake.coordinator.leave(fake.page)
        fake.coordinator.cancel(fake.page)
        fake.coordinator.start(fake.page, meeting.id)
        late.returnValue(original)
        runCurrent()
        assertTrue(late.returned)
        assertSame(current, fake.state)
        assertEquals("New proposal", current.proposals.candidates.single().title)
        assertEquals(List(4) { meeting.id }, fake.readIds)
    }

    @Test
    fun `completed proposals clear on new request cancel chat switch and exit`() = runTest {
        val fake = Fixture(this)
        fake.start()
        assertIs<State.Ready>(fake.state)
        val late = LateValue<String>()
        fake.generate = { late.await() }
        fake.start()
        assertEquals(State.Loading, fake.state)
        fake.coordinator.activate("another-chat")
        assertEquals(State.Idle, fake.state)
        late.returnValue(response())
        runCurrent()
        assertTrue(late.returned)
        assertEquals(State.Idle, fake.state)
        assertEquals(List(3) { meeting.id }, fake.readIds)

        val page = fake.coordinator.activate("another-chat")
        fake.generate = { response() }
        fake.coordinator.start(page, meeting.id)
        assertIs<State.Ready>(fake.state)
        fake.coordinator.cancel(page)
        assertEquals(State.Idle, fake.state)
        fake.coordinator.start(page, meeting.id)
        assertIs<State.Ready>(fake.state)
        fake.coordinator.leave(page)
        assertEquals(State.Idle, fake.state)
    }

    @Test
    fun `initial read generation and final read failures clear loading and do not leak errors`() = runTest {
        val fake = Fixture(this)
        fake.read = { error("private read failure") }
        fake.start()
        assertEquals(State.Unavailable, fake.state)
        assertTrue(fake.generatedFor.isEmpty())

        fake.read = { original }
        fake.generate = { error("private generation failure") }
        fake.start()
        assertEquals(State.Unavailable, fake.state)
        assertEquals(2, fake.readIds.size)

        fake.generate = { response() }
        fake.read = { if (fake.readIds.size == 3) original else error("private reread failure") }
        fake.start()
        assertEquals(State.Unavailable, fake.state)
        assertEquals(4, fake.readIds.size)

        fake.read = { original }
        fake.start()
        assertIs<State.Ready>(fake.state)
    }

    @Test
    fun `dependency and owner scope cancellation do not publish or strand loading on return`() = runTest {
        val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val fake = Fixture(owner)
        fake.generate = { throw CancellationException("cancelled by fake") }
        fake.start()
        assertEquals(State.Idle, fake.state)

        val late = LateValue<String>()
        fake.generate = { late.await() }
        fake.start()
        owner.cancel()
        late.returnValue(response())
        runCurrent()
        assertTrue(late.returned)
        assertEquals(State.Idle, fake.state)
        assertEquals(List(2) { meeting.id }, fake.readIds)
        fake.start() // The owner can no longer run a request.
        assertEquals(State.Idle, fake.state)
        assertEquals(List(2) { meeting.id }, fake.readIds)
    }

    private inner class Fixture(scope: CoroutineScope) {
        val readIds = mutableListOf<String>()
        val generatedFor = mutableListOf<MeetingTranscriptSnapshot>()
        var read: suspend () -> MeetingTranscriptSnapshot? = { original }
        var generate: suspend (MeetingTranscriptSnapshot) -> String = { response(it) }
        val coordinator = MeetingActionReviewCoordinator(scope, { id ->
            readIds += id
            read()
        }, { input ->
            generatedFor += input
            generate(input)
        })
        val page = coordinator.activate("synthetic-chat")
        val state get() = coordinator.state.value
        fun start() = coordinator.start(page, meeting.id)
    }

    /** Deliberately does not register for cancellation; tests prove the fake actually returns. */
    private class LateValue<T> {
        private lateinit var continuation: Continuation<T>
        var returned = false
            private set

        suspend fun await(): T = suspendCoroutine<T> { continuation = it }.also { returned = true }
        fun returnValue(value: T) = continuation.resume(value)
    }

    private fun snapshot(view: MeetingView = meeting) = MeetingTranscriptSnapshot.capture(view)

    private fun response(binding: MeetingTranscriptSnapshot = original, title: String = "Draft summary") =
        """{"version":1,"source":{"meetingId":"${binding.source.meetingId}","transcriptSha256":"${binding.source.transcriptSha256}"},"candidates":[{"kind":"todo","title":"$title","assigneeText":null,"timeText":null,"uncertainties":[],"evidence":[{"startUtf16":0,"endUtf16":${quote.length},"quote":"$quote"}]}]}"""
}
