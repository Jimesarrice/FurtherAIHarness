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

class RealtimeDictationDeliveryDeadlineTest {
    @Test
    fun `idle capture fails at the inclusive deadline only when called`() = with(Fixture()) {
        val handle = session.begin(port)
        val before = session.snapshot
        clock += TIMEOUT - 1.nanoseconds
        session.tick(handle)
        assertSame(before, session.snapshot)
        clock += 1.nanoseconds
        assertSame(before, session.snapshot)
        session.tick(handle)
        assertExpired(handle, before.id)
        clock += TIMEOUT
        session.tick(handle)
        session.onFrame(handle, CREATED)
        session.onEof(handle)
        assertExpired(handle, before.id)
    }

    @Test
    fun `late created frame does not emit update even without a tick`() = with(Fixture()) {
        val handle = session.begin(port)
        val id = session.snapshot.id
        clock += TIMEOUT + 1.nanoseconds
        session.onFrame(handle, CREATED)
        assertExpired(handle, id)
    }

    @Test
    fun `update ack at deadline cannot activate its binding`() = with(Fixture()) {
        val handle = session.begin(port)
        val id = session.snapshot.id
        clock += 4.seconds
        session.onFrame(handle, CREATED)
        clock += 6.seconds
        session.onFrame(handle, UPDATED)
        session.audio(handle)
        assertExpired(handle, id, observations = listOf("session.update"))
    }

    @Test
    fun `audio expires the active binding without refreshing the deadline`() = with(Fixture()) {
        val handle = session.begin(port)
        val id = session.snapshot.id
        clock += 8.seconds
        draft(handle)
        clock += TIMEOUT - 8.seconds - 1.nanoseconds
        session.audio(handle)
        assertEquals(listOf("session.update", APPEND), port.types)
        clock += 1.nanoseconds
        session.audio(handle)
        assertExpired(handle, id, FINALS, listOf("session.update", APPEND))
    }

    @Test
    fun `overdue finish request is EOF not a finish observation`() = with(Fixture()) {
        val handle = session.begin(port)
        val id = session.snapshot.id
        draft(handle)
        clock += TIMEOUT
        session.requestFinish(handle)
        assertExpired(handle, id, FINALS, listOf("session.update"))
    }

    @Test
    fun `finish requested before the deadline still fails without a terminal frame`() = with(Fixture()) {
        val handle = session.begin(port)
        val id = session.snapshot.id
        draft(handle)
        clock += TIMEOUT - 1.nanoseconds
        session.requestFinish(handle)
        assertEquals(Phase.LISTENING, session.snapshot.phase)
        clock += 1.nanoseconds
        session.tick(handle)
        session.onFrame(handle, FINISHED)
        assertExpired(handle, id, FINALS, listOf("session.update", "session.finish"))
    }

    @Test
    fun `terminal frame at deadline cannot complete or replace the draft outcome`() = with(Fixture()) {
        val handle = session.begin(port)
        val id = session.snapshot.id
        draft(handle)
        session.requestFinish(handle)
        session.onFrame(handle, SECOND_FINAL)
        clock += TIMEOUT
        session.onFrame(handle, FINISHED)
        assertExpired(handle, id, ALL_FINALS, listOf("session.update", "session.finish"))
    }

    @Test
    fun `clean completion before the deadline leaves later ticks inert`() = with(Fixture()) {
        val handle = session.begin(port)
        val id = session.snapshot.id
        draft(handle)
        session.requestFinish(handle)
        clock += TIMEOUT - 1.nanoseconds
        session.onFrame(handle, SECOND_FINAL)
        session.onFrame(handle, FINISHED)
        val terminal = session.snapshot
        assertEquals(Snapshot(id, Phase.COMPLETED, finals = ALL_FINALS), terminal)
        clock += 1.nanoseconds
        session.tick(handle)
        assertSame(terminal, session.snapshot)
        port.assertCalls(handle, "session.update", "session.finish", CLOSED)
    }

