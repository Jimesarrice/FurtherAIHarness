package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.SpeechInputSession.Phase
import dev.aiharness.core.engine.SpeechInputSession.Snapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import org.junit.Test

class RealtimeDictationDeliverySessionTest {
    @Test
    fun `update rejection or exception retires its original binding before any audio or ack`() {
        for (observe in rejectionModes()) {
            val session = RealtimeDictationDeliverySession()
            val port = RecordingPort(observe = observe)
            val handle = session.begin(port)
            val id = session.snapshot.id
            session.audio(handle)
            session.requestFinish(handle)
            port.assertObservations(handle, closed = false)

            session.onFrame(handle, CREATED)
            val failed = Snapshot(id, Phase.FAILED, failure = INVALID)
            port.assertRetired(session, handle, failed, "session.update")
        }
    }

    @Test
    fun `audio rejection or exception clears pending text but keeps accepted finals`() {
        for (observe in rejectionModes()) {
            val session = RealtimeDictationDeliverySession()
            val port = RecordingPort(observe = { it != APPEND || observe(it) })
            val handle = session.begin(port)
            val id = session.snapshot.id
            session.feedDraft(handle)
            session.onFixtureAudio(handle, byteArrayOf(1), "fixture") // Not encoded, not a port failure.
            assertEquals(Snapshot(id, Phase.LISTENING, PARTIALS, FINALS), session.snapshot)
            port.assertObservations(handle, "session.update", closed = false)

            session.audio(handle)
            port.assertRetired(session, handle, Snapshot(id, Phase.FAILED, finals = FINALS, failure = INVALID), "session.update", APPEND)
        }
    }

    @Test
    fun `finish rejection or exception is abnormal EOF and not an acknowledgment`() {
        for (observe in rejectionModes()) {
            val session = RealtimeDictationDeliverySession()
            val port = RecordingPort(observe = { it != "session.finish" || observe(it) })
            val handle = session.begin(port)
            val id = session.snapshot.id
            session.feedDraft(handle)
            session.requestFinish(handle)
            port.assertRetired(session, handle, Snapshot(id, Phase.FAILED, finals = FINALS, failure = INVALID), "session.update", "session.finish")
        }
    }

    @Test
    fun `Stop Cancel and EOF never produce finish and close after establishing draft semantics`() {
        val exits = listOf(
            RealtimeDictationDeliverySession::stop to Snapshot(phase = Phase.FAILED, finals = FINALS, failure = STOPPED),
            RealtimeDictationDeliverySession::cancel to Snapshot(phase = Phase.CANCELLED),
            RealtimeDictationDeliverySession::onEof to Snapshot(phase = Phase.FAILED, finals = FINALS, failure = INVALID),
        )
        for ((end, expected) in exits) {
            val session = RealtimeDictationDeliverySession()
            val port = RecordingPort(closed = {
                assertEquals(expected.copy(id = session.snapshot.id), session.snapshot)
                session.tryLateCalls(it)
                throw IllegalStateException("synthetic close error")
            })
            val handle = session.begin(port)
            val id = session.snapshot.id
            session.feedDraft(handle)
            session.audio(handle)
            end(session, handle)
            port.assertRetired(session, handle, expected.copy(id = id), "session.update", APPEND)
        }
    }

    @Test
    fun `observed finish still drains last final until clean end then closes exactly once`() {
        val session = RealtimeDictationDeliverySession()
        val port = RecordingPort(closed = { assertEquals(Phase.COMPLETED, session.snapshot.phase) })
        val handle = session.begin(port)
        val id = session.snapshot.id
        session.feedDraft(handle)
        session.audio(handle)
        session.requestFinish(handle)
        session.requestFinish(handle)
        session.audio(handle)
        assertEquals(Snapshot(id, Phase.LISTENING, PARTIALS, FINALS), session.snapshot)
        port.assertObservations(handle, "session.update", APPEND, "session.finish", closed = false)

        session.onFrame(handle, SECOND_FINAL)
        val finals = FINALS + (1 to SpeechInputEvent.Final(1, "Second final.", CLOUD))
        assertEquals(Snapshot(id, Phase.LISTENING, finals = finals), session.snapshot)
        session.onFrame(handle, FINISHED)
        port.assertRetired(session, handle, Snapshot(id, Phase.COMPLETED, finals = finals), "session.update", APPEND, "session.finish")
    }

    @Test
    fun `source failure after accepted finish keeps finals and closes without another observation`() {
        val session = RealtimeDictationDeliverySession()
        val port = RecordingPort()
        val handle = session.begin(port)
        val id = session.snapshot.id
        session.feedDraft(handle)
        session.requestFinish(handle)
        session.onFrame(handle, """{"type":"error"}""")
        port.assertRetired(session, handle, Snapshot(id, Phase.FAILED, finals = FINALS, failure = INVALID), "session.update", "session.finish")
    }

