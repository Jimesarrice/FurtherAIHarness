package dev.aiharness.device.speech

import com.k2fsa.sherpa.onnx.SpeechSegment
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.speech.LocalStreamingPcmPipeline.FinishedResult
import dev.aiharness.device.speech.LocalStreamingPcmPipeline.InputLifecycle
import dev.aiharness.device.speech.ZipformerStreamingDecoder.FinishResult as DecoderFinish
import dev.aiharness.device.speech.LocalStreamingPcmPipeline.Result
import dev.aiharness.device.speech.LocalStreamingPcmPipeline.Result.Failure
import dev.aiharness.device.speech.SileroVadSegmenter.Boundary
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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalStreamingPcmPipelineTest {
    @Test fun samePcmInOrderWithBackpressureEarlyDraftsAndClippedTail() = runTest {
        val f = Fixture().apply {
            capturePcm = true
            tailSegments = listOf(500 to 100, 600 to 50)
        }
        val borrowed = ShortArray(270)
        val pcm = ShortArray(540) { (it - 250).toShort() }
        val draftEntered = CompletableDeferred<Unit>()
        val resumeDraft = CompletableDeferred<Unit>()
        val eofEntered = CompletableDeferred<Unit>()
        val allowEof = CompletableDeferred<Unit>()
        var pulls = 0
        val task = async {
            f.pipeline(StandardTestDispatcher(testScheduler)).run(16_000, 1, nextChunk = {
                when (++pulls) {
                    1, 2 -> {
                        f.calls += "pull $pulls"
                        pcm.copyInto(borrowed, startIndex = (pulls - 1) * borrowed.size, endIndex = pulls * borrowed.size)
                    }
                    3 -> {
                        f.calls += "eof"
                        // The host may reuse the backing array as soon as the next pull starts.
                        assertEquals(pcm.drop(270), borrowed.toList())
                        borrowed.fill(Short.MIN_VALUE)
                        eofEntered.complete(Unit)
                        allowEof.await()
                        null
                    }
                    else -> error("Unexpected pull")
                }
            }, onDraft = {
                assertEquals(SpeechInputRoute.LOCAL_STREAMING, it.route)
                f.recordDraft(it.text)
                if (f.drafts.size == 1) {
                    draftEntered.complete(Unit)
                    resumeDraft.await()
                }
            })
        }
        draftEntered.await()
        assertEquals(1, pulls)
        assertEquals(listOf("draft 1"), f.drafts)
        assertTrue(LocalInferenceGuard.meetingActive)
        resumeDraft.complete(Unit)
        eofEntered.await()
        assertEquals(listOf("draft 1", "draft 2"), f.drafts)
        assertFalse(task.isCompleted)
        assertTrue("flush" !in f.calls)

        allowEof.complete(Unit)
        assertEquals(Result.Completed(listOf(Boundary(500, 540))), task.await())
        assertEquals(pcm.map { it / 32768f }, f.decoded)
        assertEquals(f.decoded + List(2 * WINDOW_SAMPLES - pcm.size) { 0f }, f.detected)
        val dataFlow = listOf("pull 1", "decode accept", "draft 1", "pull 2", "decode accept", "vad accept",
            "draft 2", "eof", "vad accept", "flush")
        val dataFlowCalls = dataFlow.toSet()
        assertEquals(dataFlow, f.calls.filter { it in dataFlowCalls })
        assertEquals(listOf("decode ready", "vad ready", "unload", "open recognizer", "open stream", "open vad"),
            f.calls.drop(1).take(6))
        f.assertClosed()
    }

    @Test fun initialValidationAndBusyDoNotTouchStagesOrReleaseAnotherAdmission() = runTest {
        val f = Fixture()
        val worker = StandardTestDispatcher(testScheduler)
        val pipeline = f.pipeline(worker)
        assertEquals(Failure.INVALID_PCM_FORMAT, pipeline.run(48_000, 1, { error("Unexpected pull") }, {}))
        assertEquals(Failure.INVALID_PCM_FORMAT, pipeline.run(16_000, 2, { error("Unexpected pull") }, {}))
        assertEquals(Failure.EMPTY_PCM, f.runChunks(worker, emptyList()))
        assertEquals(Failure.EMPTY_CHUNK, f.runChunks(worker, listOf(ShortArray(0))))
        assertEquals(Failure.CHUNK_TOO_LONG, f.runChunks(worker, listOf(ShortArray(8_001))))
        LocalInferenceGuard.beginMeeting()
        try {
            assertEquals(Failure.LOCAL_INFERENCE_BUSY, f.runChunks(worker, listOf(ShortArray(1))))
            assertTrue(LocalInferenceGuard.meetingActive)
        } finally {
            LocalInferenceGuard.endMeeting()
        }
        LocalInferenceGuard.maintainModels {
            assertEquals(Failure.LOCAL_INFERENCE_BUSY, f.runChunks(worker, listOf(ShortArray(1))))
        }
        assertTrue(f.calls.isEmpty())
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun bothAssetsMustBeReadyBeforeUnloadOrNativeOpen() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val pcm = listOf(ShortArray(1))
        val decodeMissing = Fixture().apply { decoderReady = false }
        val vadMissing = Fixture().apply { vadReady = false }
        assertEquals(Failure.ASSETS_NOT_READY, decodeMissing.runChunks(worker, pcm))
        assertEquals(Failure.VAD_MODEL_NOT_READY, vadMissing.runChunks(worker, pcm))
        assertEquals(listOf("decode ready"), decodeMissing.calls)
        assertEquals(listOf("decode ready", "vad ready"), vadMissing.calls)
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun exactSampleLimitsAndOverflowKeepBothStagesBounded() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val exact = Fixture().apply { stepsPerChunk = 0 }
        val over = Fixture().apply { stepsPerChunk = 0 }
        val full = List(60) { ShortArray(8_000) }
        assertEquals(Result.Completed(emptyList()), exact.runChunks(worker, full))
        assertEquals(Failure.SESSION_TOO_LONG, over.runChunks(worker, full + ShortArray(1)))
        for (f in listOf(exact, over)) {
            assertEquals(60, f.calls.count { it == "decode accept" })
            assertEquals(480_000, f.decodedSamples)
            f.assertClosed()
        }
        val fullWindows = 480_000 / WINDOW_SAMPLES
        assertEquals(fullWindows + 1, exact.calls.count { it == "vad accept" })
        assertEquals(fullWindows, over.calls.count { it == "vad accept" })
        assertTrue("flush" !in over.calls)
    }

    @Test fun decodeAndVadLimitsDoNotPublishTheFailedChunksDraft() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val pcm = listOf(ShortArray(WINDOW_SAMPLES))
        val decodeLimit = Fixture().apply { stepsPerChunk = Int.MAX_VALUE }
        assertEquals(Failure.DECODE_LIMIT, decodeLimit.runChunks(worker, pcm))
        assertEquals(32, decodeLimit.calls.count { it == "decode" })
        assertTrue("vad accept" !in decodeLimit.calls)
        val vadLimit = Fixture().apply { frameSegments = List(129) { it to 1 } }
        assertEquals(Failure.SEGMENT_LIMIT, vadLimit.runChunks(worker, pcm))
        assertEquals(128, vadLimit.calls.count { it == "pop" })
        for (f in listOf(decodeLimit, vadLimit)) {
            assertTrue(f.drafts.isEmpty())
            assertTrue("flush" !in f.calls)
            f.assertClosed()
        }
    }

    @Test fun dependencyFailuresCloseBothStagesWithoutPublishingBufferedResults() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        for (stage in listOf("result", "vad accept", "pop", "close vad")) {
            val f = Fixture().apply {
                frameSegments = listOf(0 to 10)
                onCall = {
                    if (it == stage || it == "close stream") throw UnsatisfiedLinkError("private detail")
                }
            }
            assertEquals(Failure.PIPELINE_FAILED, f.runChunks(worker, listOf(ShortArray(WINDOW_SAMPLES))), stage)
            assertEquals(if (stage == "close vad") listOf("draft 1") else emptyList(), f.drafts, stage)
            f.assertClosed()
        }
    }

    @Test fun startupFailuresIdentifyStageAndLeaveMicrophoneClosed() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val failures = mapOf("open stream" to Failure.ZIPFORMER_INIT_FAILED, "open vad" to Failure.SILERO_INIT_FAILED)
        for ((stage, error) in failures) {
            for (linkageFailure in listOf(false, true)) {
                val f = Fixture().apply {
                    onCall = {
                        if (it == stage) {
                            if (linkageFailure) throw UnsatisfiedLinkError("private detail")
                            error("private detail")
                        }
                    }
                }
                val expected = if (linkageFailure) Failure.NATIVE_UNAVAILABLE else error
                assertEquals(FinishedResult.PipelineFailed(expected), f.runFinal(worker, listOf(ShortArray(1))))
                val cleanup = if (stage == "open vad") listOf("close stream", "close recognizer")
                    else listOf("close recognizer")
                assertEquals(cleanup, f.calls.drop(f.calls.indexOf(stage) + 1))
                assertTrue(f.drafts.isEmpty())
                assertFalse(LocalInferenceGuard.meetingActive)
            }
        }
    }

    @Test fun draftCallbackFailureStopsBeforeAnotherPullAndDiscardsBoundaries() = runTest {
        val f = Fixture().apply { frameSegments = listOf(0 to 10) }
        var pulls = 0
        val result = f.pipeline(StandardTestDispatcher(testScheduler)).run(16_000, 1, nextChunk = {
            assertEquals(1, ++pulls)
            ShortArray(WINDOW_SAMPLES)
        }, onDraft = { error("private host detail") })
        assertEquals(Failure.PIPELINE_FAILED, result)
        assertTrue("pop" in f.calls)
        assertTrue("flush" !in f.calls)
        f.assertClosed()
    }

    @Test fun cancelledNativeCallsDropLateDraftAndNeverReturnBoundaries() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        for (stage in listOf("result", "front", "flush", "close vad")) {
            val f = Fixture().apply { frameSegments = listOf(0 to 10) }
            val task = async {
                val job = currentCoroutineContext().job
                f.onCall = { if (it == stage) job.cancel() }
                f.runChunks(worker, listOf(ShortArray(WINDOW_SAMPLES)))
            }
            assertFailsWith<CancellationException> { task.await() }
            assertTrue(stage in f.calls)
            assertEquals(if (stage == "flush" || stage == "close vad") listOf("draft 1") else emptyList(), f.drafts, stage)
            f.assertClosed()
        }
    }

    @Test fun cancellationWhileWaitingForInputClosesBothWithoutFlushing() = runTest {
        val f = Fixture()
        val waitingForInput = CompletableDeferred<Unit>()
        val task = async {
            var pulls = 0
            f.pipeline(StandardTestDispatcher(testScheduler)).run(16_000, 1, nextChunk = {
                if (++pulls == 1) ShortArray(WINDOW_SAMPLES + 1) else {
                    waitingForInput.complete(Unit)
                    awaitCancellation()
                }
            }, onDraft = { f.recordDraft(it.text) })
        }
        waitingForInput.await()
        assertTrue(LocalInferenceGuard.meetingActive)
        task.cancel()
        assertFailsWith<CancellationException> { task.await() }
        assertTrue("flush" !in f.calls)
        f.assertClosed()
    }

    @Test fun cancelledUnloadCompletesUnderAdmissionBeforeEitherStageOpens() = runTest {
        val enteredUnload = CompletableDeferred<Unit>()
        val finishUnload = CompletableDeferred<Unit>()
        val f = Fixture().apply {
            onUnload = {
                enteredUnload.complete(Unit)
                finishUnload.await()
                assertTrue(LocalInferenceGuard.meetingActive)
            }
        }
        val task = async { f.runChunks(StandardTestDispatcher(testScheduler), listOf(ShortArray(1))) }
        enteredUnload.await()
        task.cancel()
        assertFalse(task.isCompleted)
        assertTrue(LocalInferenceGuard.meetingActive)
        finishUnload.complete(Unit)
        assertFailsWith<CancellationException> { task.await() }
        assertEquals(listOf("decode ready", "vad ready", "unload"), f.calls)
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun explicitFinalFollowsPartialTailEofReleaseAndNativeCleanup() = runTest {
        val f = Fixture().apply { capturePcm = true; tailSegments = listOf(510 to 5) }
        val chunks = listOf(ShortArray(WINDOW_SAMPLES) { 3 }, shortArrayOf(11, 12, 13))
        val result = f.runFinal(StandardTestDispatcher(testScheduler), chunks)
        f.calls += "returned"
        assertEquals("fresh final", (result as FinishedResult.Completed).text)
        assertFalse(result.toString().contains("fresh final"))
        assertEquals(listOf("draft 1", "draft 2"), f.drafts)
        assertEquals(chunks.flatMap { pcm -> pcm.map { it / 32768f } }, f.decoded)
        assertEquals(listOf("start", "decode accept", "vad accept", "draft 1", "decode accept", "draft 2", "eof",
            "release", "vad accept", "flush", "front", "pop", "finish", "finish decode", "finish decode",
            "finish result", "close vad", "close stream", "close recognizer", "returned"),
            f.calls.filterNot { it in setOf("decode ready", "vad ready", "unload", "open recognizer", "open stream",
                "open vad", "decode", "result", "finish ready") })
        f.calls.removeAt(f.calls.lastIndex)
        f.assertClosed()
    }

    @Test fun noSpeechNeverFinishesAndEmptyPcmReleasesWithoutFlushing() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val quiet = Fixture()
        assertEquals(null, (quiet.runFinal(worker, listOf(shortArrayOf(0))) as FinishedResult.Completed).text)
        assertEquals(listOf("draft 1"), quiet.drafts)
        assertTrue("flush" in quiet.calls)
        assertTrue("finish" !in quiet.calls)
        quiet.assertClosed()
        val empty = Fixture()
        assertEquals(FinishedResult.PipelineFailed(Failure.EMPTY_PCM), empty.runFinal(worker, emptyList()))
        assertEquals(listOf("start", "eof", "release", "close vad", "close stream", "close recognizer"), empty.calls.takeLast(6))
        empty.assertClosed()
    }

    @Test fun unusableNativeFinalNeverPromotesPreview() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        for (reason in DecoderFinish.Failure.entries) {
            val f = Fixture().apply {
                tailSegments = listOf(0 to 1)
                when (reason) {
                    DecoderFinish.Failure.EMPTY_TEXT -> finalText = " \t "
                    DecoderFinish.Failure.TEXT_TOO_LONG -> finalText = "x".repeat(ZipformerStreamingDecoder.MAX_FINAL_TEXT_LENGTH + 1)
                    DecoderFinish.Failure.DECODE_LIMIT -> finishSteps = ZipformerStreamingDecoder.MAX_FINISH_DECODE_STEPS + 1
                }
            }
            assertEquals(FinishedResult.FinalizationFailed(reason), f.runFinal(worker, listOf(shortArrayOf(1))))
            assertEquals(listOf("draft 1"), f.drafts)
            assertEquals(if (reason == DecoderFinish.Failure.DECODE_LIMIT) 0 else 1, f.calls.count { it == "finish result" })
            f.assertClosed()
        }
    }

    @Test fun finalIsSuppressedOnSourceReleaseVadNativeOrCleanupFailure() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val stages = listOf("eof", "release", "flush", "finish", "finish decode", "finish result", "close vad",
            "close stream", "close recognizer")
        stages.forEachIndexed { i, stage ->
            val f = Fixture().apply {
                tailSegments = listOf(0 to 1)
                onCall = { if (it == stage) throw UnsatisfiedLinkError("synthetic private detail") }
            }
            assertEquals(FinishedResult.PipelineFailed(Failure.PIPELINE_FAILED), f.runFinal(worker, listOf(shortArrayOf(1))), stage)
            assertEquals(listOf("draft 1"), f.drafts)
            assertTrue("release" in f.calls, stage)
            assertEquals(i >= 2, "flush" in f.calls, stage)
            assertEquals(i >= 3, "finish" in f.calls, stage)
            assertEquals(i >= 5, "finish result" in f.calls, stage)
            f.assertClosed()
        }
        val invalidVad = Fixture().apply { tailSegments = listOf(-1 to 1) }
        assertEquals(FinishedResult.PipelineFailed(Failure.VAD_FAILED), invalidVad.runFinal(worker, listOf(shortArrayOf(1))))
        assertTrue("finish" !in invalidVad.calls)
        invalidVad.assertClosed()
    }

    @Test fun cancellationDuringEofNativeCallsOrCleanupNeverReturnsFinal() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        for ((stage, forbidden) in listOf("release" to "flush", "finish" to "finish ready", "finish ready" to "finish decode",
            "finish decode" to "finish result", "finish result" to "returned", "close recognizer" to "returned")) {
            val f = Fixture().apply { tailSegments = listOf(0 to 1) }
            val task = async {
                val job = currentCoroutineContext().job
                f.onCall = { if (it == stage) job.cancel() }
                f.runFinal(worker, listOf(shortArrayOf(1)))
                f.calls += "returned"
            }
            assertFailsWith<CancellationException> { task.await() }
            assertTrue(stage in f.calls, stage)
            assertTrue(forbidden !in f.calls, stage)
            f.assertClosed()
        }
    }

    private class Fixture {
        val calls = mutableListOf<String>()
        val drafts = mutableListOf<String>()
        val decoded = mutableListOf<Float>()
        val detected = mutableListOf<Float>()
        private val segments = ArrayDeque<SpeechSegment>()
        private var decodeBuffer: FloatArray? = null
        private var vadBuffer: FloatArray? = null
        private var segmentBuffer: FloatArray? = null
        var capturePcm = false
        var decodedSamples = 0
            private set
        var decoderReady = true
        var vadReady = true
        var stepsPerChunk = 1
        var finishSteps = 2
        var finalText = "fresh final"
        private var finishingEnabled = false
        var frameSegments = emptyList<Pair<Int, Int>>()
        var tailSegments = emptyList<Pair<Int, Int>>()
        var onCall: (String) -> Unit = {}
        var onUnload: suspend () -> Unit = {}

        fun pipeline(worker: CoroutineDispatcher) = LocalStreamingPcmPipeline(
            ZipformerStreamingDecoder(
                { record("decode ready"); decoderReady },
                { record("open recognizer"); recognizer() },
                { throw AssertionError("Nested decoder unload") },
                worker,
            ),
            SileroVadSegmenter(
                { record("vad ready"); vadReady },
                { record("open vad"); detector() },
                { throw AssertionError("Nested VAD unload") },
                worker,
            ),
            { record("unload"); onUnload() },
            worker,
        )

        suspend fun runChunks(worker: CoroutineDispatcher, chunks: List<ShortArray>): Result {
            val iterator = chunks.iterator()
            return pipeline(worker).run(16_000, 1, { if (iterator.hasNext()) iterator.next() else null }) {
                recordDraft(it.text)
            }
        }

        suspend fun runFinal(worker: CoroutineDispatcher, chunks: List<ShortArray>): FinishedResult {
            val iterator = chunks.iterator()
            finishingEnabled = true
            return pipeline(worker).runWithFinalText(16_000, 1, nextChunk = {
                if (iterator.hasNext()) iterator.next() else { record("eof"); null }
            }, onDraft = { recordDraft(it.text) }, inputLifecycle = InputLifecycle(
                { record("start") }, { record("release") },
            ))
        }

        fun recordDraft(text: String) {
            record(text)
            drafts += text
        }

        fun assertClosed() {
            assertEquals(listOf("close vad", "close stream", "close recognizer"), calls.takeLast(3))
            for (call in listOf("unload", "open vad", "open stream", "open recognizer", "close vad", "close stream", "close recognizer")) {
                assertEquals(1, calls.count { it == call }, call)
            }
            assertTrue(decodeBuffer?.all { it == 0f } != false)
            assertTrue(vadBuffer?.all { it == 0f } != false)
            assertTrue(segmentBuffer?.all { it == 0f } != false)
            assertFalse(LocalInferenceGuard.meetingActive)
        }

        private fun record(call: String) {
            assertTrue(LocalInferenceGuard.meetingActive, call)
            calls += call
            onCall(call)
        }

        private fun recognizer() = object : ZipformerStreamingDecoder.Recognizer {
            override fun createStream(): ZipformerStreamingDecoder.Stream {
                record("open stream")
                return object : ZipformerStreamingDecoder.Stream {
                    private var remaining = 0
                    private var chunkNumber = 0
                    private var finished = false

                    override fun acceptWaveform(samples: FloatArray) {
                        decodeBuffer = samples
                        record("decode accept")
                        decodedSamples += samples.size
                        if (capturePcm) decoded.addAll(samples.toList())
                        remaining = stepsPerChunk
                        chunkNumber++
                    }

                    override fun inputFinished() {
                        assertTrue(finishingEnabled, "Boundary-only run must not finish")
                        assertFalse(finished)
                        record("finish")
                        finished = true
                        remaining = finishSteps
                    }
                    override fun isReady(): Boolean = (remaining > 0).also { if (finished) record("finish ready") }
                    override fun decode() { record(if (finished) "finish decode" else "decode"); remaining-- }
                    override fun result(): String {
                        record(if (finished) "finish result" else "result")
                        return if (finished) finalText else "draft $chunkNumber"
                    }
                    override fun close() = record("close stream")
                }
            }
            override fun close() = record("close recognizer")
        }

        private fun detector() = object : SileroVadSegmenter.Detector {
            override fun acceptWaveform(samples: FloatArray) {
                vadBuffer = samples
                record("vad accept")
                if (capturePcm) detected.addAll(samples.toList())
                enqueue(frameSegments)
            }

            override fun isEmpty(): Boolean = segments.isEmpty()
            override fun front(): SpeechSegment {
                record("front")
                return segments.first().also { segmentBuffer = it.samples }
            }

            override fun pop() { record("pop"); segments.removeFirst() }
            override fun flush() { record("flush"); enqueue(tailSegments) }
            override fun close() = record("close vad")

            private fun enqueue(offsets: List<Pair<Int, Int>>) {
                for ((start, length) in offsets) segments += SpeechSegment(start, FloatArray(length) { 1f })
            }
        }
    }
}
