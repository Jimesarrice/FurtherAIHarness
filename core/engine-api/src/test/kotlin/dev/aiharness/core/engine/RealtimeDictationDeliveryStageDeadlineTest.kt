package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle
import dev.aiharness.core.engine.SpeechInputSession.Phase
import dev.aiharness.core.engine.SpeechInputSession.Snapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class RealtimeDictationDeliveryStageDeadlineTest {
    @Test
    fun `uncreated capture expires at the default five second handshake deadline`() = with(Fixture()) {
        val handle = begin()
        val listening = session.snapshot
        clock += 5.seconds - NS
        session.tick(handle)
        assertSame(listening, session.snapshot)
        clock += NS
        assertSame(listening, session.snapshot) // No autonomous expiration.
        session.tick(handle)
        session.onFrame(handle, CREATED)
        assertFailed(handle)
    }

    @Test
    fun `created at four seconds cannot extend handshake for an ack at the boundary`() = with(Fixture()) {
        val handle = begin()
        clock += 4.seconds
        session.onFrame(handle, CREATED)
        clock += 1.seconds
        session.onFrame(handle, UPDATED)
        assertFailed(handle, UPDATE)
    }

    @Test
    fun `a wrong update acknowledgment fails under the existing protocol`() = with(Fixture()) {
        val handle = begin()
        session.onFrame(handle, CREATED)
        clock += 1.seconds
        session.onFrame(handle, """{"type":"session.updated","session":{"id":"other"}}""")
        assertFailed(handle, UPDATE)
        session.audio(handle)
        assertFailed(handle, UPDATE)
    }

    @Test
    fun `fixture audio and finish check the handshake deadline before processing`() {
        val overdueInputs: List<RealtimeDictationDeliverySession.(CaptureHandle) -> Unit> = listOf(
            { audio(it) }, { requestFinish(it) },
        )
        for (input in overdueInputs) with(Fixture()) {
            val handle = begin()
            session.onFrame(handle, CREATED)
            clock += 5.seconds
            input(session, handle)
            assertFailed(handle, UPDATE)
        }
    }

    @Test
    fun `timely ack without any audio leaves the default thirty second capture cap`() = with(Fixture()) {
        val handle = begin()
        session.onFrame(handle, CREATED)
        clock += 5.seconds - NS
        session.onFrame(handle, UPDATED)
        val listening = session.snapshot
        clock += 25.seconds
        session.tick(handle)
        assertSame(listening, session.snapshot)
        clock += NS
        session.tick(handle)
        assertFailed(handle, UPDATE)
    }

    @Test
    fun `finish uses the default five seconds from inline acceptance not from invocation`() = with(Fixture()) {
        val handle = begin { type ->
            if (type == FINISH) clock += 2.seconds
            true
        }
        draft(handle)
        clock += 4.seconds
        session.requestFinish(handle)
        val listening = session.snapshot
        clock += 5.seconds - NS
        session.tick(handle)
        assertSame(listening, session.snapshot)
        clock += NS
        session.onFrame(handle, SECOND_FINAL)
        assertFailed(handle, UPDATE, FINISH, finals = FINALS)
    }

    @Test
    fun `terminal frame at the finish boundary cannot complete the capture`() = with(Fixture()) {
        val handle = begin()
        draft(handle)
        session.requestFinish(handle)
        clock += 5.seconds - NS
        session.onFrame(handle, SECOND_FINAL)
        assertEquals(ALL_FINALS, session.snapshot.finals)
        clock += NS
        session.onFrame(handle, FINISHED)
        assertFailed(handle, UPDATE, FINISH, finals = ALL_FINALS)
    }

    @Test
    fun `terminal frame one nanosecond before the finish boundary completes`() = with(Fixture()) {
        val handle = begin()
        draft(handle)
        session.requestFinish(handle)
        clock += 5.seconds - NS
        session.onFrame(handle, SECOND_FINAL)
        session.onFrame(handle, FINISHED)
        val completed = session.snapshot
        assertEquals(Snapshot(id, Phase.COMPLETED, finals = ALL_FINALS), completed)
        clock += NS
        session.tick(handle)
        assertSame(completed, session.snapshot)
        port.assertCalls(handle, UPDATE, FINISH, CLOSED)
    }

    @Test
    fun `rejected or throwing finish remains immediate EOF with no finish mark`() {
        val decisions: List<() -> Boolean> = listOf({ false }, { throw IllegalStateException("fixture failure") })
        for (decision in decisions) with(Fixture()) {
            val handle = begin { if (it == FINISH) decision() else true }
            draft(handle)
            val marks = clock.marks
            session.requestFinish(handle)
            assertEquals(marks, clock.marks)
            assertFailed(handle, UPDATE, FINISH, finals = FINALS)
        }
    }

    @Test
    fun `whole capture cap wins when the finish mark would expire later`() = with(Fixture()) {
        val handle = begin()
        draft(handle)
        clock += 28.seconds
        session.requestFinish(handle)
        clock += 2.seconds - NS
        session.onFrame(handle, SECOND_FINAL)
        assertEquals(ALL_FINALS, session.snapshot.finals)
        clock += NS
        session.onFrame(handle, FINISHED)
        assertFailed(handle, UPDATE, FINISH, finals = ALL_FINALS)
    }

    @Test
    fun `configured stage durations expire without a renewal from repeated finish`() = with(Fixture {
        RealtimeDictationDeliverySession(timeSource = it, handshakeTimeout = 2.seconds, finishTimeout = 3.seconds)
    }) {
        val unacked = begin()
        clock += 2.seconds
        session.tick(unacked)
        assertFailed(unacked)

        val handle = begin()
        draft(handle)
        session.requestFinish(handle)
        val marks = clock.marks
        clock += 3.seconds - NS
        session.requestFinish(handle)
        assertEquals(Phase.LISTENING, session.snapshot.phase)
        assertEquals(marks, clock.marks)
        clock += NS
        session.requestFinish(handle)
        assertFailed(handle, UPDATE, FINISH, finals = FINALS)
    }

    @Test
    fun `old and foreign handles cannot read or expire either current stage`() = with(Fixture()) {
        val old = begin()
        draft(old)
        session.requestFinish(old)
        val oldPort = port
        val handle = begin()
        val foreign = RealtimeDictationDeliverySession(timeSource = clock).begin(Port())
        fun checkIgnored() {
            val reads = clock.reads
            val before = session.snapshot
            for (wrong in listOf(old, foreign)) session.tryTimedInputs(wrong)
            assertSame(before, session.snapshot)
            assertEquals(reads, clock.reads)
            oldPort.assertCalls(old, UPDATE, FINISH, CLOSED)
        }
        clock += 5.seconds - NS
        checkIgnored()
        draft(handle)
        session.requestFinish(handle)
        clock += 5.seconds
        checkIgnored()
        session.onFrame(handle, SECOND_FINAL)
        assertFailed(handle, UPDATE, FINISH, finals = FINALS)
    }

    @Test
    fun `finish observation and original port close reject reentry before time reads`() = with(Fixture()) {
        lateinit var handle: CaptureHandle
        var reentriesChecked = 0
        fun assertNoReentry() {
            val before = session.snapshot
            val reads = clock.reads
            session.tryTimedInputs(handle)
            session.stop(handle)
            session.cancel(handle)
            session.onEof(handle)
            assertFailsWith<IllegalStateException> { session.begin(Port()) }
            assertEquals(reads, clock.reads)
            assertSame(before, session.snapshot)
            reentriesChecked++
        }
        handle = begin(onClose = { assertNoReentry() }) {
            if (it == FINISH) {
                clock += 5.seconds
                assertNoReentry()
            }
            true
        }
        draft(handle)
        session.requestFinish(handle)
        assertEquals(Phase.LISTENING, session.snapshot.phase)
        port.assertCalls(handle, UPDATE, FINISH)
        clock += 5.seconds
        session.tick(handle)
        session.onEof(handle)
        assertFailed(handle, UPDATE, FINISH, finals = FINALS)
        assertEquals(2, reentriesChecked)
    }

    @Test
    fun `stop cancel and EOF at a stage deadline do not check time or send finish`() {
        val actions = listOf(
            RealtimeDictationDeliverySession::stop to Snapshot(phase = Phase.FAILED, failure = STOPPED),
            RealtimeDictationDeliverySession::cancel to Snapshot(phase = Phase.CANCELLED),
            RealtimeDictationDeliverySession::onEof to Snapshot(phase = Phase.FAILED, failure = INVALID),
        )
        for ((action, expected) in actions) for (finishing in listOf(false, true)) with(Fixture()) {
            val handle = begin()
            val observations = if (finishing) {
                draft(handle)
                session.requestFinish(handle)
                listOf(UPDATE, FINISH)
            } else {
                session.onFrame(handle, CREATED)
                listOf(UPDATE)
            }
            clock += 5.seconds
            val reads = clock.reads
            action(session, handle)
            session.tick(handle)
            assertEquals(reads, clock.reads)
            val finals = if (finishing && expected.phase == Phase.FAILED) FINALS else emptyMap()
            assertEquals(expected.copy(id = id, finals = finals), session.snapshot)
            port.assertCalls(handle, *(observations + CLOSED).toTypedArray())
        }
    }

    @Test
    fun `rejects nonpositive and infinite stage durations without reading time`() {
        val clock = CountingClock()
        for (invalid in listOf(Duration.ZERO, -NS, Duration.INFINITE, -Duration.INFINITE)) {
            assertFailsWith<IllegalArgumentException> {
                RealtimeDictationDeliverySession(timeSource = clock, handshakeTimeout = invalid)
            }
            assertFailsWith<IllegalArgumentException> {
                RealtimeDictationDeliverySession(timeSource = clock, finishTimeout = invalid)
            }
        }
        assertEquals(0, clock.reads)
    }

    private class Fixture(makeSession: (CountingClock) -> RealtimeDictationDeliverySession = {
        RealtimeDictationDeliverySession(timeSource = it)
    }) {
        val clock = CountingClock()
        val session = makeSession(clock)
        lateinit var port: Port
        var id: SpeechInputSession.Id? = null

        fun begin(onClose: () -> Unit = {}, onObserve: (String) -> Boolean = { true }): CaptureHandle {
            port = Port(onClose, onObserve)
            return session.begin(port).also { id = session.snapshot.id }
        }

        fun draft(handle: CaptureHandle) {
            for (frame in listOf(CREATED, UPDATED, FIRST_COMMIT, FIRST_FINAL, SECOND_COMMIT, SECOND_PARTIAL)) {
                session.onFrame(handle, frame)
            }
            assertEquals(FINALS, session.snapshot.finals)
            assertEquals(mapOf(1 to SpeechInputEvent.Partial(1, "Preview text", SpeechInputRoute.CLOUD)), session.snapshot.partials)
        }

        fun assertFailed(handle: CaptureHandle, vararg observed: String, finals: Map<Int, SpeechInputEvent.Final> = emptyMap()) {
            assertEquals(Snapshot(id, Phase.FAILED, finals = finals, failure = INVALID), session.snapshot)
            port.assertCalls(handle, *observed, CLOSED)
        }
    }

    private class CountingClock : TimeSource {
        private val source = TestTimeSource()
        var reads = 0
            private set
        var marks = 0
            private set

        operator fun plusAssign(duration: Duration) { source += duration }

        override fun markNow(): TimeMark {
            reads++
            marks++
            val mark = source.markNow()
            return object : TimeMark {
                override fun elapsedNow(): Duration {
                    reads++
                    return mark.elapsedNow()
                }
            }
        }
    }

    private class Port(
        private val onClose: () -> Unit = {},
        private val onObserve: (String) -> Boolean = { true },
    ) : RealtimeDictationDeliveryPort {
        private val calls = mutableListOf<Pair<CaptureHandle, String>>()

        override fun observe(handle: CaptureHandle, encodedJson: String): Boolean {
            val type = Json.parseToJsonElement(encodedJson).jsonObject.getValue("type").jsonPrimitive.content
            calls += handle to type
            return onObserve(type)
        }

        override fun closed(handle: CaptureHandle) {
            calls += handle to CLOSED
            onClose()
        }

        fun assertCalls(handle: CaptureHandle, vararg types: String) = assertEquals(types.map { handle to it }, calls)
    }

    private companion object {
        val NS = 1.nanoseconds
        val INVALID = SpeechInputEvent.Failed("realtime_dictation_result_invalid")
        val STOPPED = SpeechInputEvent.Failed("realtime_dictation_stopped")
        val FINALS = mapOf(0 to SpeechInputEvent.Final(0, "First final.", SpeechInputRoute.CLOUD))
        val ALL_FINALS = FINALS + (1 to SpeechInputEvent.Final(1, "Second final.", SpeechInputRoute.CLOUD))
        const val UPDATE = "session.update"
        const val FINISH = "session.finish"
        const val CLOSED = "closed"
        const val CREATED = """{"type":"session.created","session":{"id":"fixture"}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"fixture"}}"""
        const val FINISHED = """{"type":"session.finished","event_id":"server_finish"}"""
        const val FIRST_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"first","previous_item_id":null}"""
        const val FIRST_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"first","content_index":0,"transcript":"First final."}"""
        const val SECOND_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"second","previous_item_id":"first"}"""
        const val SECOND_PARTIAL = """{"type":"conversation.item.input_audio_transcription.text","item_id":"second","content_index":0,"text":"Preview ","stash":"text"}"""
        const val SECOND_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"second","content_index":0,"transcript":"Second final."}"""

        fun RealtimeDictationDeliverySession.audio(handle: CaptureHandle) = onFixtureAudio(handle, byteArrayOf(1, 0), "fixture")

        fun RealtimeDictationDeliverySession.tryTimedInputs(handle: CaptureHandle) {
            tick(handle)
            onFrame(handle, UPDATED)
            audio(handle)
            requestFinish(handle)
        }
    }
}
