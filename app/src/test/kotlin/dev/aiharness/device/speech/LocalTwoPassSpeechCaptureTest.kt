package dev.aiharness.device.speech

import com.k2fsa.sherpa.onnx.SpeechSegment
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.speech.LocalTwoPassPcmPipeline.FinalSentence
import dev.aiharness.device.speech.LocalTwoPassPcmPipeline.Result
import dev.aiharness.device.speech.LocalTwoPassSpeechCapture.Event
import dev.aiharness.device.speech.SileroVadSegmenter.Boundary
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Draft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LocalTwoPassSpeechCaptureTest {
    @Test fun stopDrainsQueuedChunksAndPartialTailBeforeEof() = runTest {
        val f = Fixture(this)
        val resume = CompletableDeferred<Unit>()
        val borrowed = mutableListOf<ShortArray>()
        val finals = listOf(FinalSentence(0, Boundary(0, 20), "final 1"), FinalSentence(1, Boundary(132, 180), "final 2"))
        f.consume = { next, draft ->
            var seen = 0
            while (true) {
                val pcm = next() ?: break
                assertTrue(borrowed.all { previous -> previous.all { it == 0.toShort() } })
                borrowed += pcm
                if (seen == 0) {
                    draft(Draft("whole draft, not sentence 0"))
                    resume.await()
                }
                pcm.forEach { assertEquals(sample(seen++), it) }
            }
            f.assertReleased()
            assertEquals(f.samplesRead, seen)
            draft(Draft(""))
            Result.Completed(finals)
        }
        val capture = f.engine.start()
        val events = mutableListOf<Event>()
        val collection = launch { capture.events.toList(events) }
        advanceTimeBy(345)
        runCurrent()
        val draft = assertIs<Event.SessionDraft>(events.single()).draft
        assertEquals("whole draft, not sentence 0", draft.text)
        assertEquals(SpeechInputRoute.LOCAL_STREAMING, draft.route)
        assertTrue(f.reserved)
        capture.stop()
        capture.stop()
        advanceTimeBy(10)
        f.assertReleased()
        assertFalse(collection.isCompleted)
        resume.complete(Unit)
        collection.join()
        assertEquals(listOf(1600, 1600, 1600, 720), borrowed.map { it.size })
        assertTrue(borrowed.all { pcm -> pcm.all { it == 0.toShort() } })
        assertEquals("", assertIs<Event.SessionDraft>(events[1]).draft.text)
        assertEquals(finals, assertIs<Event.Completed>(events[2]).sentences)
        assertTrue(finals.all { it.route == SpeechInputRoute.LOCAL_QWEN })
    }

    @Test fun sampleLimitClosesRecorderAndIsNotADeadlineOnFinalization() = runTest {
        val f = Fixture(this)
        val finish = CompletableDeferred<Unit>()
        f.consume = { next, _ ->
            var seen = 0
            while (true) {
                val pcm = next() ?: break
                pcm.forEach { assertEquals(sample(seen++), it) }
            }
            assertEquals(480_000, seen)
            f.assertReleased()
            finish.await()
            Result.Completed(emptyList())
        }
        val task = async { f.engine.start().events.toList() }
        advanceTimeBy(60_000)
        f.assertReleased()
        assertEquals(480_000, f.samplesRead)
        assertFalse(task.isCompleted)
        finish.complete(Unit)
        assertEquals(listOf(Event.Completed(emptyList())), task.await())
    }

    @Test fun timeoutAndContinuityFailureAreNotEof() = runTest {
        suspend fun verify(code: String, configure: (Fixture) -> Unit) {
            val f = Fixture(this)
            configure(f)
            f.consume = { next, _ ->
                while (next() != null) Unit
                error("A failed capture must not signal normal EOF")
            }
            assertEquals(listOf(Event.Failed(code)), f.engine.start().events.toList())
            f.assertReleased()
        }
        verify("capture_timeout") { it.openDelayMs = 32_000 }
        verify("capture_discontinuity") { it.inputRate = 0 } // Empty polls that never catch up.
        verify("capture_discontinuity") { it.readDelayMs = 100 } // Poll gap unsafe for this recorder.
        verify("capture_failed") { it.readError = -3 }
    }

    @Test fun queueOverflowReleasesMicrophoneBeforeBlockingBorrowerAndErasesAfterReturn() = runTest {
        val f = Fixture(this)
        val returnFromJni = CompletableDeferred<Unit>()
        var borrowed: ShortArray? = null
        f.consume = { next, _ ->
            borrowed = assertNotNull(next())
            withContext(NonCancellable) {
                returnFromJni.await()
                assertEquals(sample(0), assertNotNull(borrowed)[0])
            }
            // The driver is cancelled, no stale finals from a noncooperative consumer.
            Result.Completed(listOf(FinalSentence(0, Boundary(0, 2), "late")))
        }
        val capture = f.engine.start()
        val task = async { capture.events.toList() }
        advanceTimeBy(1100)
        f.assertReleased()
        assertEquals(16_000, f.samplesRead) // 1 borrowed, 8 queued, 1 overflow; recording did not wait.
        assertEquals(sample(0), assertNotNull(borrowed)[0])
        assertFalse(task.isCompleted)
        returnFromJni.complete(Unit)
        assertEquals(listOf(Event.Failed("consumer_too_slow")), task.await())
        assertTrue(assertNotNull(borrowed).all { it == 0.toShort() })
    }

    @Test fun blockedDraftCollectorDoesNotPinMicrophoneOrPcm() = runTest {
        val f = Fixture(this)
        val resumeCollector = CompletableDeferred<Unit>()
        val borrowed = CompletableDeferred<ShortArray>()
        f.consume = { next, draft ->
            borrowed.complete(assertNotNull(next()))
            draft(Draft("shown"))
            draft(Draft("not shown")) // Rendezvous: blocked until the host consumes the first draft.
            error("capture already failed")
        }
        val events = mutableListOf<Event>()
        val task = launch {
            f.engine.start().events.collect {
                events += it
                if (it is Event.SessionDraft) resumeCollector.await()
            }
        }
        advanceTimeBy(1100)
        f.assertReleased()
        assertTrue(borrowed.await().all { it == 0.toShort() })
        assertEquals("shown", assertIs<Event.SessionDraft>(events.single()).draft.text)
        resumeCollector.complete(Unit)
        task.join()
        assertEquals(2, events.size)
        assertEquals(Event.Failed("consumer_too_slow"), events.last())
    }

    @Test fun consumerExceptionDropsDraftAndStopsProducerWithoutDraining() = runTest {
        val f = Fixture(this)
        var borrowed: ShortArray? = null
        f.consume = { next, draft ->
            borrowed = assertNotNull(next())
            draft(Draft("private draft"))
            error("private exception detail")
        }
        val events = f.engine.start().events.toList()
        f.assertReleased()
        assertIs<Event.SessionDraft>(events.first())
        assertEquals(Event.Failed("pipeline_failed"), events.last())
        assertEquals(2, events.size)
        assertTrue(assertNotNull(borrowed).all { it == 0.toShort() })
    }

    @Test fun cancellationReleasesMicWithoutWaitingForAnInFlightFirstPass() = runTest {
        val f = Fixture(this)
        val returnFromJni = CompletableDeferred<Unit>()
        val firstRead = CompletableDeferred<ShortArray>()
        f.consume = { next, _ ->
            val borrowed = assertNotNull(next())
            withContext(NonCancellable) {
                firstRead.complete(borrowed)
                returnFromJni.await()
                assertEquals(sample(0), borrowed[0])
            }
            Result.Completed(emptyList())
        }
        val capture = f.engine.start()
        val task = async { capture.events.toList() }
        val borrowed = firstRead.await()
        capture.cancel()
        capture.cancel()
        f.assertReleased()
        assertFalse(task.isCompleted)
        assertEquals(sample(0), borrowed[0])
        returnFromJni.complete(Unit)
        assertTrue(task.await().isEmpty())
        assertTrue(borrowed.all { it == 0.toShort() })
    }

    @Test fun cancellationDuringFinalizationSuppressesBatchAndCollectorCancellationReleasesMic() = runTest {
        val f = Fixture(this)
        val finishing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        f.consume = { next, _ ->
            while (next() != null) Unit
            f.assertReleased()
            withContext(NonCancellable) { finishing.complete(Unit); finish.await() }
            Result.Completed(listOf(FinalSentence(0, Boundary(0, 1), "late")))
        }
        val capture = f.engine.start()
        val task = async { capture.events.toList() }
        advanceTimeBy(140)
        capture.stop()
        finishing.await()
        capture.cancel()
        assertFalse(task.isCompleted)
        finish.complete(Unit)
        assertTrue(task.await().isEmpty())

        val second = Fixture(this)
        second.consume = { next, _ -> assertNotNull(next()); awaitCancellation() }
        val collector = launch { second.engine.start().events.toList() }
        advanceTimeBy(150)
        assertTrue(second.reserved)
        collector.cancelAndJoin()
        second.assertReleased()
    }

    @Test fun recordingStartedCompletesOnlyAfterTheRecorderHasStarted() = runTest {
        val f = Fixture(this)
        val capture = f.engine.start()
        var startedWhenOpened: Boolean? = null
        f.onOpen = { startedWhenOpened = capture.recordingStarted.isCompleted }
        assertFalse(capture.recordingStarted.isCompleted)
        val collection = launch { capture.events.toList() }
        advanceTimeBy(50)
        runCurrent()
        assertEquals(false, startedWhenOpened)
        assertTrue(capture.recordingStarted.isCompleted)
        capture.stop()
        advanceTimeBy(10)
        collection.join()
        f.assertReleased()
    }

    @Test fun recordingStartedNeverCompletesWhenPreflightFailsBeforeTheMicrophone() = runTest {
        val f = Fixture(this)
        f.permitted = false
        val noPermission = f.engine.start()
        assertEquals(listOf(Event.Failed("record_audio_permission_missing")), noPermission.events.toList())
        assertFalse(noPermission.recordingStarted.isCompleted)
        f.permitted = true
        f.busy = true
        val busy = f.engine.start()
        assertEquals(listOf(Event.Failed("microphone_busy")), busy.events.toList())
        assertFalse(busy.recordingStarted.isCompleted)
        assertEquals(0, f.opens)
    }

    @Test fun earlyControlsAndPreflightDoNotOpenRecorderAndCaptureIsSingleUse() = runTest {
        val f = Fixture(this)
        val stopped = f.engine.start()
        stopped.stop()
        assertEquals(listOf(Event.Completed(emptyList())), stopped.events.toList())
        assertFailsWith<IllegalStateException> { stopped.events.toList() }
        val cancelled = f.engine.start()
        cancelled.stop()
        cancelled.cancel()
        assertTrue(cancelled.events.toList().isEmpty())
        assertEquals(0, f.pipelineCalls)
        assertEquals(0, f.opens)
        f.allowed = false
        assertEquals(listOf(Event.Failed("capture_not_allowed")), f.engine.start().events.toList())
        f.allowed = true
        f.permitted = false
        assertEquals(listOf(Event.Failed("record_audio_permission_missing")), f.engine.start().events.toList())
        f.permitted = true
        f.verified = false
        assertEquals(listOf(Event.Failed("asr_assets_not_ready")), f.engine.start().events.toList())
        assertEquals(0, f.pipelineCalls)
        assertEquals(0, f.opens)
        f.verified = true
        f.busy = true
        assertEquals(listOf(Event.Failed("microphone_busy")), f.engine.start().events.toList())
        assertEquals(0, f.opens)
    }

    @Test fun realSp11WithFakeStagesAdmitsBeforeMicAndClosesMicBeforeFlushAndFinalization() = runTest {
        val f = Fixture(this)
        val order = mutableListOf<String>()
        val worker = StandardTestDispatcher(testScheduler)
        val streaming = LocalStreamingPcmPipeline(
            ZipformerStreamingDecoder({ true }, {
                assertTrue(LocalInferenceGuard.meetingActive)
                assertFalse(f.reserved)
                order += "open zip"
                object : ZipformerStreamingDecoder.Recognizer {
                    override fun createStream() = object : ZipformerStreamingDecoder.Stream {
                        private var first = true
                        override fun acceptWaveform(samples: FloatArray) {
                            if (first) assertTrue(f.reserved) // The partial stop tail is delivered after release.
                            first = false
                        }
                        override fun inputFinished(): Unit = throw AssertionError("Two-pass must not finish Zipformer")
                        override fun isReady() = false
                        override fun decode() = error("unexpected decode")
                        override fun result() = error("unexpected result")
                        override fun close() { f.assertReleased(); order += "close stream" }
                    }
                    override fun close() { f.assertReleased(); order += "close zip" }
                }
            }, { error("unexpected nested unload") }, worker),
            SileroVadSegmenter({ true }, {
                assertFalse(f.reserved)
                order += "open vad"
                object : SileroVadSegmenter.Detector {
                    private var queued = false
                    override fun acceptWaveform(samples: FloatArray) = Unit
                    override fun isEmpty() = !queued
                    override fun front() = SpeechSegment(0, FloatArray(2))
                    override fun pop() { queued = false }
                    override fun flush() { f.assertReleased(); order += "flush"; queued = true }
                    override fun close() { f.assertReleased(); order += "close vad" }
                }
            }, { error("unexpected nested unload") }, worker),
            { assertFalse(f.reserved); order += "unload chat" }, worker,
        )
        var failSecondPass = false
        val pipeline = LocalTwoPassPcmPipeline(streaming, decodeSentence = { pcm, hz, channels ->
            f.assertReleased()
            assertFalse(LocalInferenceGuard.meetingActive)
            assertEquals(listOf(sample(0), sample(1)), pcm.toList())
            assertEquals(16_000, hz)
            assertEquals(1, channels)
            order += "finalize"
            if (failSecondPass) Qwen3AsrShortDecoder.Result.Failure(Qwen3AsrShortDecoder.FailureReason.DECODE_FAILED)
            else Qwen3AsrShortDecoder.Result.Success("final")
        })
        val engine = f.createEngine { next, draft, input -> pipeline.run(16_000, 1, next, draft, input) }
        LocalInferenceGuard.configure(8)
        LocalInferenceGuard.beginMeeting()
        try {
            assertEquals(listOf(Event.Failed("streaming_local_inference_busy")), engine.start().events.toList())
            assertTrue(order.isEmpty())
            assertEquals(0, f.opens)
        } finally {
            LocalInferenceGuard.endMeeting()
        }
        f.onOpen = { assertTrue(LocalInferenceGuard.meetingActive); order += "open mic" }
        f.onClose = { order += "close mic" }
        repeat(2) {
            failSecondPass = it == 1
            order.clear()
            val capture = engine.start()
            val task = async { capture.events.toList() }
            advanceTimeBy(110)
            capture.stop()
            val terminal = task.await().single()
            if (failSecondPass) assertEquals(Event.Failed("finalization_decode_failed"), terminal)
            else assertEquals("final", assertIs<Event.Completed>(terminal).sentences.single().text)
            assertEquals(listOf("unload chat", "open zip", "open vad", "open mic", "close mic", "flush",
                "close vad", "close stream", "close zip", "finalize"), order)
        }
    }

    private class Fixture(scope: TestScope) : Qwen3AsrPcmPlatform {
        private val scheduler = scope.testScheduler
        private var clockOffset = 0L
        private fun now() = scheduler.currentTime + clockOffset
        private val worker = StandardTestDispatcher(scheduler)
        var allowed = true
        var permitted = true
        var verified = true
        var busy = false
        var reserved = false
        var samplesRead = 0
        var opens = 0
        var closes = 0
        var pipelineCalls = 0
        var openDelayMs = 0L
        var readDelayMs = 0L
        var inputRate = 16
        var readError: Int? = null
        var onOpen = {}
        var onClose = {}
        private var scratch: ShortArray? = null
        var consume: suspend (suspend () -> ShortArray?, suspend (Draft) -> Unit) -> Result = { next, _ ->
            while (next() != null) Unit
            Result.Completed(emptyList())
        }

        val engine = createEngine { next, draft, input ->
            pipelineCalls++
            input.start()
            try { consume(next, draft) } finally { withContext(NonCancellable) { input.release() } }
        }

        fun createEngine(pipeline: LocalTwoPassSpeechCapture.RunPipeline) = LocalTwoPassSpeechCapture(
            this, { allowed }, { verified }, { action ->
                if (busy) false else {
                    assertFalse(reserved)
                    reserved = true
                    try { action(); true } finally { reserved = false }
                }
            }, pipeline, worker, ::now,
        )

        override fun hasRecordAudioPermission() = permitted

        override fun open(): Qwen3AsrPcmPlatform.Recorder {
            assertTrue(reserved)
            assertEquals(opens++, closes)
            onOpen()
            clockOffset += openDelayMs
            samplesRead = 0
            return object : Qwen3AsrPcmPlatform.Recorder {
                override val bufferCapacitySamples = 8000
                private var startedAt: Long? = null
                override fun start() { startedAt = now() }
                override fun read(pcm: ShortArray, offset: Int, count: Int): Int {
                    assertTrue(reserved)
                    scratch = pcm
                    clockOffset += readDelayMs
                    readError?.let { return it }
                    val available = ((now() - assertNotNull(startedAt)) * inputRate).toInt() - samplesRead
                    val n = minOf(available, count)
                    repeat(n) { pcm[offset + it] = sample(samplesRead++) }
                    return n
                }
                override fun close() {
                    assertTrue(reserved)
                    closes++
                    onClose()
                }
            }
        }

        fun assertReleased() {
            assertFalse(reserved)
            assertTrue(opens > 0)
            assertEquals(opens, closes)
            scratch?.let { assertTrue(it.all { value -> value == 0.toShort() }) }
        }
    }

    private companion object {
        fun sample(index: Int) = (1 + index % 20_000).toShort()
    }
}
