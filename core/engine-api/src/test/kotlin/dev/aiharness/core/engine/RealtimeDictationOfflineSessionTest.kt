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

class RealtimeDictationOfflineSessionTest {
    @Test
    fun `actual control and audio encodings surround the accepted result stream`() {
        val session = RealtimeDictationOfflineSession()
        val handle = session.begin()
        assertJson(UPDATE_JSON, session.onFrame(handle, CREATED))
        assertNull(session.onFrame(handle, UPDATED))
        val listening = session.snapshot
        val bytes = byteArrayOf(0, 0, -1, 127, 0, -128)
        assertJson(
            """{"event_id":"audio_01-A","type":"input_audio_buffer.append","audio":"AAD/fwCA"}""",
            session.encodeFixtureAudio(handle, bytes, "audio_01-A"),
        )
        assertContentEquals(byteArrayOf(0, 0, -1, 127, 0, -128), bytes)
        assertSame(listening, session.snapshot)
        assertNull(session.onFrame(handle, COMMIT))
        assertNull(session.onFrame(handle, PARTIAL))
        assertEquals(mapOf(0 to SpeechInputEvent.Partial(0, "Synthetic draft", CLOUD)), session.snapshot.partials)
        assertNull(session.onFrame(handle, FINAL))
        assertEquals(SpeechInputSession.Snapshot(listening.id, Phase.LISTENING, finals = FINALS), session.snapshot)
        assertJson(FINISH_JSON, session.requestFinish(handle))
        assertEquals(Phase.LISTENING, session.snapshot.phase)
        assertNoOutput(session, handle)
        assertNull(session.onFrame(handle, FINISHED))
        assertEquals(SpeechInputSession.Snapshot(listening.id, Phase.COMPLETED, finals = FINALS), session.snapshot)
        assertNoOutput(session, handle)
    }

    @Test
    fun `created encodes update but does not open audio or finish`() {
        val session = RealtimeDictationOfflineSession()
        val handle = session.begin()
        val listening = session.snapshot
        assertNoOutput(session, handle)
        assertJson(UPDATE_JSON, session.onFrame(handle, CREATED))
        assertNoOutput(session, handle)
        assertNull(session.onFrame(handle, """{"type":"input_audio_buffer.speech_started"}"""))
        assertNoOutput(session, handle)
        assertSame(listening, session.snapshot)
        assertNull(session.onFrame(handle, UPDATED))
        assertNull(session.encodeFixtureAudio(handle, byteArrayOf(1), "fixture"))
        assertNull(session.encodeFixtureAudio(handle, byteArrayOf(1, 0), "not ASCII é"))
        assertNotNull(session.encodeFixtureAudio(handle, byteArrayOf(1, 0), "fixture"))
        assertSame(listening, session.snapshot)
    }

    @Test
    fun `wrong or malformed acknowledgments cannot produce another frame`() {
        for (frame in listOf(
            """{"type":"session.updated","session":{"id":"wrong-wire"}}""",
            """{"type":"session.updated","session":{"id":"shared-wire"}""",
        )) {
            val session = RealtimeDictationOfflineSession()
            val handle = session.begin()
            assertJson(UPDATE_JSON, session.onFrame(handle, CREATED))
            assertNull(session.onFrame(handle, frame))
            assertEquals(Phase.FAILED, session.snapshot.phase)
            assertEquals(INVALID, session.snapshot.failure)
            assertRetired(session, handle)
        }
    }

    @Test
    fun `inbound source error retires the original handle and keeps the last final`() {
        val session = RealtimeDictationOfflineSession()
        val handle = session.beginWithFinal()
        assertNull(session.onFrame(handle, """{"type":"error","event_id":"server_error"}"""))
        assertFailedWithFinal(session, INVALID)
        assertRetired(session, handle)
    }

    @Test
    fun `local stop keeps the last final without producing a finish frame`() {
        val session = RealtimeDictationOfflineSession()
        val handle = session.beginWithFinal()
        session.stop(handle)
        assertFailedWithFinal(session, SpeechInputEvent.Failed("realtime_dictation_stopped"))
        assertRetired(session, handle)
    }

