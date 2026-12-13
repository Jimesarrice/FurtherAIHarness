package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationConnection.ControlAction
import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.SpeechInputSession.Phase
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.Test

class RealtimeDictationConnectionTest {
    @Test
    fun `only accepted handshake and explicit finish produce ordered observations`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.begin()
        val id = assertNotNull(connection.snapshot.id)
        assertNull(connection.requestFinish(handle))
        assertNull(connection.onFrame(handle, IGNORED))
        // The type is valid JSON but does not contain the literal session.created string.
        assertSame(handle, assertNotNull(connection.onFrame(handle, ESCAPED_CREATED)).handle)
        assertNull(connection.requestFinish(handle))
        assertNull(connection.onFrame(handle, UPDATED))
        connection.feedPending(handle)
        assertEquals(SpeechInputSession.Snapshot(id, Phase.LISTENING, SECOND_PARTIALS, FIRST_FINALS), connection.snapshot)

        assertSame(handle, assertNotNull(connection.requestFinish(handle)).handle)
        assertNull(connection.requestFinish(handle))
        assertEquals(Phase.LISTENING, connection.snapshot.phase)
        assertNull(connection.onFrame(handle, SECOND_FINAL))
        // Documented finished shape: no session field and no correlation to the local action.
        assertNull(connection.onFrame(handle, FINISHED))
        assertEquals(
            SpeechInputSession.Snapshot(id, Phase.COMPLETED, finals = FIRST_FINALS + (1 to SECOND_EVENT)),
            connection.snapshot,
        )
        connection.assertInert(handle)
    }

    @Test
    fun `invalid created never produces update and retires the handle`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.begin()
        val id = connection.snapshot.id
        assertNull(connection.onFrame(handle, INVALID_CREATED))
        assertEquals(SpeechInputSession.Snapshot(id, Phase.FAILED, failure = INVALID_RESULT), connection.snapshot)
        connection.assertInert(handle)
    }

    @Test
    fun `duplicate created cannot produce a second update`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.begin()
        val id = connection.snapshot.id
        assertSame(handle, assertNotNull(connection.onFrame(handle, CREATED)).handle)
        assertNull(connection.onFrame(handle, CREATED))
        assertEquals(SpeechInputSession.Snapshot(id, Phase.FAILED, failure = INVALID_RESULT), connection.snapshot)
        connection.assertInert(handle)
    }

    @Test
    fun `EOF before handshake and after finish is abnormal without replay`() {
        val connection = RealtimeDictationConnection()
        val starting = connection.begin()
        val startId = connection.snapshot.id
        connection.onEof(starting)
        assertEquals(SpeechInputSession.Snapshot(startId, Phase.FAILED, failure = INVALID_RESULT), connection.snapshot)
        connection.assertInert(starting)

        val active = connection.begin()
        val activeId = connection.snapshot.id
        connection.handshake(active)
        connection.feedPending(active)
        assertNotNull(connection.requestFinish(active))
        connection.onEof(active)
        assertEquals(
            SpeechInputSession.Snapshot(activeId, Phase.FAILED, finals = FIRST_FINALS, failure = INVALID_RESULT),
            connection.snapshot,
        )
        connection.assertInert(active)
    }

    @Test
    fun `an undeliverable update is abnormal EOF`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.begin()
        val id = connection.snapshot.id
        val update = assertNotNull(connection.onFrame(handle, CREATED))
        connection.onControlUndeliverable(update)
        assertEquals(SpeechInputSession.Snapshot(id, Phase.FAILED, failure = INVALID_RESULT), connection.snapshot)
        connection.assertInert(handle)
    }

    @Test
    fun `an undeliverable finish clears preview and keeps accepted finals`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.begin()
        val id = connection.snapshot.id
        connection.handshake(handle)
        connection.feedPending(handle)
        connection.onControlUndeliverable(assertNotNull(connection.requestFinish(handle)))
        assertEquals(
            SpeechInputSession.Snapshot(id, Phase.FAILED, finals = FIRST_FINALS, failure = INVALID_RESULT),
            connection.snapshot,
        )
        connection.assertInert(handle)
    }

    @Test
    fun `Stop revokes immediately and preserves only accepted finals`() {
        for (finishing in listOf(false, true)) {
            val connection = RealtimeDictationConnection()
            val handle = connection.begin()
            val id = connection.snapshot.id
            connection.handshake(handle)
            connection.feedPending(handle)
            if (finishing) assertNotNull(connection.requestFinish(handle))
            assertEquals(Unit, connection.stop(handle))
            assertEquals(
                SpeechInputSession.Snapshot(
                    id, Phase.FAILED, finals = FIRST_FINALS,
                    failure = SpeechInputEvent.Failed("realtime_dictation_stopped"),
                ),
                connection.snapshot,
            )
            connection.assertInert(handle)
        }
    }

    @Test
    fun `Cancel revokes immediately and discards active draft even while finishing`() {
        for (finishing in listOf(false, true)) {
            val connection = RealtimeDictationConnection()
            val handle = connection.begin()
            val id = connection.snapshot.id
            connection.handshake(handle)
            connection.feedPending(handle)
            if (finishing) assertNotNull(connection.requestFinish(handle))
            assertEquals(Unit, connection.cancel(handle))
            assertEquals(SpeechInputSession.Snapshot(id, Phase.CANCELLED), connection.snapshot)
            connection.assertInert(handle)
        }
    }

    @Test
    fun `replacement and foreign notifications cannot consume or act on reused wire IDs`() {
        val connection = RealtimeDictationConnection()
        val old = connection.begin()
        val oldId = connection.snapshot.id
        val oldUpdate = connection.handshake(old)
        connection.feedPending(old)
        val oldFinish = assertNotNull(connection.requestFinish(old))

        val foreign = RealtimeDictationConnection()
        val foreignHandle = foreign.begin()
        val foreignUpdate = foreign.handshake(foreignHandle)
        foreign.feedPending(foreignHandle)

        val next = connection.begin()
        val nextId = assertNotNull(connection.snapshot.id)
        assertNotSame(old, next)
        assertNotSame(oldId, nextId)
        assertEquals(SpeechInputSession.Snapshot(nextId, Phase.LISTENING), connection.snapshot)
        // Neither source can donate the created frame for a binding awaiting it.
        assertNull(connection.onFrame(old, CREATED))
        assertNull(connection.onFrame(foreignHandle, CREATED))
        connection.handshake(next)
        connection.feedPending(next)
        val before = connection.snapshot
        // Try while the new capture would accept Finish and these frames with its own handle.
        connection.assertInert(old)
        connection.assertInert(foreignHandle)
        connection.onControlUndeliverable(oldUpdate)
        connection.onControlUndeliverable(oldFinish)
        connection.onControlUndeliverable(foreignUpdate)
        foreign.assertInert(next)
        assertSame(before, connection.snapshot)
        assertEquals(SpeechInputSession.Snapshot(nextId, Phase.LISTENING, SECOND_PARTIALS, FIRST_FINALS), before)
        assertSame(next, assertNotNull(connection.requestFinish(next)).handle)
        assertNull(connection.onFrame(next, SECOND_FINAL))
        assertNull(connection.onFrame(next, FINISHED))
        assertEquals(
            SpeechInputSession.Snapshot(nextId, Phase.COMPLETED, finals = FIRST_FINALS + (1 to SECOND_EVENT)),
            connection.snapshot,
        )
    }

    private fun RealtimeDictationConnection.handshake(handle: CaptureHandle): ControlAction.Update {
        val update = assertNotNull(onFrame(handle, CREATED))
        assertSame(handle, update.handle)
        assertNull(onFrame(handle, UPDATED))
        return update
    }

    private fun RealtimeDictationConnection.feedPending(handle: CaptureHandle) {
        for (frame in listOf(FIRST_COMMIT, FIRST_FINAL, SECOND_COMMIT, SECOND_PREVIEW)) {
            assertNull(onFrame(handle, frame))
        }
    }

    private fun RealtimeDictationConnection.assertInert(handle: CaptureHandle) {
        val before = snapshot
        assertNull(requestFinish(handle))
        assertNull(onFrame(handle, CREATED))
        assertNull(onFrame(handle, UPDATED))
        assertNull(onFrame(handle, SECOND_FINAL))
        assertNull(onFrame(handle, FINISHED))
        assertNull(onFrame(handle, "not JSON"))
        onEof(handle)
        stop(handle)
        cancel(handle)
        assertSame(before, snapshot)
    }

    private companion object {
        const val CREATED = """{"type":"session.created","session":{"id":"shared-wire"}}"""
        const val ESCAPED_CREATED = """{"type":"session\u002ecreated","session":{"id":"shared-wire"}}"""
        const val INVALID_CREATED = """{"type":"session.created","session":{"id":123}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"shared-wire"}}"""
        const val FINISHED = """{"type":"session.finished","event_id":"finished"}"""
        const val IGNORED = """{"type":"input_audio_buffer.speech_started","note":"session.created"}"""
        const val FIRST_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"first","previous_item_id":null}"""
        const val SECOND_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"second","previous_item_id":"first"}"""
        const val FIRST_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"first","content_index":7,"transcript":"First final."}"""
        const val SECOND_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"second","content_index":19,"transcript":"Second final."}"""
        const val SECOND_PREVIEW = """{"type":"conversation.item.input_audio_transcription.text","item_id":"second","content_index":19,"text":"Second ","stash":"draft"}"""
        val FIRST_FINALS = mapOf(0 to SpeechInputEvent.Final(0, "First final.", CLOUD))
        val SECOND_EVENT = SpeechInputEvent.Final(1, "Second final.", CLOUD)
        val SECOND_PARTIALS = mapOf(1 to SpeechInputEvent.Partial(1, "Second draft", CLOUD))
        val INVALID_RESULT = SpeechInputEvent.Failed("realtime_dictation_result_invalid")
    }
}