    @Test
    fun `direct Stop Cancel and EOF retain their semantics without reading the clock`() {
        val cases = listOf(
            RealtimeDictationDeliverySession::stop to Snapshot(phase = Phase.FAILED, finals = FINALS, failure = STOPPED),
            RealtimeDictationDeliverySession::cancel to Snapshot(phase = Phase.CANCELLED),
            RealtimeDictationDeliverySession::onEof to Snapshot(phase = Phase.FAILED, finals = FINALS, failure = INVALID),
        )
        for ((action, expected) in cases) with(Fixture()) {
            val handle = session.begin(port)
            val id = session.snapshot.id
            draft(handle)
            clock += TIMEOUT
            val reads = clock.reads
            action(session, handle)
            session.tick(handle)
            assertEquals(reads, clock.reads)
            assertEquals(expected.copy(id = id), session.snapshot)
            port.assertCalls(handle, "session.update", CLOSED)
        }
    }

    @Test
    fun `replacement gets a new deadline and stale or foreign handles never read its clock`() = with(Fixture()) {
        val old = session.begin(port)
        session.onFrame(old, CREATED)
        clock += TIMEOUT
        val nextPort = Port()
        val next = session.begin(nextPort)
        val id = session.snapshot.id
        val otherClock = CountingClock()
        val foreign = RealtimeDictationDeliverySession(TIMEOUT, otherClock).begin(Port())
        val reads = clock.reads
        session.tryExpiryInputs(old)
        session.tryExpiryInputs(foreign)
        assertEquals(reads, clock.reads)
        port.assertCalls(old, "session.update", CLOSED)
        session.onFrame(next, CREATED) // Same wire ID as before.
        session.onFrame(next, UPDATED)
        clock += TIMEOUT
        val before = session.snapshot
        val dueReads = clock.reads
        session.tryExpiryInputs(old)
        session.tryExpiryInputs(foreign)
        assertSame(before, session.snapshot)
        assertEquals(dueReads, clock.reads)
        session.tick(next)
        assertEquals(Snapshot(id, Phase.FAILED, failure = INVALID), session.snapshot)
        nextPort.assertCalls(next, "session.update", CLOSED)
    }

    @Test
    fun `port reentry is rejected before time reads and cannot close twice`() = with(Fixture()) {
        lateinit var handle: CaptureHandle
        val reentrant = Port(onObserve = {
            clock += TIMEOUT // No post-callback expiry: the observation already happened.
            val reads = clock.reads
            val before = session.snapshot
            session.tryExpiryInputs(handle)
            assertFailsWith<IllegalStateException> { session.begin(port) }
            assertEquals(reads, clock.reads)
            assertSame(before, session.snapshot)
        }, onClose = {
            val reads = clock.reads
            val before = session.snapshot
            assertEquals(Phase.FAILED, before.phase)
            session.tryExpiryInputs(handle)
            session.onEof(handle)
            assertFailsWith<IllegalStateException> { session.begin(port) }
            assertEquals(reads, clock.reads)
            assertSame(before, session.snapshot)
            throw IllegalStateException("synthetic close failure")
        })
        handle = session.begin(reentrant)
        val id = session.snapshot.id
        session.onFrame(handle, CREATED)
        reentrant.assertCalls(handle, "session.update")
        session.tick(handle)
        session.tick(handle)
        reentrant.assertCalls(handle, "session.update", CLOSED)
        assertEquals(Snapshot(id, Phase.FAILED, failure = INVALID), session.snapshot)
        assertEquals(emptyList(), port.types)
    }

    @Test
    fun `rejects nonpositive or infinite timeout without reading time`() {
        val clock = CountingClock()
        for (timeout in listOf(Duration.ZERO, -1.nanoseconds, Duration.INFINITE, -Duration.INFINITE)) {
            assertFailsWith<IllegalArgumentException> { RealtimeDictationDeliverySession(timeout, clock) }
        }
        assertEquals(0, clock.reads)
    }

