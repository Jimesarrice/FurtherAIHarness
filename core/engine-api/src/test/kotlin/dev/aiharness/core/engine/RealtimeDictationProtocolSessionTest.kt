package dev.aiharness.core.engine

import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.SpeechInputSession.Phase
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

class RealtimeDictationProtocolSessionTest {
    @Test
    fun `raw previews replace and clear before two explicit finals and a clean end`() {
        val source = BoundSource().ready()
        source.frame(commit("z-first", null))
        source.assertSnapshot(Phase.LISTENING)

        source.frame(preview("z-first", 7, "First ", "gues"))
        source.assertSnapshot(Phase.LISTENING, partials = mapOf(0 to "First gues"))
        source.frame(preview("z-first", 7, "First re", "vision"))
        source.assertSnapshot(Phase.LISTENING, partials = mapOf(0 to "First revision"))
        source.frame(preview("z-first", 7, "", ""))
        source.assertSnapshot(Phase.LISTENING)
        source.frame(preview("z-first", 7, "Still ", "a draft"))
        source.assertSnapshot(Phase.LISTENING, partials = mapOf(0 to "Still a draft"))

        val firstFinal = completed("z-first", 7, "First sentence.")
        val first = mapOf(0 to "First sentence.")
        source.frame(firstFinal)
        source.assertSnapshot(Phase.LISTENING, finals = first)

        source.frame(commit("a-second", "z-first"))
        source.frame(preview("a-second", 19, "Second", " draft"))
        assertNull(source.frame(firstFinal))
        source.assertSnapshot(Phase.LISTENING, partials = mapOf(1 to "Second draft"), finals = first)
        source.frame(completed("a-second", 19, "Second sentence."))
        val both = first + (1 to "Second sentence.")
        source.assertSnapshot(Phase.LISTENING, finals = both)

        assertTrue(source.protocol.recordFinishIntent(source.token))
        source.assertSnapshot(Phase.LISTENING, finals = both)
        source.frame(FINISHED)
        source.assertSnapshot(Phase.COMPLETED, finals = both)
    }

    @Test
    fun `abnormal EOF keeps the acknowledged final and drops the unresolved draft`() {
        val source = BoundSource().ready().withPendingSecondSentence()
        source.eof()
        assertFailedAndClosed(source)
    }

    @Test
    fun `a protocol error keeps the acknowledged final and drops the unresolved draft`() {
        val source = BoundSource().ready().withPendingSecondSentence()
        // The preview bound content_index 19; a final for a different index must not be published.
        source.frame(completed("a-second", 20, "Wrong content index."))
        assertFailedAndClosed(source)
    }

    @Test
    fun `Stop revokes and cancels without draining and old frames cannot affect the replacement`() {
        val protocol = RealtimeDictationProtocol()
        val session = SpeechInputSession()
        val old = BoundSource(protocol, session).ready("old-wire").withPendingSecondSentence()

        // Stop discards the old capture immediately; it is not protocol finish or reducer drain.
        assertTrue(protocol.revoke(old.token))
        assertTrue(session.cancel(old.id))
        old.assertSnapshot(Phase.CANCELLED)
        assertNull(old.frame(completed("a-second", 19, "Late final before replacement.")))
        old.assertSnapshot(Phase.CANCELLED)

        val current = BoundSource(protocol, session).ready("new-wire")
        assertNotSame(old.token, current.token)
        assertNotSame(old.id, current.id)
        // Reuse wire item/part IDs so token identity, not a different item shape, guards the frame.
        current.frame(commit("a-second", null))
        current.frame(preview("a-second", 19, "New ", "draft"))
        current.assertSnapshot(Phase.LISTENING, partials = mapOf(0 to "New draft"))
        val before = session.state.value
        assertNull(old.frame(completed("a-second", 19, "Late final after replacement.")))
        assertNull(old.frame(FINISHED))
        assertNull(old.eof())
        assertEquals(before, session.state.value)

        current.frame(completed("a-second", 19, "New final."))
        current.assertSnapshot(Phase.LISTENING, finals = mapOf(0 to "New final."))
    }