    @Test
    fun `replacement retires old binding before closing it and does not retag late output`() {
        val session = RealtimeDictationDeliverySession()
        val nextPort = RecordingPort()
        val oldPort = RecordingPort(closed = {
            assertEquals(Snapshot(session.snapshot.id, Phase.CANCELLED), session.snapshot)
            session.tryLateCalls(it)
            assertFailsWith<IllegalStateException> { session.begin(nextPort) }
            throw IllegalStateException("synthetic old close error")
        })
        val old = session.begin(oldPort)
        val oldId = session.snapshot.id
        session.feedDraft(old)
        session.requestFinish(old)
        val next = session.begin(nextPort)
        assertNotSame(old, next)
        assertNotSame(oldId, session.snapshot.id)
        session.tryLateCalls(old) // Includes the same created / updated wire ID as the next binding.
        nextPort.assertObservations(next, closed = false)
        session.feedDraft(next)
        val nextDraft = session.snapshot
        session.tryLateCalls(old) // Try again while the next binding could itself emit audio/finish.
        assertSame(nextDraft, session.snapshot)
        nextPort.assertObservations(next, "session.update", closed = false)
        session.audio(next)
        session.requestFinish(next)
        nextPort.assertObservations(next, "session.update", APPEND, "session.finish", closed = false)
        oldPort.assertObservations(old, "session.update", "session.finish", closed = true)
    }

    @Test
    fun `an active port callback cannot reenter lifecycle or admit input`() {
        val session = RealtimeDictationDeliverySession()
        val neverBound = RecordingPort()
        lateinit var handle: CaptureHandle
        val port = RecordingPort(observe = { type ->
            val before = session.snapshot
            assertFailsWith<IllegalStateException> { session.begin(neverBound) }
            session.tryLateCalls(handle)
            if (type == "session.update") session.onFrame(handle, UPDATED)
            assertSame(before, session.snapshot)
            true
        })
        handle = session.begin(port)
        session.onFrame(handle, CREATED)
        session.audio(handle) // Reentrant updated must not have activated audio.
        port.assertObservations(handle, "session.update", closed = false)
        session.onFrame(handle, UPDATED)
        session.audio(handle)
        session.requestFinish(handle)
        assertEquals(Phase.LISTENING, session.snapshot.phase)
        port.assertObservations(handle, "session.update", APPEND, "session.finish", closed = false)
        neverBound.assertObservations(handle, closed = false)
    }

    private class RecordingPort(
        private val observe: (String) -> Boolean = { true },
        private val closed: (CaptureHandle) -> Unit = {},
    ) : RealtimeDictationDeliveryPort {
        private val calls = mutableListOf<Pair<CaptureHandle, String>>()

        override fun observe(handle: CaptureHandle, encodedJson: String): Boolean {
            val type = Json.parseToJsonElement(encodedJson).jsonObject.getValue("type").jsonPrimitive.content
            calls += handle to type
            return observe(type)
        }

        override fun closed(handle: CaptureHandle) {
            calls += handle to "closed"
            closed.invoke(handle)
        }

        fun assertObservations(handle: CaptureHandle, vararg types: String, closed: Boolean) {
            val expected = types.toList() + if (closed) listOf("closed") else emptyList()
            assertEquals(expected.map { handle to it }, calls)
        }

        fun assertRetired(session: RealtimeDictationDeliverySession, handle: CaptureHandle, expected: Snapshot, vararg types: String) {
            val terminal = session.snapshot
            assertEquals(expected, terminal)
            session.tryLateCalls(handle)
            assertSame(terminal, session.snapshot)
            assertObservations(handle, *types, closed = true)
        }
    }

    private companion object {
        const val CREATED = """{"type":"session.created","session":{"id":"shared-wire"}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"shared-wire"}}"""
        const val FINISHED = """{"type":"session.finished","event_id":"server_finish"}"""
        const val FIRST_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"first","previous_item_id":null}"""
        const val FIRST_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"first","content_index":0,"transcript":"First final."}"""
        const val SECOND_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"second","previous_item_id":"first"}"""
        const val SECOND_PARTIAL = """{"type":"conversation.item.input_audio_transcription.text","item_id":"second","content_index":0,"text":"Second ","stash":"draft"}"""
        const val SECOND_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"second","content_index":0,"transcript":"Second final."}"""
        const val APPEND = "input_audio_buffer.append"
        val INVALID = SpeechInputEvent.Failed("realtime_dictation_result_invalid")
        val STOPPED = SpeechInputEvent.Failed("realtime_dictation_stopped")
        val FINALS = mapOf(0 to SpeechInputEvent.Final(0, "First final.", CLOUD))
        val PARTIALS = mapOf(1 to SpeechInputEvent.Partial(1, "Second draft", CLOUD))

        fun rejectionModes(): List<(String) -> Boolean> = listOf({ false }, { throw IllegalStateException("synthetic observation error") })

        fun RealtimeDictationDeliverySession.audio(handle: CaptureHandle) = onFixtureAudio(handle, byteArrayOf(1, 0), "fixture")

        fun RealtimeDictationDeliverySession.feedDraft(handle: CaptureHandle) {
            for (frame in listOf(CREATED, UPDATED, FIRST_COMMIT, FIRST_FINAL, SECOND_COMMIT, SECOND_PARTIAL)) onFrame(handle, frame)
            assertEquals(Snapshot(snapshot.id, Phase.LISTENING, PARTIALS, FINALS), snapshot)
        }

        fun RealtimeDictationDeliverySession.tryLateCalls(handle: CaptureHandle) {
            for (frame in listOf(CREATED, UPDATED, SECOND_COMMIT, SECOND_PARTIAL, SECOND_FINAL, FINISHED)) onFrame(handle, frame)
            audio(handle)
            requestFinish(handle)
            stop(handle)
            cancel(handle)
            onEof(handle)
        }
    }
}
