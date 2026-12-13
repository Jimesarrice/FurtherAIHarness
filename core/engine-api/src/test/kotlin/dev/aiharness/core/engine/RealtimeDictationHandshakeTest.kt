package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationHandshake.Result.Failed
import dev.aiharness.core.engine.RealtimeDictationHandshake.Result.ProtocolReady
import dev.aiharness.core.engine.RealtimeDictationHandshake.Result.Waiting
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.coroutines.CancellationException
import org.junit.Test

class RealtimeDictationHandshakeTest {
    @Test
    fun acceptedCreatedThenSameSessionUpdatedMakesExactlyOneFixedUpdate() {
        val handshake = RealtimeDictationHandshake()
        val emitted = mutableListOf<String>()
        val enqueue: (RealtimeDictationHandshake.Update) -> Boolean = { emitted.add(it.encode()) }
        assertEquals(Waiting, handshake.onText(metadata, enqueue))
        assertEquals(emptyList(), emitted)
        assertEquals(Waiting, handshake.onText(created, enqueue))
        assertEquals(Waiting, handshake.onText(metadata, enqueue))
        assertEquals(ProtocolReady, handshake.onText(updated, enqueue))
        assertEquals(Failed, handshake.onText(created, enqueue))
        assertEquals(Failed, handshake.onText(updated, enqueue))
        assertEquals(listOf(expectedUpdate), emitted)
    }

    @Test
    fun unsolicitedWrongSessionAndDuplicateLifecycleAreTerminal() {
        val unsolicited = RealtimeDictationHandshake()
        assertEquals(Failed, unsolicited.onText(updated, ::unexpectedEnqueue))
        assertEquals(Failed, unsolicited.onText(created, ::unexpectedEnqueue))
        for (frame in listOf(created, updated.replace("fixture-a", "fixture-b"), updated.replace("fixture-a", " "),
            """{"type":"session.finished"}""", """{"type":"error","message":"private fixture"}""")) {
            val handshake = RealtimeDictationHandshake()
            assertEquals(Waiting, handshake.onText(created) { true })
            assertEquals(Failed, handshake.onText(frame, ::unexpectedEnqueue))
            assertEquals(Failed, handshake.onText(updated, ::unexpectedEnqueue))
        }
    }

    @Test
    fun strictParserChecksEscapedDuplicateKeysDepthAndUtf16Size() {
        val padded = created + " ".repeat(RealtimeDictationHandshake.MAX_TEXT_UNITS - created.length)
        assertEquals(Waiting, RealtimeDictationHandshake().onText(padded) { true })
        for (frame in listOf(
            padded + " ",
            created.replace("\"id\":", "\"\\u0069d\":\"fixture-a\",\"id\":"),
            created.dropLast(1) + ",\"extra\":" + "[".repeat(8) + "0" + "]".repeat(8) + "}",
            created.replace("fixture-a", "\\uD800"),
            created + created,
        )) {
            assertEquals(Failed, RealtimeDictationHandshake().onText(frame, ::unexpectedEnqueue))
        }
    }

    @Test
    fun ignoredMetadataUsesActualParserFrameBudgetIncludingHandshake() {
        for ((padding, expected) in listOf(382 to ProtocolReady, 383 to Failed)) {
            val handshake = RealtimeDictationHandshake()
            repeat(padding) { assertEquals(Waiting, handshake.onText(metadata, ::unexpectedEnqueue)) }
            assertEquals(Waiting, handshake.onText(created) { true })
            assertEquals(expected, handshake.onText(updated, ::unexpectedEnqueue))
        }
    }

    @Test
    fun inlineTextCannotClaimEvenIfEnqueueSubsequentlySucceeds() {
        val handshake = RealtimeDictationHandshake()
        assertEquals(Waiting, handshake.onText(created) {
            assertEquals(Waiting, handshake.onText(updated, ::unexpectedEnqueue))
            true
        })
        assertEquals(Waiting, handshake.onText(metadata, ::unexpectedEnqueue))
        assertEquals(ProtocolReady, handshake.onText(updated, ::unexpectedEnqueue))
    }

    @Test
    fun refusedOrThrowingEnqueueRetiresBeforeAnyLaterAckCanCount() {
        val enqueueVariants: List<() -> Boolean> = listOf({ false }, { throw IllegalStateException("private fixture") })
        for (enqueue in enqueueVariants) {
            val handshake = RealtimeDictationHandshake()
            assertEquals(Failed, handshake.onText(created) {
                assertEquals(Waiting, handshake.onText(updated, ::unexpectedEnqueue))
                enqueue()
            })
            assertEquals(Failed, handshake.onText(updated, ::unexpectedEnqueue))
            assertEquals(Failed, handshake.onText(created, ::unexpectedEnqueue))
        }
    }

    @Test
    fun cancellationPreservesTheOriginalExceptionAndRetires() {
        val handshake = RealtimeDictationHandshake()
        val original = CancellationException("synthetic enqueue cancellation")
        assertSame(original, assertFailsWith<CancellationException> { handshake.onText(created) { throw original } })
        assertEquals(Failed, handshake.onText(updated, ::unexpectedEnqueue))
        val cancelledInline = RealtimeDictationHandshake()
        assertEquals(Failed, cancelledInline.onText(created) { cancelledInline.cancel(); true })
        assertEquals(Failed, cancelledInline.onText(updated, ::unexpectedEnqueue))
    }

    private fun unexpectedEnqueue(update: RealtimeDictationHandshake.Update): Boolean =
        throw AssertionError("Unexpected handshake Update: ${update.encode()}")

    private companion object {
        const val created = """{"type":"session.created","session":{"id":"fixture-a"}}"""
        const val updated = """{"type":"session.updated","session":{"id":"fixture-a"}}"""
        const val metadata = """{"type":"conversation.item.created"}"""
        const val expectedUpdate = """{"event_id":"dictation_handshake","type":"session.update","session":{"modalities":["text"],"input_audio_format":"pcm","sample_rate":16000,"turn_detection":{"type":"server_vad"}}}"""
    }
}
