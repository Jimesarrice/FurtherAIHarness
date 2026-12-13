package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationFixtureSpeechInputEngine.AudioBatch
import dev.aiharness.core.engine.RealtimeDictationFixtureSpeechInputEngine.Observations
import dev.aiharness.core.engine.SpeechInputEvent.Completed
import dev.aiharness.core.engine.SpeechInputEvent.Failed
import dev.aiharness.core.engine.SpeechInputEvent.Final
import dev.aiharness.core.engine.SpeechInputEvent.Partial
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

class RealtimeDictationFixtureSpeechInputEngineTest {
    @Test
    fun `a cold capture stopped before collecting completes without creating a binding`() = runBlocking {
        val capture = engine().start()
        assertEquals(Observations(), capture.observations)
        capture.stop()
        capture.stop()
        assertEquals(listOf(Completed), capture.events.toList())
        capture.cancel()
        assertEquals(Observations(), capture.observations)
    }

    @Test
    fun `precollection Cancel overrides Stop and leaves an empty single-use flow`() = runBlocking {
        for (stopFirst in listOf(true, false)) {
            val capture = engine().start()
            if (stopFirst) capture.stop()
            capture.cancel()
            capture.stop()
            capture.cancel()
            assertEquals(emptyList(), capture.events.toList())
            assertFailsWith<IllegalStateException> { capture.events.toList() }
            assertEquals(Observations(), capture.observations)
        }
    }

    @Test
    fun `a second sequential collection is rejected without reopening a completed binding`() = runBlocking {
        val capture = engine().start()
        assertEquals(listOf(preview("draft"), FINAL, Completed), capture.events.toList())
        assertFailsWith<IllegalStateException> { capture.events.toList() }
        assertEquals(Observations(1, 1, 1, 1), capture.observations)
    }

    @Test
    fun `a second concurrent collection is rejected while the first downstream is suspended`() = runBlocking {
        withTimeout(5.seconds) {
            val capture = engine().start()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first = async {
                buildList<SpeechInputEvent> {
                    capture.events.collect {
                        add(it)
                        if (it is Partial) {
                            entered.complete(Unit)
                            release.await()
                        }
                    }
                }
            }
            entered.await()
            assertEquals(Observations(1, 1, 0, 0), capture.observations)
            assertTrue(async(Dispatchers.Default) { runCatching { capture.events.toList() }.exceptionOrNull() }
                .await() is IllegalStateException)
            assertEquals(Observations(1, 1, 0, 0), capture.observations)
            release.complete(Unit)
            assertEquals(listOf(preview("draft"), FINAL, Completed), first.await())
            assertEquals(Observations(1, 1, 1, 1), capture.observations)
        }
    }

    @Test
    fun `real frames replace and clear drafts deduplicate finals and preserve sentence indices`() = runBlocking {
        val capture = engine(
            batches = listOf(batch(COMMIT, partial("a", "b"), partial("a", "b"), partial("ac"), partial(""), FINAL_FRAME, FINAL_FRAME),
                batch(SECOND_COMMIT, SECOND_FINAL)),
            finish = listOf(FINISHED, ERROR), // No replay or processing after the actual terminal.
        ).start()
        assertEquals(
            listOf(preview("ab"), preview("ac"), preview(""), FINAL, Final(1, "second", CLOUD), Completed),
            capture.events.toList(),
        )
        assertEquals(Observations(1, 2, 1, 1), capture.observations)
    }

    @Test
    fun `script EOF is failure even after a final or an observed Finish`() = runBlocking {
        for (finish in listOf(null, emptyList<String>())) {
            val capture = engine(batches = listOf(batch(COMMIT, FINAL_FRAME)), finish = finish).start()
            assertEquals(listOf(FINAL, INVALID), capture.events.toList())
            assertEquals(Observations(1, 1, if (finish == null) 0 else 1, 1), capture.observations)
        }
    }