    private class Fixture {
        val clock = CountingClock()
        val session = RealtimeDictationDeliverySession(TIMEOUT, clock, handshakeTimeout = TIMEOUT, finishTimeout = TIMEOUT)
        val port = Port()

        fun draft(handle: CaptureHandle) {
            for (frame in listOf(CREATED, UPDATED, FIRST_COMMIT, FIRST_FINAL, SECOND_COMMIT, SECOND_PARTIAL)) {
                session.onFrame(handle, frame)
            }
            assertEquals(FINALS, session.snapshot.finals)
            assertEquals(mapOf(1 to SpeechInputEvent.Partial(1, "Draft text", SpeechInputRoute.CLOUD)), session.snapshot.partials)
        }

        fun assertExpired(
            handle: CaptureHandle,
            id: SpeechInputSession.Id?,
            finals: Map<Int, SpeechInputEvent.Final> = emptyMap(),
            observations: List<String> = emptyList(),
        ) {
            assertEquals(Snapshot(id, Phase.FAILED, finals = finals, failure = INVALID), session.snapshot)
            port.assertCalls(handle, *(observations + CLOSED).toTypedArray())
        }
    }

    private class CountingClock : TimeSource {
        private val source = TestTimeSource()
        var reads = 0
            private set

        operator fun plusAssign(duration: Duration) { source += duration }

        override fun markNow(): TimeMark {
            reads++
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
        private val onObserve: () -> Unit = {},
        private val onClose: () -> Unit = {},
    ) : RealtimeDictationDeliveryPort {
        private val calls = mutableListOf<Pair<CaptureHandle, String>>()
        val types: List<String> get() = calls.map { it.second }

        override fun observe(handle: CaptureHandle, encodedJson: String): Boolean {
            calls += handle to Json.parseToJsonElement(encodedJson).jsonObject.getValue("type").jsonPrimitive.content
            onObserve()
            return true
        }

        override fun closed(handle: CaptureHandle) {
            calls += handle to CLOSED
            onClose()
        }

        fun assertCalls(handle: CaptureHandle, vararg types: String) = assertEquals(types.map { handle to it }, calls)
    }

    private companion object {
        val TIMEOUT = 10.seconds
        val INVALID = SpeechInputEvent.Failed("realtime_dictation_result_invalid")
        val STOPPED = SpeechInputEvent.Failed("realtime_dictation_stopped")
        val FINALS = mapOf(0 to SpeechInputEvent.Final(0, "First final.", SpeechInputRoute.CLOUD))
        val ALL_FINALS = FINALS + (1 to SpeechInputEvent.Final(1, "Second final.", SpeechInputRoute.CLOUD))
        const val CLOSED = "closed"
        const val APPEND = "input_audio_buffer.append"
        const val CREATED = """{"type":"session.created","session":{"id":"shared-wire"}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"shared-wire"}}"""
        const val FINISHED = """{"type":"session.finished","event_id":"server_finish"}"""
        const val FIRST_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"first","previous_item_id":null}"""
        const val FIRST_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"first","content_index":0,"transcript":"First final."}"""
        const val SECOND_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"second","previous_item_id":"first"}"""
        const val SECOND_PARTIAL = """{"type":"conversation.item.input_audio_transcription.text","item_id":"second","content_index":0,"text":"Draft ","stash":"text"}"""
        const val SECOND_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"second","content_index":0,"transcript":"Second final."}"""

        fun RealtimeDictationDeliverySession.audio(handle: CaptureHandle) = onFixtureAudio(handle, byteArrayOf(1, 0), "fixture")

        fun RealtimeDictationDeliverySession.tryExpiryInputs(handle: CaptureHandle) {
            tick(handle)
            onFrame(handle, CREATED)
            audio(handle)
            requestFinish(handle)
        }
    }
}
