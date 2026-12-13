package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationSocketFixture.Kind
import dev.aiharness.core.engine.RealtimeDictationSocketFixture.Outbound
import dev.aiharness.core.engine.RealtimeDictationSocketFixture.Progress.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CancellationException

class RealtimeDictationSocketFixtureTest {
    @Test
    fun exactTypedScriptAndOneFixedFrameRequireExplicitFinishAndAck() = with(Scenario()) {
        assertEquals(Waiting, protocol.append(enqueue))
        results()
        assertEquals(ReadyToFinish, protocol.tick())
        assertEquals(listOf(Kind.Update, Kind.Append), sent.map { it.kind })
        assertEquals(Waiting, protocol.finish(enqueue))
        assertEquals(Waiting, protocol.finish(enqueue))
        assertEquals(Completed, text(ack))
        assertEquals(Failed, text(ack))
        assertEquals(listOf(Kind.Update, Kind.Append, Kind.Finish), sent.map { it.kind })
        assertEquals(expected, sent.map { it.encode() })
    }

    @Test
    fun wrongOrderOrTypedResultCannotBeRepairedIntoSuccess() {
        for (bad in listOf(preview, clear, final, ack)) with(Scenario()) {
            audio()
            assertEquals(Failed, text(bad)) // No commit; silence has no implied result.
            assertEquals(Failed, protocol.finish(enqueue))
        }
        for ((stage, bad) in listOf(
            0 to preview.replace("thetic", "thEtic"),
            0 to preview.replace("\"text\":\"syn\"", "\"text\":\"syn\",\"te\\u0078t\":\"syn\""),
            1 to preview,
            1 to final,
            2 to final.replace("fixture final", "different final"),
            2 to ack,
        )) with(Scenario()) {
            audio()
            assertEquals(Waiting, text(commit))
            listOf(preview, clear).take(stage).forEach { assertEquals(Waiting, text(it)) }
            assertEquals(Failed, text(bad))
            assertEquals(Failed, protocol.finish(enqueue))
            assertEquals(2, sent.size)
        }
    }

    @Test
    fun mismatchedSessionAndEarlyAckAreNotReadinessOrCompletion() {
        with(Scenario()) {
            assertEquals(Waiting, text(created))
            assertEquals(Failed, text(updated.replace("diagnostic", "other")))
            assertEquals(Failed, protocol.append(enqueue))
        }
        with(Scenario()) {
            results()
            assertEquals(Failed, text(ack))
            assertEquals(Failed, protocol.finish(enqueue))
        }
        with(Scenario()) {
            results()
            assertEquals(Waiting, protocol.finish(enqueue))
            assertEquals(Failed, text("""{"type":"session.finished","session":{"id":"other"}}"""))
        }
    }

    @Test
    fun reentrantReplyNeverCountsAndRefusedOrThrowingEnqueueRetires() {
        for (outcome in 0..2) with(Scenario()) {
            val original = CancellationException("fixed fixture")
            val rejected: (Outbound) -> Boolean = {
                assertEquals(Waiting, text(updated))
                when (outcome) {
                    0 -> false
                    1 -> error("fixture failure")
                    else -> throw original
                }
            }
            if (outcome == 2) assertSame(original, assertFailsWith<CancellationException> {
                protocol.onText(created, rejected)
            }) else assertEquals(Failed, protocol.onText(created, rejected))
            assertEquals(Failed, text(updated))
            assertTrue(sent.isEmpty())
        }
    }

    @Test
    fun openingCaptureAndFinishUseBoundedCallerDrivenTime() {
        with(Scenario()) {
            clock += 5.seconds
            assertEquals(Failed, text(created))
            assertTrue(sent.isEmpty())
        }
        with(Scenario()) {
            audio()
            clock += 30.seconds
            assertEquals(Failed, text(commit))
        }
        with(Scenario()) {
            results()
            assertEquals(Waiting, protocol.finish(enqueue))
            clock += 5.seconds
            assertEquals(Failed, text(ack))
        }
    }

    private class Scenario {
        val clock = TestTimeSource()
        val protocol = RealtimeDictationSocketFixture(clock)
        val sent = mutableListOf<Outbound>()
        val enqueue: (Outbound) -> Boolean = { sent.add(it) }
        fun text(json: String) = protocol.onText(json, enqueue)
        fun audio() {
            assertEquals(Waiting, text(created))
            assertEquals(ReadyForAudio, text(updated))
            assertEquals(Waiting, protocol.append(enqueue))
        }
        fun results() {
            audio()
            for (frame in listOf(commit, preview, clear)) assertEquals(Waiting, text(frame))
            assertEquals(ReadyToFinish, text(final))
        }
    }

    private companion object {
        const val created = """{"type":"session.created","session":{"id":"diagnostic"}}"""
        const val updated = """{"type":"session.updated","session":{"id":"diagnostic"}}"""
        const val commit = """{"type":"input_audio_buffer.committed","item_id":"diagnostic-item","previous_item_id":null}"""
        const val preview = """{"type":"conversation.item.input_audio_transcription.text","item_id":"diagnostic-item","content_index":0,"text":"syn","stash":"thetic"}"""
        const val clear = """{"type":"conversation.item.input_audio_transcription.text","item_id":"diagnostic-item","content_index":0,"text":"","stash":""}"""
        const val final = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"diagnostic-item","content_index":0,"transcript":"fixture final"}"""
        const val ack = """{"type":"session.finished"}"""
        val expected = listOf(
            """{"event_id":"fixture_update","type":"session.update","session":{"modalities":["text"],"input_audio_format":"pcm","sample_rate":16000,"turn_detection":{"type":"server_vad"}}}""",
            """{"event_id":"diagnostic-append","type":"input_audio_buffer.append","audio":"AAA="}""",
            """{"event_id":"fixture_finish","type":"session.finish"}""",
        )
    }
}