    @Test
    fun `unobserved append and Finish cannot deliver their response tails`() = runBlocking {
        val invalidBatch = AudioBatch(byteArrayOf(0), "append", listOf(COMMIT, FINAL_FRAME))
        val badAppend = engine(batches = listOf(invalidBatch)).start()
        assertEquals(listOf(INVALID), badAppend.events.toList())
        assertEquals(Observations(updates = 1, closes = 1), badAppend.observations)

        val badFinish = RealtimeDictationFixtureSpeechInputEngine(CREATED, IGNORED, emptyList(), listOf(FINISHED)).start()
        assertEquals(listOf(INVALID), badFinish.events.toList())
        assertEquals(Observations(updates = 1, closes = 1), badFinish.observations)

        val badUpdate = RealtimeDictationFixtureSpeechInputEngine(IGNORED, UPDATED, emptyList()).start()
        assertEquals(listOf(INVALID), badUpdate.events.toList())
        assertEquals(Observations(closes = 1), badUpdate.observations)
    }

    @Test
    fun `Stop during a partial drains only the admitted batch and sends neither another append nor Finish`() = runBlocking {
        withTimeout(5.seconds) {
            val capture = engine(batches = listOf(batch(COMMIT, PARTIAL, FINAL_FRAME), batch(SECOND_COMMIT, SECOND_FINAL))).start()
            val previewReceived = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val result = async {
                buildList<SpeechInputEvent> {
                    capture.events.collect {
                        add(it)
                        if (it is Partial) {
                            previewReceived.complete(Unit)
                            release.await()
                        }
                    }
                }
            }
            previewReceived.await()
            capture.stop()
            capture.stop()
            assertEquals(Observations(1, 1, 0, 0), capture.observations)
            release.complete(Unit)
            assertEquals(listOf(preview("draft"), FINAL, Completed), result.await())
            assertEquals(Observations(1, 1, 0, 1), capture.observations)
        }
    }

    @Test
    fun `Stop after Finish admission drains its own tail and preserves a real success or failure`() = runBlocking {
        for ((end, outcome) in listOf(FINISHED to Completed, ERROR to INVALID)) {
            val capture = engine(batches = listOf(batch(COMMIT)), finish = listOf(PARTIAL, FINAL_FRAME, end)).start()
            val events = buildList {
                capture.events.collect {
                    add(it)
                    if (it is Partial) {
                        assertEquals(Observations(1, 1, 1, 0), capture.observations)
                        capture.stop()
                    }
                }
            }
            assertEquals(listOf(preview("draft"), FINAL, outcome), events)
            assertEquals(Observations(1, 1, 1, 1), capture.observations)
        }
    }

    @Test
    fun `Stop does not invent a final or hide a failure in the admitted batch`() = runBlocking {
        for ((tail, expected) in listOf(emptyList<String>() to Completed, listOf(ERROR, FINAL_FRAME) to INVALID)) {
            val capture = engine(batches = listOf(batch(COMMIT, PARTIAL, *tail.toTypedArray()))).start()
            val events = buildList {
                capture.events.collect {
                    add(it)
                    if (it is Partial) capture.stop()
                    if (it == expected) assertEquals(1, capture.observations.closes)
                }
            }
            assertEquals(listOf(preview("draft"), expected), events)
            assertEquals(Observations(1, 1, 0, 1), capture.observations)
        }
    }

    @Test
    fun `capture and Finish deadlines are failures even while Stop is draining`() = runBlocking {
        for (finishing in listOf(false, true)) {
            for (emptyTail in listOf(false, true)) {
                val clock = TestTimeSource()
                val tail = if (emptyTail) emptyList() else listOf(FINAL_FRAME, FINISHED)
                val preview = listOf(COMMIT, PARTIAL)
                val capture = if (finishing) engine(emptyList(), preview + tail, clock).start()
                    else engine(listOf(batch(*(preview + tail).toTypedArray())), null, clock).start()
                val events = buildList {
                    capture.events.collect {
                        add(it)
                        if (it is Partial) {
                            clock += if (finishing) 5.seconds else 30.seconds
                            capture.stop()
                        }
                    }
                }
                assertEquals(listOf(preview("draft"), INVALID), events)
                assertEquals(Observations(1, if (finishing) 0 else 1, if (finishing) 1 else 0, 1), capture.observations)
            }
        }
    }