    @Test
    fun `a real event produced before cancel cannot be applied with its old ID after replacement`() {
        val protocol = RealtimeDictationProtocol()
        val session = SpeechInputSession()
        val old = BoundSource(protocol, session).ready("old-wire")
        old.frame(commit("shared-item", null))
        // Split these two calls only to test the reducer identity check independently of the token.
        val delayed = assertNotNull(protocol.onFrame(old.token, completed("shared-item", 3, "Old final.")))
        assertEquals(SpeechInputEvent.Final(0, "Old final.", CLOUD), delayed)
        old.assertSnapshot(Phase.LISTENING)
        assertTrue(protocol.revoke(old.token))
        assertTrue(session.cancel(old.id))

        val current = BoundSource(protocol, session).ready("new-wire")
        assertNotSame(old.id, current.id)
        current.frame(commit("shared-item", null))
        current.frame(preview("shared-item", 3, "Current ", "draft"))
        session.onEvent(old.id, delayed)
        current.assertSnapshot(Phase.LISTENING, partials = mapOf(0 to "Current draft"))
    }

    private fun assertFailedAndClosed(source: BoundSource) {
        source.assertSnapshot(
            Phase.FAILED,
            finals = mapOf(0 to "Acknowledged."),
            failure = SpeechInputEvent.Failed("realtime_dictation_result_invalid"),
        )
        val failed = source.session.state.value
        assertNull(source.frame(completed("a-second", 19, "Late final.")))
        assertNull(source.frame(FINISHED))
        assertNull(source.eof())
        assertEquals(failed, source.session.state.value)
    }

    // A synchronous test binding, not an owner or a transport: forward every emitted event unchanged.
    private class BoundSource(
        val protocol: RealtimeDictationProtocol = RealtimeDictationProtocol(),
        val session: SpeechInputSession = SpeechInputSession(),
    ) {
        val id = assertNotNull(session.begin())
        val token = protocol.begin()

        fun frame(raw: String) = protocol.onFrame(token, raw).also { it?.let { event -> session.onEvent(id, event) } }
        fun eof() = protocol.onEof(token).also { it?.let { event -> session.onEvent(id, event) } }

        fun ready(wireId: String = "wire-session") = apply {
            assertSnapshot(Phase.LISTENING)
            frame(handshake("session.created", wireId))
            assertTrue(protocol.recordUpdateIntent(token))
            frame(handshake("session.updated", wireId))
            assertSnapshot(Phase.LISTENING)
        }

        fun withPendingSecondSentence() = apply {
            frame(commit("z-first", null))
            frame(completed("z-first", 7, "Acknowledged."))
            frame(commit("a-second", "z-first"))
            frame(preview("a-second", 19, "Unresolved ", "draft"))
            assertSnapshot(
                Phase.LISTENING,
                partials = mapOf(1 to "Unresolved draft"),
                finals = mapOf(0 to "Acknowledged."),
            )
        }

        fun assertSnapshot(
            phase: Phase,
            partials: Map<Int, String> = emptyMap(),
            finals: Map<Int, String> = emptyMap(),
            failure: SpeechInputEvent.Failed? = null,
        ) = assertEquals(
            SpeechInputSession.Snapshot(
                id = id,
                phase = phase,
                partials = partials.mapValues { (index, text) -> SpeechInputEvent.Partial(index, text, CLOUD) },
                finals = finals.mapValues { (index, text) -> SpeechInputEvent.Final(index, text, CLOUD) },
                failure = failure,
            ),
            session.state.value,
        )
    }

    private companion object {
        // The documented normal terminal envelope does not carry a session object.
        const val FINISHED = """{"type":"session.finished","event_id":"finish-1"}"""

        fun quote(text: String?) = text?.let { JsonPrimitive(it).toString() } ?: "null"

        fun handshake(type: String, id: String) = """{"type":"$type","session":{"id":${quote(id)}}}"""

        fun commit(id: String, previous: String?) =
            """{"type":"input_audio_buffer.committed","item_id":${quote(id)},"previous_item_id":${quote(previous)}}"""

        fun preview(id: String, index: Int, text: String, stash: String) =
            """{"type":"conversation.item.input_audio_transcription.text","item_id":${quote(id)},"content_index":$index,"text":${quote(text)},"stash":${quote(stash)}}"""

        fun completed(id: String, index: Int, text: String) =
            """{"type":"conversation.item.input_audio_transcription.completed","item_id":${quote(id)},"content_index":$index,"transcript":${quote(text)}}"""
    }
}
