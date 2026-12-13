package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.SpeechInputSession.Phase
import kotlinx.serialization.json.Json
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.Test

class RealtimeDictationAudioAdmissionTest {
    @Test
    fun `audio follows an accepted handshake rather than the draft phase or JSON spelling`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.begin()
        val before = connection.snapshot
        assertEquals(Phase.LISTENING, before.phase)
        connection.assertDenied(handle)
        assertNull(connection.requestFinish(handle))
        assertSame(handle, assertNotNull(connection.onFrame(handle, CREATED)).handle)
        connection.assertDenied(handle)
        assertNull(connection.onFrame(handle, IGNORED))
        connection.assertDenied(handle)
        assertNull(connection.requestFinish(handle))
        assertNull(connection.onFrame(handle, ESCAPED_UPDATED))
        assertSame(before, connection.snapshot)

        val pcm = byteArrayOf(0, 0, -1, 127, 0, -128)
        val json = assertNotNull(connection.encodeFixtureAudio(handle, pcm, "pcm_01-A"))
        assertEquals(
            Json.parseToJsonElement("""{"event_id":"pcm_01-A","type":"input_audio_buffer.append","audio":"AAD/fwCA"}"""),
            Json.parseToJsonElement(json),
        )
        assertContentEquals(byteArrayOf(0, 0, -1, 127, 0, -128), pcm)
        assertSame(before, connection.snapshot)
    }

    @Test
    fun `out of order wrong session and malformed handshakes cannot open admission`() {
        for ((afterCreated, frame) in listOf(
            false to UPDATED,
            false to """{"type":"session.created","session":{"id":123}}""",
            true to """{"type":"session.updated","session":{"id":"other-wire"}}""",
            true to """{"type":"session.updated","session":{"id":null}}""",
            true to """{"type":"session.updated","session":{"id":"shared-wire","id":"shared-wire"}}""",
            true to """{"type":"session.updated","session":{"id":"shared-wire"}""",
        )) {
            val connection = RealtimeDictationConnection()
            val handle = connection.begin()
            if (afterCreated) assertNotNull(connection.onFrame(handle, CREATED))
            assertNull(connection.onFrame(handle, frame))
            assertEquals(Phase.FAILED, connection.snapshot.phase)
            assertEquals(INVALID_RESULT, connection.snapshot.failure)
            assertNull(connection.onFrame(handle, UPDATED))
            connection.assertDenied(handle)
        }
    }

    @Test
    fun `accepted finish denies audio immediately but still accepts the last final`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.beginActiveDraft()
        val before = connection.snapshot
        connection.assertAdmitted(handle)
        assertSame(handle, assertNotNull(connection.requestFinish(handle)).handle)
        assertSame(before, connection.snapshot)
        assertEquals(Phase.LISTENING, before.phase)
        connection.assertDenied(handle)
        assertNull(connection.onFrame(handle, FINAL))
        assertNull(connection.onFrame(handle, FINISHED))
        assertEquals(SpeechInputSession.Snapshot(before.id, Phase.COMPLETED, finals = FINALS), connection.snapshot)
        connection.assertDenied(handle)
    }

    @Test
    fun `source errors and duplicate acknowledgments retire active admission`() {
        for (frame in listOf("""{"type":"error"}""", UPDATED)) {
            val connection = RealtimeDictationConnection()
            val handle = connection.beginActiveDraft()
            connection.assertAdmitted(handle)
            assertNull(connection.onFrame(handle, frame))
            assertFailedWithoutPreview(connection, INVALID_RESULT)
            connection.assertDenied(handle)
        }
    }

    @Test
    fun `EOF retires active admission`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.beginActiveDraft()
        connection.assertAdmitted(handle)
        connection.onEof(handle)
        assertFailedWithoutPreview(connection, INVALID_RESULT)
        connection.assertDenied(handle)
    }

    @Test
    fun `Stop retires admission and preserves accepted finals`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.beginActiveDraft()
        connection.assertAdmitted(handle)
        connection.stop(handle)
        assertFailedWithoutPreview(connection, SpeechInputEvent.Failed("realtime_dictation_stopped"))
        connection.assertDenied(handle)
    }

    @Test
    fun `Cancel retires admission and discards the draft`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.beginActiveDraft()
        val id = connection.snapshot.id
        connection.assertAdmitted(handle)
        connection.cancel(handle)
        assertEquals(SpeechInputSession.Snapshot(id, Phase.CANCELLED), connection.snapshot)
        connection.assertDenied(handle)
    }

    @Test
    fun `replacement does not authorize the old handle even with reused wire IDs`() {
        val connection = RealtimeDictationConnection()
        val old = connection.beginActiveDraft()
        connection.assertAdmitted(old)
        val next = connection.begin()
        connection.assertDenied(old)
        connection.assertDenied(next)
        assertNull(connection.onFrame(old, CREATED))
        assertSame(next, assertNotNull(connection.onFrame(next, CREATED)).handle)
        assertNull(connection.onFrame(old, UPDATED))
        connection.assertDenied(next)
        assertNull(connection.onFrame(next, UPDATED))
        connection.assertDenied(old)
        connection.assertAdmitted(next)
    }

    @Test
    fun `foreign handles are denied even when both owners have accepted the same wire IDs`() {
        val first = RealtimeDictationConnection()
        val second = RealtimeDictationConnection()
        val own = first.beginActiveDraft()
        val foreign = second.beginActiveDraft()
        first.assertDenied(foreign)
        second.assertDenied(own)
        first.assertAdmitted(own)
        second.assertAdmitted(foreign)
    }

    @Test
    fun `invalid lengths and IDs leave the handshake and draft intact`() {
        val connection = RealtimeDictationConnection()
        val handle = connection.begin()
        assertNotNull(connection.onFrame(handle, CREATED))
        val awaiting = connection.snapshot
        assertNull(connection.encodeFixtureAudio(handle, byteArrayOf(), ""))
        assertSame(awaiting, connection.snapshot)
        assertNull(connection.onFrame(handle, UPDATED))
        connection.feedDraft(handle)
        val before = connection.snapshot
        assertEquals(ACCEPTED, before.finals)
        assertEquals(mapOf(1 to SpeechInputEvent.Partial(1, "Pending draft", CLOUD)), before.partials)
        for (size in listOf(0, 1, 3, 3199, 3202)) {
            assertNull(connection.encodeFixtureAudio(handle, ByteArray(size), "fixture"), "length $size")
            assertSame(before, connection.snapshot)
        }
        for (id in listOf("", " ", "has space", "has.dot", "\n", "é", "x".repeat(33))) {
            assertNull(connection.encodeFixtureAudio(handle, ByteArray(2), id), "id $id")
            assertSame(before, connection.snapshot)
        }
        assertNotNull(connection.encodeFixtureAudio(handle, ByteArray(3200), "A".repeat(32)))
        connection.assertAdmitted(handle)
        assertSame(before, connection.snapshot)
    }

    private fun RealtimeDictationConnection.assertDenied(handle: CaptureHandle) {
        val before = snapshot
        assertNull(encodeFixtureAudio(handle, byteArrayOf(1, 0), "fixture"))
        assertSame(before, snapshot)
    }

    private fun RealtimeDictationConnection.assertAdmitted(handle: CaptureHandle) {
        val before = snapshot
        assertNotNull(encodeFixtureAudio(handle, byteArrayOf(1, 0), "fixture"))
        assertSame(before, snapshot)
    }

    private fun RealtimeDictationConnection.beginActiveDraft(): CaptureHandle {
        val handle = begin()
        assertNotNull(onFrame(handle, CREATED))
        assertNull(onFrame(handle, UPDATED))
        feedDraft(handle)
        return handle
    }

    private fun RealtimeDictationConnection.feedDraft(handle: CaptureHandle) {
        for (frame in listOf(COMMIT, FIRST_FINAL, NEXT_COMMIT, PREVIEW)) {
            assertNull(onFrame(handle, frame))
        }
        assertEquals(Phase.LISTENING, snapshot.phase)
    }

    private fun assertFailedWithoutPreview(connection: RealtimeDictationConnection, failure: SpeechInputEvent.Failed) {
        assertEquals(
            SpeechInputSession.Snapshot(connection.snapshot.id, Phase.FAILED, finals = ACCEPTED, failure = failure),
            connection.snapshot,
        )
    }

    private companion object {
        const val CREATED = """{"type":"session.created","session":{"id":"shared-wire"}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"shared-wire"}}"""
        const val ESCAPED_UPDATED = """{"type":"session\u002eupdated","session":{"id":"shared-wire"}}"""
        const val IGNORED = """{"type":"input_audio_buffer.speech_started","note":"session.updated","session":{"id":"shared-wire"}}"""
        const val COMMIT = """{"type":"input_audio_buffer.committed","item_id":"first","previous_item_id":null}"""
        const val FIRST_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"first","content_index":1,"transcript":"Accepted."}"""
        const val NEXT_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"next","previous_item_id":"first"}"""
        const val PREVIEW = """{"type":"conversation.item.input_audio_transcription.text","item_id":"next","content_index":2,"text":"Pending ","stash":"draft"}"""
        const val FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"next","content_index":2,"transcript":"Final."}"""
        const val FINISHED = """{"type":"session.finished"}"""
        val ACCEPTED = mapOf(0 to SpeechInputEvent.Final(0, "Accepted.", CLOUD))
        val FINALS = ACCEPTED + (1 to SpeechInputEvent.Final(1, "Final.", CLOUD))
        val INVALID_RESULT = SpeechInputEvent.Failed("realtime_dictation_result_invalid")
    }
}
