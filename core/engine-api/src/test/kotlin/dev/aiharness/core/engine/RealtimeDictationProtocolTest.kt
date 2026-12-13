package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationResultGate.Token
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

class RealtimeDictationProtocolTest {
    @Test
    fun `committed predecessors bind spoken order and stash replaces the current text`() {
        val source = Source().ready()
        // Metadata can precede or follow the relevant commit and does not establish any binding.
        assertNull(source.frame(event("conversation.item.created", """"item":{"id":"later"}""")))
        assertNull(source.frame(commit("z-first", null)))
        assertEquals(SpeechInputEvent.Partial(0, "the stsh", CLOUD), source.frame(partial("z-first", 7, "the ", "stsh")))
        assertNull(source.frame(event("input_audio_buffer.speech_started", """"item_id":"later"""")))
        assertEquals(SpeechInputEvent.Partial(0, "the stash", CLOUD), source.frame(partial("z-first", 7, "the st", "ash")))
        assertEquals(SpeechInputEvent.Partial(0, "", CLOUD), source.frame(partial("z-first", 7, "", "")))
        assertEquals(SpeechInputEvent.Final(0, "The first.", CLOUD), source.frame(final("z-first", 7, "The first.")))
        assertNull(source.frame(event("input_audio_buffer.speech_stopped")))
        assertTrue(source.finish())
        assertNull(source.frame(commit("a-second", "z-first")))
        assertEquals(SpeechInputEvent.Final(1, "第二句𐐀", CLOUD), source.frame(final("a-second", 19, "第二句𐐀")))
        assertEquals(SpeechInputEvent.Completed, source.frame(FINISHED))
        assertNull(source.frame(FINISHED))
        assertNull(source.eof())
        assertFalse(source.finish())
    }

    @Test
    fun `handshake requires one created and explicit ordered intent plus exact session identity`() {
        val early = Source()
        assertFalse(early.update())
        assertFalse(early.finish())
        assertEquals(invalid, early.frame(session("session.updated")))
        assertFalse(early.update())

        for (frame in listOf(session("session.updated"), session("session.created"), commit("a", null))) {
            val source = Source()
            assertNull(source.frame(session("session.created")))
            assertEquals(invalid, source.frame(frame))
        }
        for (ack in listOf(
            session("session.updated", "session-1 "),
            event("session.updated", """"session":{"id":1}"""),
            event("session.updated", """"event_id":"created-123""""),
        )) {
            val source = Source()
            assertNull(source.frame(session("session.created")))
            assertTrue(source.update())
            assertFalse(source.update())
            assertFalse(source.finish())
            assertEquals(invalid, source.frame(ack))
        }
        val active = Source().ready()
        assertEquals(invalid, active.frame(session("session.updated")))
    }

    @Test
    fun `exact commit and final replays do not disturb the active partial but conflicting final fails`() {
        val source = Source().ready()
        val firstCommit = commit("first", null)
        assertNull(source.frame(firstCommit))
        assertNull(source.frame(firstCommit))
        val firstFinal = final("first", 4, "First.")
        assertNotNull(source.frame(firstFinal))
        assertNull(source.frame(commit("next", "first")))
        val partial = partial("next", 2, "Second", "?")
        assertNotNull(source.frame(partial))
        assertNull(source.frame(firstCommit))
        assertNull(source.frame(firstFinal))
        assertNull(source.frame(partial))
        assertEquals(invalid, source.frame(final("first", 4, "Conflict.")))
        assertNull(source.frame(final("next", 2, "Late.")))
        assertNull(source.eof())
    }

    @Test
    fun `commit chain rejects missing future conflicting and unresolved predecessors`() {
        for (frame in listOf(commit("a", "future"), commit("a", ""), commit("a", "a"),
            event("input_audio_buffer.committed", """"item_id":"a""""),
            event("input_audio_buffer.committed", """"item_id":"a","previous_item_id":0"""))) {
            assertEquals(invalid, Source().ready().frame(frame))
        }
        val unresolved = Source().withCommit()
        assertEquals(invalid, unresolved.frame(commit("b", "a")))
        for (frame in listOf(commit("b", null), commit("b", " A"), commit("a", "a"), commit("b", "future"))) {
            assertEquals(invalid, Source().withFinal().frame(frame))
        }
    }

    @Test
    fun `text requires the exact committed item and cannot change its bound content index`() {
        assertEquals(invalid, Source().ready().frame(final("a", 2, "unbound")))
        for (frame in listOf(partial("future", 3, "draft", ""), final("A", 3, "wrong case"),
            final("a ", 3, "wrong whitespace"), final("a", 4, "wrong part"))) {
            val source = Source().withCommit()
            assertNotNull(source.frame(partial("a", 3, "current draft", "")))
            assertEquals(invalid, source.frame(frame))
        }
        for (frame in listOf(final("a", 4, "Final."), partial("a", 3, "Final.", ""))) {
            assertEquals(invalid, Source().withFinal().frame(frame))
        }
    }

    @Test
    fun `only recognized text event fields can publish text`() {
        val source = Source().withCommit()
        assertNull(source.frame(event("conversation.item.created", """"item_id":"a","content_index":42,"transcript":"not a final"""")))
        assertEquals(SpeechInputEvent.Final(0, "recognized", CLOUD), source.frame(final("a", 7, "recognized")))
        assertEquals(invalid, source.frame(event("conversation.item.input_audio_transcription.delta", """"delta":"not text"""")))
    }

    @Test
    fun `result fields require correct JSON types and an ordinary nonnegative Int index`() {
        for (index in listOf("\"3\"", "true", "null", "{}", "-1", "-0", "3.0", "3e0", "2147483648", "03", "+3")) {
            assertEquals(invalid, Source().withCommit().frame(finalRaw("\"a\"", index, "\"Final.\"")), index)
        }
        for (frame in listOf(
            finalRaw("1", "3", "\"x\""), finalRaw("\"a\"", "3", "false"), finalRaw("\"a\"", "3", "null"),
            event(COMPLETED, """"item_id":"a","transcript":"missing index""""),
            event(COMPLETED, """"item_id":"a","content_index":3,"text":"not transcript""""),
            event(TEXT, """"item_id":"a","content_index":3,"text":"missing stash""""),
            event(TEXT, """"item_id":"a","content_index":3,"text":"x","stash":4"""),
        )) {
            assertEquals(invalid, Source().withCommit().frame(frame))
        }
        assertEquals(SpeechInputEvent.Final(0, "x", CLOUD), Source().withCommit().frame(final("a", Int.MAX_VALUE, "x")))
    }

    @Test
    fun `lexical guard rejects duplicate decoded keys and invalid JSON even in ignored metadata`() {
        for (frame in listOf(
            """{"type":"input_audio_buffer.speech_started","type":"session.created"}""",
            """{"type":"input_audio_buffer.speech_started","t\u0079pe":"session.created"}""",
            """{"type":"conversation.item.created","item":[{"id":1,"\u0069d":2}]}""",
            """{"type":"conversation.item.created","item":{"truth":bare}}""",
            """{"type":"conversation.item.created","item":{"number":01}}""",
            """{"type":"conversation.item.created",true:42}""",
            """{"type":"conversation.item.created","item":[true false]}""",
            """{"type":"conversation.item.created" "item":{}}""",
            """{"type":"conversation.item.created","item":"\x"}""",
            """{"type":"conversation.item.created",}""",
            """{"type":"conversation.item.created"} {}""",
            """[{"type":"conversation.item.created"}]""",
            "{\"type\":\"conversation.item.created\",\"hidden\":\"raw\ncontrol\"}",
        )) {
            assertEquals(invalid, Source().frame(frame), frame)
        }
        // Duplicate names in different object scopes are not ambiguous.
        assertNull(Source().frame("""{"type":"conversation.item.created","item":[{"id":1},{"id":2}]}"""))
    }

    @Test
    fun `frame size and nesting bounds include the entire ignored envelope`() {
        val meta = event("conversation.item.created")
        val atSize = meta.padEnd(16_384)
        assertNull(Source().frame(atSize))
        assertEquals(invalid, Source().frame(atSize + " "))
        fun nested(depth: Int) = event("conversation.item.created", "\"metadata\":" + "[".repeat(depth) + "null" + "]".repeat(depth))
        assertNull(Source().frame(nested(7)))
        assertEquals(invalid, Source().frame(nested(8)))
        assertEquals(invalid, Source().frame(nested(2_000)))
    }

    @Test
    fun `all live frames count including handshake ignored controls and commit replays`() {
        fun fill(): Source {
            val source = Source().withFinal() // 4 frames: created, updated, committed, completed.
            repeat(189) {
                assertNull(source.frame(event("input_audio_buffer.speech_stopped")))
                assertNull(source.frame(commit("a", null)))
            }
            assertNull(source.frame(event("conversation.item.created"))) // frame 383
            assertTrue(source.finish())
            return source
        }
        assertEquals(SpeechInputEvent.Completed, fill().frame(FINISHED)) // frame 384
        val over = fill()
        assertNull(over.frame(commit("a", null)))
        assertEquals(invalid, over.frame(FINISHED))
        assertNull(over.frame(event("error")))
    }

    @Test
    fun `exact final replays still consume the result gate text budget`() {
        val source = Source().withFinal()
        val replay = final("a", 3, "Final.")
        repeat(255) { assertNull(source.frame(replay)) }
        assertEquals(invalid, source.frame(replay))
        assertNull(source.frame(FINISHED))
    }

    @Test
    fun `items and total final text remain bounded`() {
        val many = Source().ready()
        repeat(32) { index ->
            assertNull(many.frame(commit("item-$index", "item-${index - 1}".takeIf { index > 0 })))
            assertEquals(SpeechInputEvent.Final(index, "x", CLOUD), many.frame(final("item-$index", index, "x")))
        }
        assertEquals(invalid, many.frame(commit("item-32", "item-31")))

        val long = Source().ready()
        repeat(4) { index ->
            assertNull(long.frame(commit("item-$index", "item-${index - 1}".takeIf { index > 0 })))
            assertNotNull(long.frame(final("item-$index", 5, "x".repeat(1_024))))
        }
        assertNull(long.frame(commit("item-4", "item-3")))
        assertEquals(invalid, long.frame(final("item-4", 5, "x")))
    }

    @Test
    fun `bounds and Unicode checks apply to decoded ids and both text components`() {
        val maxId = "𐐀".repeat(64)
        val source = Source().ready()
        assertNull(source.frame(commit(maxId, null)))
        assertNotNull(source.frame(partial(maxId, 2, "x".repeat(512), "𐐀".repeat(256))))
        assertEquals(invalid, source.frame(partial(maxId, 2, "x".repeat(513), "𐐀".repeat(256))))
        assertEquals(invalid, Source().ready().frame(commit(maxId + "a", null)))
        for (id in listOf("\" \t\"".replace("\t", "\\t"), "\"\\ud800\"", "\"\\udc00\"")) {
            assertEquals(invalid, Source().frame(event("session.created", "\"session\":{\"id\":$id}")))
            assertEquals(invalid, Source().ready().frame(event("input_audio_buffer.committed", "\"item_id\":$id,\"previous_item_id\":null")))
        }
        assertEquals(invalid, Source().withCommit().frame(finalRaw("\"a\"", "2", "\"\\ud800\"")))
        assertEquals(invalid, Source().withCommit().frame(final("a", 2, "\uDC00")))
        assertEquals(invalid, Source().withCommit().frame(event(TEXT, """"item_id":"a","content_index":2,"text":"\ud801","stash":"\udc00"""")))
    }

    @Test
    fun `stale opaque tokens are ignored before validation or metering after replacement and revoke`() {
        val protocol = RealtimeDictationProtocol()
        val old = Source(protocol).withCommit()
        assertNotNull(old.frame(partial("a", 0, "old", "")))
        val current = Source(protocol).withFinal()
        val foreign = Source().token
        val invalidFrame = "{".repeat(20_000)
        repeat(400) { assertNull(old.frame(invalidFrame)) }
        assertNull(protocol.onFrame(foreign, invalidFrame))
        assertFalse(old.revoke())
        assertFalse(old.finish())
        assertFalse(old.update())
        assertNull(old.eof())
        assertTrue(current.finish())
        assertNull(old.frame(FINISHED))
        assertEquals(SpeechInputEvent.Completed, current.frame(FINISHED))

        val revoked = Source(protocol).withCommit()
        assertNotNull(revoked.frame(partial("a", 0, "unfinalized", "")))
        assertTrue(revoked.finish())
        assertTrue(revoked.revoke())
        assertFalse(revoked.revoke())
        assertNull(revoked.frame(invalidFrame))
        assertNull(revoked.frame(final("a", 0, "late")))
        assertNull(revoked.frame(FINISHED))
        assertNull(revoked.eof())
    }

    @Test
    fun `finish requires local intent and a finalized nonblank result for every commit`() {
        assertEquals(invalid, Source().withFinal().frame(FINISHED))
        for (source in listOf(Source().ready(), Source().withCommit())) {
            assertTrue(source.finish())
            assertEquals(invalid, source.frame(FINISHED))
        }
        val unresolved = Source().withFinal()
        assertNull(unresolved.frame(commit("b", "a")))
        assertEquals(SpeechInputEvent.Partial(1, "guess", CLOUD), unresolved.frame(partial("b", 4, "guess", "")))
        assertEquals(SpeechInputEvent.Partial(1, "", CLOUD), unresolved.frame(partial("b", 4, "", "")))
        assertTrue(unresolved.finish())
        assertEquals(invalid, unresolved.frame(FINISHED))
        assertEquals(invalid, Source().withCommit().frame(final("a", 1, " \t")))
    }

    @Test
    fun `optional finish session extension must explicitly match the active session`() {
        val matched = Source().withFinal()
        assertTrue(matched.finish())
        assertEquals(SpeechInputEvent.Completed, matched.frame(event("session.finished",
            """"event_id":"finish-789"""", """"session":{"id":"session-1"}""")))
        for (sessionValue in listOf("""{"id":"other"}""", "null", "{}", "[]", """"session-1"""", """{"id":1}""")) {
            val source = Source().withFinal()
            assertTrue(source.finish())
            assertEquals(invalid, source.frame(event("session.finished",
                """"event_id":"finish-789"""", "\"session\":$sessionValue")))
            assertNull(source.frame(FINISHED))
        }
    }

    @Test
    fun `EOF provider errors and item failures are generic terminal failures not finals`() {
        val secret = "synthetic-sensitive-content"
        for (frame in listOf(null, event("error", "\"error\":{\"message\":\"$secret\"}"),
            event("conversation.item.input_audio_transcription.failed", "\"item_id\":\"b\",\"content_index\":6,\"error\":\"$secret\""),
            "{\"type\":\"$secret\"", event("error").padEnd(17_000, 'x') + secret)) {
            val source = Source().withFinal()
            assertNull(source.frame(commit("b", "a")))
            assertNotNull(source.frame(partial("b", 6, secret, "")))
            assertTrue(source.finish())
            val failure = if (frame == null) source.eof() else source.frame(frame)
            assertEquals(invalid, failure)
            assertFalse(failure.toString().contains(secret))
            assertFalse(source.token.toString().contains(secret))
            assertNull(source.frame(final("b", 6, "late final")))
            assertNull(source.frame(FINISHED))
            assertNull(source.eof())
        }
    }

    private class Source(private val protocol: RealtimeDictationProtocol = RealtimeDictationProtocol()) {
        val token: Token = protocol.begin()
        fun frame(raw: String) = protocol.onFrame(token, raw)
        fun update() = protocol.recordUpdateIntent(token)
        fun finish() = protocol.recordFinishIntent(token)
        fun revoke() = protocol.revoke(token)
        fun eof() = protocol.onEof(token)

        fun ready() = apply {
            assertNull(frame(session("session.created", metadata = "\"event_id\":\"created-123\"")))
            assertTrue(update())
            assertNull(frame(session("session.updated", metadata = "\"event_id\":\"different-456\"")))
        }

        fun withCommit() = ready().apply { assertNull(frame(commit("a", null))) }
        fun withFinal() = withCommit().apply { assertNotNull(frame(final("a", 3, "Final."))) }
    }

    private companion object {
        const val TEXT = "conversation.item.input_audio_transcription.text"
        const val COMPLETED = "conversation.item.input_audio_transcription.completed"
        const val FINISHED = """{"type":"session.finished","event_id":"finish-789"}"""
        val invalid = SpeechInputEvent.Failed("realtime_dictation_result_invalid")
        fun quote(text: String?) = text?.let { JsonPrimitive(it).toString() } ?: "null"
        fun event(type: String, vararg fields: String) = (listOf("\"type\":${quote(type)}") + fields).joinToString(",", "{", "}")
        fun session(type: String, id: String = "session-1", metadata: String? = null) =
            event(type, "\"session\":{\"id\":${quote(id)}}", *listOfNotNull(metadata).toTypedArray())
        fun commit(id: String, predecessor: String?) =
            event("input_audio_buffer.committed", "\"item_id\":${quote(id)}", "\"previous_item_id\":${quote(predecessor)}")
        fun partial(id: String, index: Int, text: String, stash: String) =
            event(TEXT, "\"item_id\":${quote(id)}", "\"content_index\":$index", "\"text\":${quote(text)}", "\"stash\":${quote(stash)}")
        fun final(id: String, index: Int, transcript: String) = finalRaw(quote(id), index.toString(), quote(transcript))
        fun finalRaw(id: String, index: String, transcript: String) =
            event(COMPLETED, "\"item_id\":$id", "\"content_index\":$index", "\"transcript\":$transcript")
    }
}