    @Test
    fun `Cancel overrides active Stop revokes before notifying suspended downstream and leaves parent active`() = runBlocking {
        withTimeout(5.seconds) {
            val capture = engine().start()
            val entered = CompletableDeferred<Unit>()
            val interrupted = CompletableDeferred<Observations>()
            val events = mutableListOf<SpeechInputEvent>()
            val collector = async {
                capture.events.collect {
                    events += it
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        interrupted.complete(capture.observations)
                    }
                }
            }
            entered.await()
            capture.stop()
            capture.cancel()
            capture.cancel()
            capture.stop()
            collector.await()
            assertTrue(currentCoroutineContext().isActive)
            assertEquals(Observations(1, 1, 0, 1), interrupted.await())
            assertEquals(listOf<SpeechInputEvent>(preview("draft")), events)
            assertEquals(Observations(1, 1, 0, 1), capture.observations)
        }
    }

    @Test
    fun `Cancel invoked inline stops after the in flight preview without cancelling the caller`() = runBlocking {
        val capture = engine().start()
        val events = buildList {
            capture.events.collect {
                add(it)
                capture.cancel()
            }
        }
        assertEquals(listOf<SpeechInputEvent>(preview("draft")), events)
        assertTrue(currentCoroutineContext().isActive)
        assertEquals(Observations(1, 1, 0, 1), capture.observations)
    }

    @Test
    fun `external collector cancellation propagates and closes exactly once`() = runBlocking {
        withTimeout(5.seconds) {
            val capture = engine().start()
            val entered = CompletableDeferred<Unit>()
            val events = mutableListOf<SpeechInputEvent>()
            val collector = async {
                capture.events.collect {
                    events += it
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
            entered.await()
            val reason = CancellationException("External collector cancellation")
            collector.cancel(reason)
            assertEquals(reason.message, assertFailsWith<CancellationException> { collector.await() }.message)
            capture.cancel()
            assertEquals(listOf<SpeechInputEvent>(preview("draft")), events)
            assertEquals(Observations(1, 1, 0, 1), capture.observations)
        }
    }

    @Test
    fun `downstream exceptions are not rewritten as expected failure or owner cancellation`() = runBlocking {
        for (reason in listOf(DownstreamFailure(), DownstreamCancellation())) {
            val capture = engine().start()
            val events = mutableListOf<SpeechInputEvent>()
            val thrown = assertFailsWith<Exception> {
                capture.events.collect {
                    events += it
                    throw reason
                }
            }
            assertSame(reason, thrown)
            capture.cancel()
            assertEquals(listOf<SpeechInputEvent>(preview("draft")), events)
            assertEquals(Observations(1, 1, 0, 1), capture.observations)
        }
    }

    @Test
    fun `an independent downstream cancellation during owner cancellation still propagates`() = runBlocking {
        val capture = engine().start()
        val reason = DownstreamCancellation()
        val thrown = assertFailsWith<CancellationException> {
            capture.events.collect {
                assertEquals(preview("draft"), it)
                capture.cancel()
                throw reason
            }
        }
        assertSame(reason, thrown)
        assertTrue(currentCoroutineContext().isActive)
        assertEquals(Observations(1, 1, 0, 1), capture.observations)
    }

    @Test
    fun `cancelling one capture cannot revoke a second live capture using the same script IDs`() = runBlocking {
        withTimeout(5.seconds) {
            val engine = engine()
            val first = engine.start()
            val second = engine.start()
            val firstEntered = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val secondRelease = CompletableDeferred<Unit>()
            val firstEvents = mutableListOf<SpeechInputEvent>()
            val a = async {
                first.events.collect {
                    firstEvents += it
                    firstEntered.complete(Unit)
                    awaitCancellation()
                }
            }
            val b = async {
                buildList {
                    second.events.collect {
                        add(it)
                        if (it is Partial) {
                            secondEntered.complete(Unit)
                            secondRelease.await()
                        }
                    }
                }
            }
            firstEntered.await()
            secondEntered.await()
            first.cancel()
            a.await()
            assertEquals(listOf<SpeechInputEvent>(preview("draft")), firstEvents)
            assertTrue(b.isActive)
            assertEquals(Observations(1, 1, 0, 1), first.observations)
            assertEquals(Observations(1, 1, 0, 0), second.observations)
            secondRelease.complete(Unit)
            assertEquals(listOf(preview("draft"), FINAL, Completed), b.await())
            assertEquals(Observations(1, 1, 1, 1), second.observations)
        }
    }

    @Test
    fun `constructor owns the batch response and Finish lists before any collector runs`() = runBlocking {
        val pcm = ByteArray(2)
        val replies = mutableListOf(COMMIT, PARTIAL, FINAL_FRAME)
        val batches = mutableListOf(AudioBatch(pcm, "append", replies))
        val finish = mutableListOf(FINISHED)
        val engine = engine(batches, finish)
        pcm.fill(127)
        replies.clear()
        batches[0] = batch(ERROR)
        finish[0] = ERROR
        repeat(2) {
            val capture = engine.start()
            assertEquals(listOf(preview("draft"), FINAL, Completed), capture.events.toList())
            assertEquals(Observations(1, 1, 1, 1), capture.observations)
        }
    }

    @Test
    fun `script limits include combined response frames and exact size boundaries`() = runBlocking {
        val padded = IGNORED.padEnd(16_384)
        val limitBatches = List(63) { batch() } + AudioBatch(ByteArray(3_200), "a".repeat(32), List(379) { IGNORED } + listOf(COMMIT, FINAL_FRAME))
        val capture = RealtimeDictationFixtureSpeechInputEngine(CREATED.padEnd(16_384), UPDATED, limitBatches, listOf(FINISHED)).start()
        assertEquals(listOf(FINAL, Completed), capture.events.toList())
        assertEquals(Observations(1, 64, 1, 1), capture.observations)
        assertFailsWith<IllegalArgumentException> { engine(List(65) { batch() }) }
        assertFailsWith<IllegalArgumentException> { engine(limitBatches, listOf(padded, FINISHED)) }
        assertFailsWith<IllegalArgumentException> { engine(listOf(batch(padded + " "))) }
        assertFailsWith<IllegalArgumentException> { engine(listOf(AudioBatch(ByteArray(3_201), "id", emptyList()))) }
        assertFailsWith<IllegalArgumentException> { engine(listOf(AudioBatch(ByteArray(2), "a".repeat(33), emptyList()))) }
        Unit
    }

    // Extra fields prevent stack recovery from constructing copies: these tests assert identity.
    private class DownstreamFailure : IllegalStateException("Downstream failure") {
        @Suppress("unused") private val identity = Any()
    }
    private class DownstreamCancellation : CancellationException("Downstream cancellation") {
        @Suppress("unused") private val identity = Any()
    }

    private companion object {
        const val CREATED = """{"type":"session.created","session":{"id":"fixture"}}"""
        const val UPDATED = """{"type":"session.updated","session":{"id":"fixture"}}"""
        const val COMMIT = """{"type":"input_audio_buffer.committed","item_id":"first","previous_item_id":null}"""
        const val SECOND_COMMIT = """{"type":"input_audio_buffer.committed","item_id":"second","previous_item_id":"first"}"""
        const val FINAL_FRAME = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"first","content_index":0,"transcript":"final"}"""
        const val SECOND_FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"second","content_index":0,"transcript":"second"}"""
        const val FINISHED = """{"type":"session.finished"}"""
        const val IGNORED = """{"type":"input_audio_buffer.speech_started"}"""
        const val ERROR = """{"type":"error"}"""
        val PARTIAL = partial("draft")
        val FINAL = Final(0, "final", CLOUD)
        val INVALID = Failed("realtime_dictation_result_invalid")

        fun partial(text: String, stash: String = "") =
            """{"type":"conversation.item.input_audio_transcription.text","item_id":"first","content_index":0,"text":"$text","stash":"$stash"}"""
        fun preview(text: String) = Partial(0, text, CLOUD)
        fun batch(vararg frames: String) = AudioBatch(byteArrayOf(0, 0), "append", frames.toList())
        fun engine(
            batches: List<AudioBatch> = listOf(batch(COMMIT, PARTIAL, FINAL_FRAME)),
            finish: List<String>? = listOf(FINISHED),
            clock: kotlin.time.TimeSource = kotlin.time.TimeSource.Monotonic,
        ) = RealtimeDictationFixtureSpeechInputEngine(CREATED, UPDATED, batches, finish, clock)
    }
}
