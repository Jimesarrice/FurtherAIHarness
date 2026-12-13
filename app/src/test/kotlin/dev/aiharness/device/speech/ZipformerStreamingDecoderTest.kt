package dev.aiharness.device.speech

import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Draft
import dev.aiharness.device.speech.ZipformerStreamingDecoder.FinishResult
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Companion.MAX_FINAL_TEXT_LENGTH
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Companion.MAX_FINISH_DECODE_STEPS
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Outcome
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

class ZipformerStreamingDecoderTest {
    @Test fun chunksShareOneStreamAndDraftsReplaceTheWholePreviousText() = runTest {
        val f = Fixture().apply {
            hypotheses.addAll(listOf("  synthetic one ", "synthetic two", "synthetic two", "  "))
            stepsPerChunk = 2
        }
        val chunks = listOf(shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE), shortArrayOf(-1, 0), shortArrayOf(1), shortArrayOf(2))
        val outcome = f.decoder(StandardTestDispatcher(testScheduler)).decodeChunks(chunks, f.drafts::add)
        assertEquals(Outcome.INPUT_EXHAUSTED, outcome)
        assertEquals(listOf("synthetic one", "synthetic two", ""), f.drafts.map { it.text })
        assertTrue(f.drafts.all { it.route == SpeechInputRoute.LOCAL_STREAMING })
        assertFalse(f.drafts.first().toString().contains("synthetic one"))
        assertEquals(listOf(2, 4, 5, 6), f.samplesAtResult)
        assertEquals(listOf(-1f, 32767f / 32768f, -1f / 32768f, 0f, 1f / 32768f, 2f / 32768f), f.samples)
        assertContentEquals(shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE), chunks.first())
        assertEquals(1, f.calls.count { it == "open" })
        assertEquals(1, f.calls.count { it == "stream" })
        assertEquals(8, f.calls.count { it == "decode" })
        f.assertClosed()
    }

    @Test fun noReadyFramesOrBlankInitialHypothesisDoesNotPublishOrFinalize() = runTest {
        val f = Fixture().apply { stepsPerChunk = 0 }
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        val outcome = decoder.decode(16_000, 1, nextChunk = {
            when (f.calls.count { it == "accept" }) {
                0 -> ShortArray(1)
                1 -> ShortArray(1).also { f.stepsPerChunk = 1 }
                else -> null
            }
        }, onDraft = { error("Unexpected draft") })
        assertEquals(Outcome.INPUT_EXHAUSTED, outcome)
        assertEquals(listOf(2), f.samplesAtResult)
        f.assertClosed()
    }

    @Test fun rejectsBadFormatBeforePullAndInvalidFirstChunkBeforeAdmission() = runTest {
        val f = Fixture()
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        for ((rate, channels) in listOf(48_000 to 1, 16_000 to 2)) {
            assertEquals(Outcome.INVALID_PCM_FORMAT, decoder.decode(rate, channels, { error("Unexpected pull") }, {}))
        }
        assertEquals(Outcome.EMPTY_PCM, decoder.decodeChunks(emptyList()))
        assertEquals(Outcome.EMPTY_CHUNK, decoder.decodeChunks(listOf(ShortArray(0))))
        assertEquals(Outcome.CHUNK_TOO_LONG, decoder.decodeChunks(listOf(ShortArray(8_001))))
        assertTrue(f.calls.isEmpty())
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun acceptsExactChunkAndSessionLimitsAndRejectsExcessBeforeNativeFeed() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val full = List(60) { ShortArray(8_000) }
        val exact = Fixture().apply { stepsPerChunk = 0 }
        val exceeded = Fixture().apply { stepsPerChunk = 0 }
        assertEquals(Outcome.INPUT_EXHAUSTED, exact.decoder(worker).decodeChunks(full))
        assertEquals(Outcome.SESSION_TOO_LONG, exceeded.decoder(worker).decodeChunks(full + ShortArray(1)))
        for (f in listOf(exact, exceeded)) {
            assertEquals(480_000, f.totalSamples)
            assertEquals(60, f.calls.count { it == "accept" })
            f.assertClosed()
        }
    }

    @Test fun invalidLaterChunkStopsWithoutConsumingOrPublishingIt() = runTest {
        for ((size, expected) in listOf(0 to Outcome.EMPTY_CHUNK, 8_001 to Outcome.CHUNK_TOO_LONG)) {
            val f = Fixture().apply { hypotheses += "prior draft" }
            val outcome = f.decoder(StandardTestDispatcher(testScheduler))
                .decodeChunks(listOf(ShortArray(1), ShortArray(size)), f.drafts::add)
            assertEquals(expected, outcome)
            assertEquals(1, f.totalSamples)
            assertEquals(listOf("prior draft"), f.drafts.map { it.text })
            f.assertClosed()
        }
    }

    @Test fun missingAssetsNeverUnloadsOrOpensAndBusyDoesNotTouchAssets() = runTest {
        val f = Fixture().apply { ready = false }
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        val pcm = listOf(ShortArray(1))
        assertEquals(Outcome.ASSETS_NOT_READY, decoder.decodeChunks(pcm))
        assertEquals(listOf("ready"), f.calls)
        assertFalse(LocalInferenceGuard.meetingActive)
        LocalInferenceGuard.beginMeeting()
        try {
            assertEquals(Outcome.LOCAL_INFERENCE_BUSY, decoder.decodeChunks(pcm))
            assertTrue(LocalInferenceGuard.meetingActive)
        } finally {
            LocalInferenceGuard.endMeeting()
        }
        LocalInferenceGuard.maintainModels { assertEquals(Outcome.LOCAL_INFERENCE_BUSY, decoder.decodeChunks(pcm)) }
        assertEquals(listOf("ready"), f.calls)
    }

    @Test fun endlesslyReadyBackendIsBoundedAndNeverReturnsStaleText() = runTest {
        val f = Fixture().apply { stepsPerChunk = Int.MAX_VALUE }
        assertEquals(Outcome.DECODE_LIMIT, f.decoder(StandardTestDispatcher(testScheduler)).decodeChunks(listOf(ShortArray(1))))
        assertEquals(32, f.calls.count { it == "decode" })
        assertTrue("result" !in f.calls)
        f.assertClosed()
    }

    @Test fun loadAndStreamCreationFailuresAreSanitizedAndReleaseAdmission() = runTest {
        for (stage in listOf("open", "stream")) {
            val f = Fixture().apply { onCall = { if (it == stage) throw UnsatisfiedLinkError("private model path") } }
            assertEquals(Outcome.DECODE_FAILED, f.decoder(StandardTestDispatcher(testScheduler)).decodeChunks(listOf(ShortArray(1))))
            assertEquals(listOf("ready", "unload", "open") + if (stage == "stream") listOf("stream", "close recognizer") else emptyList(), f.calls)
            assertFalse(LocalInferenceGuard.meetingActive)
        }
    }

    @Test fun backendAndCleanupFailureStillCloseBothHandlesWithoutText() = runTest {
        val f = Fixture().apply { onCall = { if (it == "result" || it == "close stream") error("private text or path") } }
        assertEquals(Outcome.DECODE_FAILED, f.decoder(StandardTestDispatcher(testScheduler)).decodeChunks(listOf(ShortArray(1))))
        f.assertClosed()
    }

    @Test fun workerAndAdmissionCoverNativeStagesThroughCleanup() = runTest {
        val caller = Thread.currentThread()
        val f = Fixture().apply { onCall = { assertNotSame(caller, Thread.currentThread(), it) } }
        val outcome = f.decoder().decodeChunks(listOf(ShortArray(1)))
        assertEquals(Outcome.INPUT_EXHAUSTED, outcome)
        assertEquals(listOf("ready", "unload", "open", "stream", "accept"), f.calls.take(5))
        f.assertClosed()
    }

    @Test fun cancellationDuringNativeLoadClosesLateRecognizerWithoutCreatingStream() = runTest {
        val f = Fixture()
        val task = async {
            val job = currentCoroutineContext().job
            f.onCall = { if (it == "open") job.cancel() }
            f.decoder(StandardTestDispatcher(testScheduler)).decodeChunks(listOf(ShortArray(1)))
        }
        assertFailsWith<CancellationException> { task.await() }
        assertEquals(listOf("open", "close recognizer"), f.calls.takeLast(2))
        assertTrue("stream" !in f.calls)
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun cancellationDuringDecodeOrResultDropsLateDraftAndClosesBothHandles() = runTest {
        for (stage in listOf("decode", "result")) {
            val f = Fixture().apply { hypotheses += "late draft" }
            val task = async {
                val job = currentCoroutineContext().job
                f.onCall = { if (it == stage) job.cancel() }
                f.decoder(StandardTestDispatcher(testScheduler)).decodeChunks(listOf(ShortArray(1)), f.drafts::add)
            }
            assertFailsWith<CancellationException> { task.await() }
            assertTrue(f.drafts.isEmpty())
            assertEquals(stage, f.calls[f.calls.size - 3])
            f.assertClosed()
        }
    }

    @Test fun noPrefetchPastSuspendedDraftAndCancellationWhileWaitingForPcmClosesSession() = runTest {
        val f = Fixture().apply { hypotheses += "first draft" }
        val inDraft = CompletableDeferred<Unit>()
        val doneWithDraft = CompletableDeferred<Unit>()
        val waitingForPcm = CompletableDeferred<Unit>()
        var pulls = 0
        val task = async {
            f.decoder(StandardTestDispatcher(testScheduler)).decode(16_000, 1, nextChunk = {
                if (++pulls == 1) ShortArray(1) else {
                    waitingForPcm.complete(Unit)
                    awaitCancellation()
                }
            }, onDraft = {
                inDraft.complete(Unit)
                doneWithDraft.await()
            })
        }
        inDraft.await()
        assertEquals(1, pulls)
        doneWithDraft.complete(Unit)
        waitingForPcm.await()
        assertTrue(LocalInferenceGuard.meetingActive)
        task.cancel()
        assertFailsWith<CancellationException> { task.await() }
        f.assertClosed()
    }

    @Test fun explicitFinishDrainsThenReadsFreshTextOnceAndClosesInput() = runTest {
        val f = Fixture().apply {
            hypotheses.addAll(listOf("preview", "  fresh text  "))
            finishSteps = MAX_FINISH_DECODE_STEPS
        }
        f.withSession { session ->
            assertEquals(null, session.accept(shortArrayOf(1)) { f.drafts += it })
            val end = f.calls.size
            val final = session.finish() as FinishResult.Text
            assertEquals("fresh text", final.text)
            assertFalse(final.toString().contains(final.text))
            assertEquals(listOf("finish") + List(MAX_FINISH_DECODE_STEPS) { listOf("is ready", "decode") }.flatten() +
                listOf("is ready", "result"), f.calls.drop(end))
            assertFailsWith<IllegalStateException> { session.finish() }
            assertFailsWith<IllegalStateException> { session.accept(shortArrayOf(2)) { error("Unexpected draft") } }
        }
        assertEquals(listOf("preview"), f.drafts.map { it.text })
        assertEquals(1, f.calls.count { it == "finish" })
        assertEquals(1, f.totalSamples)
        f.assertClosed()
    }

    @Test fun boundedFinishDoesNotReadResultOrPermitRetryWhileStillReady() = runTest {
        val f = Fixture().apply { stepsPerChunk = 0; finishSteps = MAX_FINISH_DECODE_STEPS + 1 }
        f.withSession { session ->
            assertEquals(null, session.accept(shortArrayOf(1)) { error("Unexpected draft") })
            assertEquals(FinishResult.Failure.DECODE_LIMIT, session.finish())
            assertFailsWith<IllegalStateException> { session.finish() }
        }
        assertEquals(MAX_FINISH_DECODE_STEPS, f.calls.count { it == "decode" })
        assertTrue("result" !in f.calls)
        assertEquals(1, f.calls.count { it == "finish" })
        f.assertClosed()
    }

    @Test fun finishReadsEvenWithNoReadyFramesAndValidatesRawTextSize() = runTest {
        val exact = "x".repeat(MAX_FINAL_TEXT_LENGTH)
        for ((text, expected) in listOf(exact to null, " \t " to FinishResult.Failure.EMPTY_TEXT,
            "$exact " to FinishResult.Failure.TEXT_TOO_LONG)) {
            val f = Fixture().apply { stepsPerChunk = 0; finishSteps = 0; hypotheses += text }
            f.withSession { session ->
                assertEquals(null, session.accept(shortArrayOf(1)) { error("Unexpected draft") })
                val end = f.calls.size
                val result = session.finish()
                if (expected == null) assertEquals(exact, (result as FinishResult.Text).text)
                else assertEquals(expected, result)
                assertEquals(listOf("finish", "is ready", "result"), f.calls.drop(end))
            }
            f.assertClosed()
        }
    }

    private suspend fun ZipformerStreamingDecoder.decodeChunks(
        chunks: List<ShortArray>,
        onDraft: (Draft) -> Unit = { throw AssertionError("Unexpected draft") },
    ): Outcome {
        val iterator = chunks.iterator()
        return decode(16_000, 1, { if (iterator.hasNext()) iterator.next() else null }, { onDraft(it) })
    }

    private class Fixture {
        val calls = mutableListOf<String>()
        val hypotheses = ArrayDeque<String>()
        val drafts = mutableListOf<Draft>()
        val samples = mutableListOf<Float>()
        val samplesAtResult = mutableListOf<Int>()
        var totalSamples = 0
        var ready = true
        var stepsPerChunk = 1
        var finishSteps: Int? = null
        var onCall: (String) -> Unit = {}

        suspend fun withSession(block: suspend (ZipformerStreamingDecoder.Session) -> Unit) {
            LocalInferenceGuard.beginMeeting()
            try { decoder().withSession(block) } finally { LocalInferenceGuard.endMeeting() }
        }

        fun decoder(worker: CoroutineDispatcher? = null): ZipformerStreamingDecoder {
            val assets = { record("ready"); ready }
            val open = { record("open"); recognizer() }
            val unload: suspend () -> Unit = { record("unload") }
            return if (worker == null) ZipformerStreamingDecoder(assets, open, unload)
            else ZipformerStreamingDecoder(assets, open, unload, worker)
        }

        fun assertClosed() {
            assertEquals(listOf("close stream", "close recognizer"), calls.takeLast(2))
            assertEquals(1, calls.count { it == "close stream" })
            assertEquals(1, calls.count { it == "close recognizer" })
            assertFalse(LocalInferenceGuard.meetingActive)
        }

        private fun record(call: String) {
            assertTrue(LocalInferenceGuard.meetingActive, call)
            calls += call
            onCall(call)
        }

        private fun recognizer() = object : ZipformerStreamingDecoder.Recognizer {
            override fun createStream(): ZipformerStreamingDecoder.Stream {
                record("stream")
                return object : ZipformerStreamingDecoder.Stream {
                    private var remaining = 0
                    override fun acceptWaveform(samples: FloatArray) {
                        record("accept")
                        totalSamples += samples.size
                        if (samples.size < 8) this@Fixture.samples.addAll(samples.toList())
                        remaining = stepsPerChunk
                    }
                    override fun inputFinished() {
                        remaining = finishSteps ?: throw AssertionError("Draft-only decode must not finish")
                        record("finish")
                    }
                    override fun isReady(): Boolean = (remaining > 0).also { record("is ready") }
                    override fun decode() { record("decode"); remaining-- }
                    override fun result(): String {
                        record("result")
                        samplesAtResult += totalSamples
                        return hypotheses.removeFirstOrNull().orEmpty()
                    }
                    override fun close() = record("close stream")
                }
            }
            override fun close() = record("close recognizer")
        }
    }
}
