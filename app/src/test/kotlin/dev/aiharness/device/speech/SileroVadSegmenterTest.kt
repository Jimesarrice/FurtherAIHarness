package dev.aiharness.device.speech

import com.k2fsa.sherpa.onnx.SpeechSegment
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.speech.SileroVadSegmenter.Admission
import dev.aiharness.device.speech.SileroVadSegmenter.Boundary
import dev.aiharness.device.speech.SileroVadSegmenter.Outcome
import dev.aiharness.device.speech.SileroVadSegmenter.Companion.WINDOW_SAMPLES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class SileroVadSegmenterTest {
    @Test fun chunkSplitsDoNotChangeFrameContentsOrSessionOffsets() = runTest {
        val pcm = ShortArray(2 * WINDOW_SAMPLES) { (it - 256).toShort() }.apply {
            this[0] = Short.MIN_VALUE
            this[1] = Short.MAX_VALUE
        }
        for (chunks in listOf(listOf(pcm), listOf(pcm.copyOfRange(0, 1), pcm.copyOfRange(1, 531), pcm.copyOfRange(531, pcm.size)))) {
            val f = Fixture().apply {
                afterFeed = { fed ->
                    if (fed == WINDOW_SAMPLES) enqueue(127, 200) else enqueue(511, 300)
                }
            }
            assertEquals(Outcome.INPUT_EXHAUSTED, f.runChunks(chunks, StandardTestDispatcher(testScheduler)))
            assertEquals(listOf(Boundary(127, 327), Boundary(511, 811)), f.boundaries)
            assertEquals(pcm.map { it / 32768f }, f.frames.flatMap { it.toList() })
            assertContentEquals(pcm, chunks.flatMap { it.toList() }.toShortArray())
            assertEquals(1, f.calls.count { it == "open" })
            f.assertClosed()
        }
    }

    @Test fun eofPadsOnlyThePartialWindowAndFlushesWithoutPublishingPadding() = runTest {
        val f = Fixture().apply {
            afterFlush = {
                enqueue(500, 100)
                enqueue(600, 50) // Wholly in zero-padding.
            }
        }
        val pcm = ShortArray(540) { 16_384 }
        assertEquals(Outcome.INPUT_EXHAUSTED, f.runChunks(listOf(pcm), StandardTestDispatcher(testScheduler)))
        assertEquals(listOf(Boundary(500, 540)), f.boundaries)
        assertEquals(List(28) { 0.5f } + List(484) { 0f }, f.frames.last().toList())
        assertEquals(2, f.calls.count { it == "pop" })
        assertEquals(listOf("flush", "front", "pop", "front", "pop", "close"), f.calls.takeLast(6))
        f.assertClosed()
    }

    @Test fun silenceSucceedsWithoutSegmentsEvenForSubWindowInput() = runTest {
        val f = Fixture()
        assertEquals(Outcome.INPUT_EXHAUSTED, f.runChunks(listOf(ShortArray(17)), StandardTestDispatcher(testScheduler)))
        assertTrue(f.boundaries.isEmpty())
        assertTrue(f.frames.single().all { it == 0f })
        assertEquals(1, f.calls.count { it == "flush" })
        f.assertClosed()
    }

    @Test fun rejectsInvalidFormatAndEmptyOrOversizedInitialInputBeforeAdmission() = runTest {
        val f = Fixture()
        val worker = StandardTestDispatcher(testScheduler)
        val segmenter = f.segmenter(worker)
        for ((rate, channels) in listOf(48_000 to 1, 16_000 to 2)) {
            assertEquals(Outcome.INVALID_PCM_FORMAT, segmenter.segment(rate, channels, { error("Unexpected pull") }) {})
        }
        assertEquals(Outcome.EMPTY_PCM, f.runChunks(emptyList(), worker))
        assertEquals(Outcome.EMPTY_CHUNK, f.runChunks(listOf(ShortArray(0)), worker))
        assertEquals(Outcome.CHUNK_TOO_LONG, f.runChunks(listOf(ShortArray(8_001)), worker))
        assertTrue(f.calls.isEmpty())
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun honorsSp8InputLimitsAndRejectsOverflowBeforePaddingOrFlush() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val full = List(60) { ShortArray(8_000) }
        val exact = Fixture()
        val over = Fixture()
        assertEquals(Outcome.INPUT_EXHAUSTED, exact.runChunks(full, worker))
        assertEquals(Outcome.SESSION_TOO_LONG, over.runChunks(full + ShortArray(1), worker))
        val fullWindows = 480_000 / WINDOW_SAMPLES
        assertEquals((fullWindows + 1) * WINDOW_SAMPLES, exact.fed)
        assertEquals(fullWindows * WINDOW_SAMPLES, over.fed)
        assertEquals(1, exact.calls.count { it == "flush" })
        assertFalse("flush" in over.calls)
        exact.assertClosed()
        over.assertClosed()
    }

    @Test fun laterInvalidChunkDiscardsPendingAudioWithoutFlushing() = runTest {
        for ((size, result) in listOf(0 to Outcome.EMPTY_CHUNK, 8_001 to Outcome.CHUNK_TOO_LONG)) {
            val f = Fixture().apply { afterFeed = { enqueue(0, 10) } }
            val input = ShortArray(WINDOW_SAMPLES + 1) { 3 }
            assertEquals(result, f.runChunks(listOf(input, ShortArray(size)), StandardTestDispatcher(testScheduler)))
            assertEquals(listOf(Boundary(0, 10)), f.boundaries) // Provisional; host discards on failure.
            assertEquals(WINDOW_SAMPLES, f.fed)
            assertFalse("flush" in f.calls)
            assertTrue(input.all { it == 3.toShort() })
            f.assertClosed() // The last partially filled window is also cleared.
        }
    }

    @Test fun stopsAQueueThatNeverEmptiesAtTheSessionOutputLimit() = runTest {
        val f = Fixture().apply { neverEmpty = true }
        assertEquals(Outcome.SEGMENT_LIMIT, f.runChunks(listOf(ShortArray(WINDOW_SAMPLES)), StandardTestDispatcher(testScheduler)))
        assertEquals(128, f.calls.count { it == "front" })
        assertEquals(128, f.calls.count { it == "pop" })
        assertEquals(List(128) { Boundary(it, it + 1) }, f.boundaries)
        assertFalse("flush" in f.calls)
        f.assertClosed()
    }

    @Test fun rejectsMalformedFutureOrOverlappingOffsetsAndClearsTheCopies() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        for ((start, length) in listOf(-1 to 2, 0 to 0, 512 to 1, 511 to 2, Int.MAX_VALUE to 1, 9 to 1)) {
            val f = Fixture().apply { afterFeed = { enqueue(0, 10); enqueue(start, length) } }
            assertEquals(Outcome.VAD_FAILED, f.runChunks(listOf(ShortArray(WINDOW_SAMPLES)), worker))
            assertEquals(listOf(Boundary(0, 10)), f.boundaries)
            assertEquals(1, f.calls.count { it == "pop" })
            f.assertClosed()
        }
    }

    @Test fun standaloneGuardRejectsBusyAndModelMaintenanceBeforeOpening() = runTest {
        val f = Fixture().apply { ready = false }
        val worker = StandardTestDispatcher(testScheduler)
        val pcm = listOf(ShortArray(1))
        assertEquals(Outcome.MODEL_NOT_READY, f.runChunks(pcm, worker))
        assertEquals(listOf("ready"), f.calls)
        assertFalse(LocalInferenceGuard.meetingActive)
        LocalInferenceGuard.beginMeeting()
        try {
            assertEquals(Outcome.LOCAL_INFERENCE_BUSY, f.runChunks(pcm, worker))
            assertTrue(LocalInferenceGuard.meetingActive)
        } finally {
            LocalInferenceGuard.endMeeting()
        }
        LocalInferenceGuard.maintainModels { assertEquals(Outcome.LOCAL_INFERENCE_BUSY, f.runChunks(pcm, worker)) }
        assertEquals(listOf("ready"), f.calls)
    }

    @Test fun hostHeldModeDoesNotReenterUnloadOrReleaseHostReservation() = runTest {
        val f = Fixture()
        val worker = StandardTestDispatcher(testScheduler)
        val pcm = listOf(ShortArray(1))
        assertEquals(Outcome.LOCAL_INFERENCE_BUSY, f.runChunks(pcm, worker, Admission.HOST_HELD))
        assertTrue(f.calls.isEmpty())
        LocalInferenceGuard.beginMeeting()
        try {
            assertEquals(Outcome.INPUT_EXHAUSTED, f.runChunks(pcm, worker, Admission.HOST_HELD))
            assertEquals(listOf("ready", "open", "accept", "flush", "close"), f.calls)
            f.assertClosed(hostHeld = true)
        } finally {
            LocalInferenceGuard.endMeeting()
        }
    }

    @Test fun standaloneNativeStagesRunOffCallerAndUnderReservationThroughCleanup() = runTest {
        val caller = Thread.currentThread()
        val f = Fixture().apply { onCall = { assertNotSame(caller, Thread.currentThread(), it) } }
        assertEquals(Outcome.INPUT_EXHAUSTED, f.runChunks(listOf(ShortArray(1))))
        assertEquals(listOf("ready", "unload", "open", "accept", "flush", "close"), f.calls)
        f.assertClosed()
    }

    @Test fun sanitizedFailuresCloseTheDetectorAndClearFrameEvenWhenCloseThrows() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val load = Fixture().apply { onCall = { if (it == "open") throw UnsatisfiedLinkError("private path") } }
        assertEquals(Outcome.VAD_FAILED, load.runChunks(listOf(ShortArray(1)), worker))
        assertFalse(LocalInferenceGuard.meetingActive)
        val feed = Fixture().apply { onCall = { if (it == "accept" || it == "close") error("private path") } }
        assertEquals(Outcome.VAD_FAILED, feed.runChunks(listOf(shortArrayOf(123)), worker))
        feed.assertClosed()
    }

    @Test fun cancellationAtNativeBoundariesDropsLateResultsAndCleansUp() = runTest {
        for (stage in listOf("open", "accept", "flush", "front", "pop")) {
            val f = Fixture().apply { afterFlush = { enqueue(0, 1) } }
            val task = async {
                val job = currentCoroutineContext().job
                f.onCall = { if (it == stage) job.cancel(CancellationException("private path")) }
                f.runChunks(listOf(shortArrayOf(123)), StandardTestDispatcher(testScheduler))
            }
            assertFailsWith<CancellationException> { task.await() }
            assertTrue(f.boundaries.isEmpty(), stage)
            assertEquals(listOf(stage, "close"), f.calls.takeLast(2))
            f.assertClosed()
        }
    }

    @Test fun doesNotPrefetchWhileDeliveringAndCancelsIdleInputWithoutFlush() = runTest {
        val f = Fixture().apply { afterFeed = { enqueue(0, 4) } }
        val inCallback = CompletableDeferred<Unit>()
        val resumeCallback = CompletableDeferred<Unit>()
        val waitingForPcm = CompletableDeferred<Unit>()
        var pulls = 0
        val task = async {
            f.segmenter(StandardTestDispatcher(testScheduler)).segment(16_000, 1, {
                if (++pulls == 1) ShortArray(WINDOW_SAMPLES) else {
                    waitingForPcm.complete(Unit)
                    awaitCancellation()
                }
            }) {
                inCallback.complete(Unit)
                resumeCallback.await()
            }
        }
        inCallback.await()
        assertEquals(1, pulls)
        resumeCallback.complete(Unit)
        waitingForPcm.await()
        assertTrue(LocalInferenceGuard.meetingActive)
        task.cancel()
        assertFailsWith<CancellationException> { task.await() }
        assertFalse("flush" in f.calls)
        f.assertClosed()
    }

    private class Fixture : SileroVadSegmenter.Detector {
        val calls = mutableListOf<String>()
        val boundaries = mutableListOf<Boundary>()
        val frames = mutableListOf<FloatArray>()
        private val queue = ArrayDeque<SpeechSegment>()
        private val returnedCopies = mutableListOf<FloatArray>()
        private var frameBuffer: FloatArray? = null
        var fed = 0
        var ready = true
        var neverEmpty = false
        var afterFeed: (Int) -> Unit = {}
        var afterFlush: () -> Unit = {}
        var onCall: (String) -> Unit = {}

        fun segmenter(worker: CoroutineDispatcher? = null): SileroVadSegmenter {
            val checkReady = { record("ready"); ready }
            val open = { record("open"); this }
            val unload: suspend () -> Unit = { record("unload") }
            return if (worker == null) SileroVadSegmenter(checkReady, open, unload)
            else SileroVadSegmenter(checkReady, open, unload, worker)
        }

        suspend fun runChunks(
            chunks: List<ShortArray>,
            worker: CoroutineDispatcher? = null,
            admission: Admission = Admission.STANDALONE,
        ): Outcome {
            val iterator = chunks.iterator()
            return segmenter(worker).segment(16_000, 1, { if (iterator.hasNext()) iterator.next() else null }, admission) {
                assertTrue(LocalInferenceGuard.meetingActive)
                boundaries += it
            }
        }

        fun enqueue(start: Int, length: Int) {
            queue += SpeechSegment(start, FloatArray(length) { 0.75f })
        }

        fun assertClosed(hostHeld: Boolean = false) {
            assertEquals("close", calls.last())
            assertEquals(1, calls.count { it == "close" })
            assertEquals(hostHeld, LocalInferenceGuard.meetingActive)
            assertTrue(frameBuffer?.all { it == 0f } != false)
            assertTrue(returnedCopies.all { samples -> samples.all { it == 0f } })
        }

        override fun acceptWaveform(samples: FloatArray) {
            assertEquals(WINDOW_SAMPLES, samples.size)
            frameBuffer = samples
            record("accept")
            fed += samples.size
            if (frames.size < 2) frames += samples.copyOf()
            afterFeed(fed)
        }

        override fun isEmpty(): Boolean = !neverEmpty && queue.isEmpty()

        override fun front(): SpeechSegment {
            val raw = if (neverEmpty) SpeechSegment(returnedCopies.size, floatArrayOf(0.75f)) else queue.first()
            returnedCopies += raw.samples
            record("front")
            return raw
        }

        override fun pop() {
            if (!neverEmpty) queue.removeFirst()
            record("pop")
        }

        override fun flush() {
            record("flush")
            afterFlush()
        }

        override fun close() {
            queue.clear()
            record("close")
        }

        private fun record(call: String) {
            assertTrue(LocalInferenceGuard.meetingActive, call)
            calls += call
            onCall(call)
        }
    }
}
