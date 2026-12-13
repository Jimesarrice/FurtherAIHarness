package dev.aiharness.device.speech

import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.FailureReason
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Reading
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class Qwen3AsrShortDecoderTest {
    @Test fun rejectsWrongFormatEmptyAndOversizedBeforeCheckingAssets() = runTest {
        val f = Fixture()
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        val sample = shortArrayOf(1)
        assertEquals(Result.Failure(FailureReason.INVALID_PCM_FORMAT), decoder.decode(sample, 48_000, 1))
        assertEquals(Result.Failure(FailureReason.INVALID_PCM_FORMAT), decoder.decode(sample, 16_000, 2))
        assertEquals(Result.Failure(FailureReason.EMPTY_PCM), decoder.decode(ShortArray(0), 16_000, 1))
        assertEquals(Result.Failure(FailureReason.PCM_TOO_LONG), decoder.decode(ShortArray(160_001), 16_000, 1))
        assertTrue(f.calls.isEmpty())
    }

    @Test fun missingAssetsDoNotLoadOrUnloadAnything() = runTest {
        val f = Fixture().apply { ready = false }
        val result = f.decoder(StandardTestDispatcher(testScheduler)).decode(shortArrayOf(1), 16_000, 1)
        assertEquals(Result.Failure(FailureReason.ASSETS_NOT_READY), result)
        assertEquals(listOf("ready"), f.calls)
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun acceptsExactLimitNormalizesSignedPcmAndReturnsOnlyLocalQwen() = runTest {
        val f = Fixture()
        val pcm = ShortArray(160_000).apply { this[0] = Short.MIN_VALUE; this[1] = Short.MAX_VALUE; this[lastIndex] = -1 }
        val original = pcm.copyOf()
        val result = assertIs<Result.Success>(f.decoder(StandardTestDispatcher(testScheduler)).decode(pcm, 16_000, 1))
        assertEquals("合成短句", result.text)
        assertEquals(SpeechInputRoute.LOCAL_QWEN, result.route)
        assertFalse(result.toString().contains(result.text))
        assertContentEquals(original, pcm)
        val accepted = checkNotNull(f.acceptedSamples)
        assertEquals(160_000, accepted.size)
        assertEquals(-1f, accepted[0])
        assertEquals(32767f / 32768f, accepted[1])
        assertEquals(0f, accepted[2])
        assertEquals(-1f / 32768f, accepted.last())
        assertTrue(checkNotNull(f.samples).all { it == 0f })
        assertEquals(listOf("ready", "unload", "open", "stream", "accept", "decode", "result", "close stream", "close recognizer"), f.calls)
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun productionWorkerDispatcherKeepsNativeStagesAndCleanupOffCallingThread() = runTest {
        val callerThread = Thread.currentThread()
        val f = Fixture().apply { onCall = { assertNotSame(callerThread, Thread.currentThread(), it) } }
        assertIs<Result.Success>(f.decoder().decode(shortArrayOf(1), 16_000, 1))
        assertEquals(listOf("close stream", "close recognizer"), f.calls.takeLast(2))
    }

    @Test fun emptyTextIsFailureWithNoTranscript() = runTest {
        val f = Fixture().apply { reading = Reading(" \n\t ", 0) }
        val result = f.decoder(StandardTestDispatcher(testScheduler)).decode(shortArrayOf(1), 16_000, 1)
        assertEquals(Result.Failure(FailureReason.EMPTY_RESULT), result)
        assertEquals(listOf("close stream", "close recognizer"), f.calls.takeLast(2))
    }

    @Test fun repetitiveTextOrTokenLimitFailsWithoutRetryOrPlaceholder() = runTest {
        for (reading in listOf(Reading("循环".repeat(20), 20), Reading("达到生成上限", 255))) {
            val f = Fixture().apply { this.reading = reading }
            val result = f.decoder(StandardTestDispatcher(testScheduler)).decode(shortArrayOf(1), 16_000, 1)
            assertEquals(Result.Failure(FailureReason.REPETITIVE_RESULT), result)
            assertEquals(1, f.calls.count { it == "decode" })
            assertEquals(listOf("close stream", "close recognizer"), f.calls.takeLast(2))
        }
    }

    @Test fun loadExceptionDoesNotLeakDetailsOrKeepAdmission() = runTest {
        val f = Fixture().apply { onCall = { if (it == "open") throw UnsatisfiedLinkError("private /model path") } }
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        assertEquals(Result.Failure(FailureReason.DECODE_FAILED), decoder.decode(shortArrayOf(1), 16_000, 1))
        assertEquals(listOf("ready", "unload", "open"), f.calls)
        f.onCall = {}
        assertIs<Result.Success>(decoder.decode(shortArrayOf(1), 16_000, 1))
    }

    @Test fun securityExceptionIsReportedSeparatelyFromDecodeFailure() = runTest {
        val f = Fixture().apply { onCall = { if (it == "open") throw SecurityException("private model path") } }
        val result = f.decoder(StandardTestDispatcher(testScheduler)).decode(shortArrayOf(1), 16_000, 1)
        assertEquals(Result.Failure(FailureReason.AUDIO_NOT_AUTHORIZED), result)
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun streamCreationFailureClosesRecognizer() = runTest {
        val f = Fixture().apply { onCall = { if (it == "stream") error("private native detail") } }
        val result = f.decoder(StandardTestDispatcher(testScheduler)).decode(shortArrayOf(1), 16_000, 1)
        assertEquals(Result.Failure(FailureReason.DECODE_FAILED), result)
        assertEquals(listOf("stream", "close recognizer"), f.calls.takeLast(2))
    }

    @Test fun decodeFailureAndFailingStreamCleanupStillCloseRecognizer() = runTest {
        val f = Fixture().apply {
            onCall = { if (it == "decode" || it == "close stream") error("private native detail") }
        }
        val result = f.decoder(StandardTestDispatcher(testScheduler)).decode(shortArrayOf(1), 16_000, 1)
        assertEquals(Result.Failure(FailureReason.DECODE_FAILED), result)
        assertEquals(listOf("decode", "close stream", "close recognizer"), f.calls.takeLast(3))
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun cancellationBeforeWorkerRunsDoesNotTouchAssets() = runTest {
        val f = Fixture()
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        val task = async(start = CoroutineStart.UNDISPATCHED) { decoder.decode(shortArrayOf(1), 16_000, 1) }
        task.cancel()
        assertFailsWith<CancellationException> { task.await() }
        assertTrue(f.calls.isEmpty())
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun cancellationDuringOpenStillClosesReturnedRecognizer() = runTest {
        val f = Fixture()
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        val task = async {
            val job = currentCoroutineContext().job
            f.onCall = { if (it == "open") job.cancel() }
            decoder.decode(shortArrayOf(1), 16_000, 1)
            error("Cancelled decode returned")
        }
        assertFailsWith<CancellationException> { task.await() }
        assertEquals(listOf("open", "close recognizer"), f.calls.takeLast(2))
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun cancellationDuringNativeDecodeDiscardsLateResultAndClosesBothHandles() = runTest {
        val f = Fixture()
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        var returned = false
        val task = async {
            val job = currentCoroutineContext().job
            f.onCall = { if (it == "decode") job.cancel() }
            decoder.decode(shortArrayOf(1), 16_000, 1)
            returned = true
        }
        assertFailsWith<CancellationException> { task.await() }
        assertEquals(listOf("decode", "close stream", "close recognizer"), f.calls.takeLast(3))
        assertFalse(returned)
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun cancellationWhenNativeResultReturnsDoesNotDeliverIt() = runTest {
        val f = Fixture()
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        var returned = false
        val task = async {
            val job = currentCoroutineContext().job
            f.onCall = { if (it == "result") job.cancel() }
            decoder.decode(shortArrayOf(1), 16_000, 1)
            returned = true
        }
        assertFailsWith<CancellationException> { task.await() }
        assertEquals(listOf("result", "close stream", "close recognizer"), f.calls.takeLast(3))
        assertFalse(returned)
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun backendCancellationIsRethrownAfterBothHandlesAreClosed() = runTest {
        val cancelled = CancellationException("synthetic cancellation")
        val f = Fixture().apply { onCall = { if (it == "result") throw cancelled } }
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        val thrown = assertFailsWith<CancellationException> { decoder.decode(shortArrayOf(1), 16_000, 1) }
        assertEquals(cancelled.message, thrown.message)
        assertEquals(listOf("result", "close stream", "close recognizer"), f.calls.takeLast(3))
        assertFalse(LocalInferenceGuard.meetingActive)
    }

    @Test fun busyGuardDoesNotLoadOrReleaseAnExistingMeetingReservation() = runTest {
        val f = Fixture()
        val decoder = f.decoder(StandardTestDispatcher(testScheduler))
        val busy = Result.Failure(FailureReason.LOCAL_INFERENCE_BUSY)
        LocalInferenceGuard.beginMeeting()
        try {
            assertEquals(busy, decoder.decode(shortArrayOf(1), 16_000, 1))
            assertTrue(LocalInferenceGuard.meetingActive)
        } finally {
            LocalInferenceGuard.endMeeting()
        }
        LocalInferenceGuard.maintainModels { assertEquals(busy, decoder.decode(shortArrayOf(1), 16_000, 1)) }
        LocalInferenceGuard.configure(16)
        LocalInferenceGuard.acquireLocal()
        try {
            assertEquals(busy, decoder.decode(shortArrayOf(1), 16_000, 1))
            assertEquals(null, LocalInferenceGuard.confirmation.value)
        } finally {
            LocalInferenceGuard.releaseLocal()
            LocalInferenceGuard.configure(0)
        }
        assertTrue(f.calls.isEmpty())
    }

    private class Fixture {
        val calls = mutableListOf<String>()
        var ready = true
        var reading = Reading("  合成短句  ", 4)
        var samples: FloatArray? = null
        var acceptedSamples: FloatArray? = null
        var onCall: (String) -> Unit = {}

        fun decoder(worker: CoroutineDispatcher? = null): Qwen3AsrShortDecoder {
            val readyCheck = { record("ready"); ready }
            val open = { record("open"); fakeRecognizer() }
            val unload: suspend () -> Unit = { record("unload") }
            return if (worker == null) Qwen3AsrShortDecoder(readyCheck, open, unload)
            else Qwen3AsrShortDecoder(readyCheck, open, unload, worker)
        }

        private fun record(name: String) {
            assertTrue(LocalInferenceGuard.meetingActive, name)
            calls += name
            onCall(name)
        }

        private fun fakeRecognizer() = object : Qwen3AsrShortDecoder.Recognizer {
            override fun createStream(): Qwen3AsrShortDecoder.Stream {
                record("stream")
                return object : Qwen3AsrShortDecoder.Stream {
                    override fun acceptWaveform(samples: FloatArray) {
                        record("accept")
                        this@Fixture.samples = samples
                        acceptedSamples = samples.copyOf()
                    }
                    override fun decode() = record("decode")
                    override fun result() = reading.also { record("result") }
                    override fun close() = record("close stream")
                }
            }
            override fun close() = record("close recognizer")
        }
    }
}