    @Test
    fun `local cancel drops the draft without producing a finish frame`() {
        val session = RealtimeDictationOfflineSession()
        val handle = session.beginWithFinal()
        val id = session.snapshot.id
        session.cancel(handle)
        assertEquals(SpeechInputSession.Snapshot(id, Phase.CANCELLED), session.snapshot)
        assertRetired(session, handle)
    }

    @Test
    fun `EOF after local finish encoding is not an acknowledgment`() {
        val session = RealtimeDictationOfflineSession()
        val handle = session.beginWithFinal()
        assertJson(FINISH_JSON, session.requestFinish(handle))
        session.onEof(handle)
        assertFailedWithFinal(session, INVALID)
        assertRetired(session, handle)
    }

    @Test
    fun `replacement reuses wire and fixture IDs without authorizing old frames`() {
        val session = RealtimeDictationOfflineSession()
        val old = session.beginWithFinal()
        assertJson(FINISH_JSON, session.requestFinish(old))
        val next = session.begin()
        val listening = session.snapshot
        assertRetired(session, old)
        assertNoOutput(session, next)
        assertJson(UPDATE_JSON, session.onFrame(next, CREATED))
        assertNull(session.onFrame(old, UPDATED))
        assertNoOutput(session, next)
        assertNull(session.onFrame(next, UPDATED))
        session.stop(old)
        session.cancel(old)
        session.onEof(old)
        assertRetired(session, old)
        assertSame(listening, session.snapshot)
        assertNotNull(session.encodeFixtureAudio(next, byteArrayOf(1, 0), "fixture"))
        assertJson(FINISH_JSON, session.requestFinish(next))
    }

    private fun RealtimeDictationOfflineSession.beginWithFinal(): CaptureHandle {
        val handle = begin()
        assertJson(UPDATE_JSON, onFrame(handle, CREATED))
        for (frame in listOf(UPDATED, COMMIT, FINAL)) assertNull(onFrame(handle, frame))
        assertEquals(FINALS, snapshot.finals)
        return handle
    }

    private fun assertNoOutput(session: RealtimeDictationOfflineSession, handle: CaptureHandle) {
        assertNull(session.encodeFixtureAudio(handle, byteArrayOf(1, 0), "fixture"))
        assertNull(session.requestFinish(handle))
    }

    private fun assertRetired(session: RealtimeDictationOfflineSession, handle: CaptureHandle) {
        val snapshot = session.snapshot
        for (frame in listOf(CREATED, UPDATED, COMMIT, PARTIAL, FINAL, FINISHED)) {
            assertNull(session.onFrame(handle, frame))
        }
        assertNoOutput(session, handle)
        assertSame(snapshot, session.snapshot)
    }

    private fun assertFailedWithFinal(session: RealtimeDictationOfflineSession, failure: SpeechInputEvent.Failed) {
        assertEquals(SpeechInputSession.Snapshot(session.snapshot.id, Phase.FAILED, finals = FINALS, failure = failure), session.snapshot)
    }

    private fun assertJson(expected: String, actual: String?) {
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(assertNotNull(actual)))
    }

    private companion object {
        const val CREATED = """{"type":"session.created","session":{"id":"shared-wire"}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"shared-wire"}}"""
        const val COMMIT = """{"type":"input_audio_buffer.committed","item_id":"item","previous_item_id":null}"""
        const val PARTIAL = """{"type":"conversation.item.input_audio_transcription.text","item_id":"item","content_index":0,"text":"Synthetic ","stash":"draft"}"""
        const val FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"item","content_index":0,"transcript":"Synthetic final."}"""
        const val FINISHED = """{"type":"session.finished","event_id":"server_finish"}"""
        const val UPDATE_JSON = """{"event_id":"fixture_update","type":"session.update","session":{"modalities":["text"],"input_audio_format":"pcm","sample_rate":16000,"turn_detection":{"type":"server_vad"}}}"""
        const val FINISH_JSON = """{"event_id":"fixture_finish","type":"session.finish"}"""
        val FINALS = mapOf(0 to SpeechInputEvent.Final(0, "Synthetic final.", CLOUD))
        val INVALID = SpeechInputEvent.Failed("realtime_dictation_result_invalid")
    }
}
