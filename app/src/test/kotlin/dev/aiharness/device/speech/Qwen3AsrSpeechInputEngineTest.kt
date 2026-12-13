package dev.aiharness.device.speech

import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Qwen3AsrSpeechInputEngineTest {
    @Test fun lazySingleCollectionAndEarlyStopOrCancelDoNotTouchPlatform() = runTest {
        val f = Fixture(testScheduler)
        val stopped = f.engine.start()
        val cancelled = f.engine.start()
        val overriddenStop = f.engine.start()
        assertTrue(f.calls.isEmpty())
        stopped.stop()
        stopped.stop()
        assertEquals(listOf(SpeechInputEvent.Completed), stopped.events.toList())
        assertFailsWith<IllegalStateException> { stopped.events.toList() }
        cancelled.cancel()
        cancelled.cancel()
        cancelled.stop()
        assertTrue(cancelled.events.toList().isEmpty())
        overriddenStop.stop()
        overriddenStop.cancel()
        assertTrue(overriddenStop.events.toList().isEmpty())
        assertTrue(f.calls.isEmpty())
    }

    @Test fun permissionAssetsAndMeetingReservationRejectWithoutOpeningRecorder() = runTest {
        val f = Fixture(testScheduler)
        f.permitted = false
        assertEquals(failure("record_audio_permission_missing"), f.engine.start().events.toList())
        assertEquals(listOf("permission"), f.calls)
        f.calls.clear()
        f.permitted = true
        f.assetsReady = false
        assertEquals(failure("asr_assets_not_ready"), f.engine.start().events.toList())
        assertEquals(listOf("permission", "assets"), f.calls)
        f.calls.clear()
        f.assetsReady = true
        assertTrue(f.microphone.tryLock())
        try {
            assertEquals(failure("microphone_busy"), f.engine.start().events.toList())
            assertEquals(listOf("permission", "assets"), f.calls)
        } finally {
            f.microphone.unlock()
        }
    }

    @Test fun stopFinalizesOnlyCapturedPcmAfterCloseAndUnlock() = runTest {
        val f = Fixture(testScheduler)
        f.readCount = { _, _ -> 3 }
        val capture = f.engine.start()
        val results = async(start = CoroutineStart.UNDISPATCHED) { capture.events.toList() }
        assertTrue(f.calls.isEmpty()) // Work first dispatches to the worker.
        runCurrent()
        assertFailsWith<IllegalStateException> { capture.events.toList() }
        assertEquals(listOf(1024), f.requests)
        assertTrue(f.microphone.isLocked)
        capture.stop()
        capture.stop()
        assertEquals(success, results.await())
        assertEquals(listOf("permission", "assets", "reserve", "open", "start", "close", "unlock", "decode"), f.calls)
        assertEquals(listOf(1.toShort(), 2.toShort(), 3.toShort()), f.decoded)
        assertTrue(f.captureBuffer.all { it == 0.toShort() })
        assertTrue(f.decoderBuffer.all { it == 0.toShort() })
    }

    @Test fun normalStopWithoutSamplesFailsInsteadOfInventingTranscript() = runTest {
        val f = Fixture(testScheduler)
        val capture = f.engine.start()
        val results = async { capture.events.toList() }
        runCurrent()
        capture.stop()
        assertEquals(failure("empty_pcm"), results.await())
        assertEquals(listOf("close", "unlock"), f.calls.takeLast(2))
        assertFalse("decode" in f.calls)
    }

    @Test fun hardSampleLimitClampsLastReadAndFinalizesWithoutExplicitStop() = runTest {
        val f = Fixture(testScheduler)
        f.readCount = { _, count -> count }
        assertEquals(success, f.engine.start().events.toList())
        assertEquals(160_000, f.requests.sum())
        assertEquals(256, f.requests.last())
        assertEquals(160_000, f.decoded.size)
        assertEquals((160_000).toShort(), f.decoded.last())
        assertEquals(listOf("close", "unlock", "decode"), f.calls.takeLast(3))
        assertTrue(f.captureBuffer === f.decoderBuffer)
        assertTrue(f.captureBuffer.all { it == 0.toShort() })
    }

    @Test fun captureTimeoutDiscardingPartialPcmIsDistinctFromNormalStop() = runTest {
        val f = Fixture(testScheduler)
        f.readCount = { offset, _ -> if (offset == 0) 3 else 0 }
        val results = async { f.engine.start().events.toList() }
        runCurrent()
        assertEquals(1, f.requests.size) // A zero/short read is paced, not a busy loop.
        advanceTimeBy(11_999)
        assertFalse(results.isCompleted)
        assertTrue(f.microphone.isLocked)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(results.isCompleted)
        assertEquals(failure("capture_timeout"), results.await())
        assertEquals(listOf("close", "unlock"), f.calls.takeLast(2))
        assertFalse("decode" in f.calls)
        assertTrue(f.captureBuffer.all { it == 0.toShort() })
    }

    @Test fun elapsedDeadlineWinsEvenIfReadReturnsSamples() = runTest {
        val f = Fixture(testScheduler)
        f.readCount = { _, _ ->
            f.elapsedOffset = 12_000
            3
        }
        assertEquals(failure("capture_timeout"), f.engine.start().events.toList())
        assertEquals(listOf("close", "unlock"), f.calls.takeLast(2))
        assertFalse("decode" in f.calls)
    }

    @Test fun openStartReadAndCloseFailuresReleaseReservationAndDoNotExposeExceptionText() = runTest {
        for ((stage, code) in listOf(
            "open" to "record_audio_permission_denied",
            "start" to "capture_failed",
            "read" to "capture_failed",
            "negative read" to "capture_failed",
            "oversize read" to "capture_failed",
            "close" to "capture_failed",
        )) {
            val f = Fixture(testScheduler)
            when (stage) {
                "open" -> f.openError = SecurityException("合成异常详情")
                "start" -> f.startError = IllegalStateException("合成异常详情")
                "read" -> f.readCount = { _, _ -> error("合成异常详情") }
                "negative read" -> f.readCount = { _, _ -> -6 }
                "oversize read" -> f.readCount = { _, asked -> asked + 1 }
                "close" -> {
                    f.readCount = { _, asked -> asked }
                    f.closeError = IllegalStateException("合成异常详情")
                }
            }
            assertEquals(failure(code), f.engine.start().events.toList(), stage)
            assertFalse(f.microphone.isLocked, stage)
            assertEquals(if (stage == "open") 0 else 1, f.calls.count { it == "close" }, stage)
            assertFalse("decode" in f.calls, stage)
        }
    }

    @Test fun sp5FailureAndUnexpectedDecoderExceptionProduceOnlyFixedCodes() = runTest {
        val f = Fixture(testScheduler)
        f.readCount = { _, asked -> asked }
        f.decode = { Qwen3AsrShortDecoder.Result.Failure(Qwen3AsrShortDecoder.FailureReason.LOCAL_INFERENCE_BUSY) }
        assertEquals(failure("local_inference_busy"), f.engine.start().events.toList())
        f.decode = { error("合成异常详情") }
        assertEquals(failure("decode_failed"), f.engine.start().events.toList())
        assertTrue(f.decoderBuffer.all { it == 0.toShort() })
    }

    @Test fun cancellationBeforeDispatchedCaptureDoesNotOpenOrDecode() = runTest {
        val f = Fixture(testScheduler)
        val capture = f.engine.start()
        val results = async(start = CoroutineStart.UNDISPATCHED) { capture.events.toList() }
        capture.cancel()
        assertTrue(results.await().isEmpty())
        assertTrue(f.calls.isEmpty())
    }

    @Test fun explicitOrLifecycleCancellationReleasesRecorderWithoutFinalizing() = runTest {
        for (explicit in listOf(true, false)) {
            val f = Fixture(testScheduler)
            f.readCount = { _, _ -> 3 }
            val capture = f.engine.start()
            val observed = mutableListOf<SpeechInputEvent>()
            val collection = launch { capture.events.toList(observed) }
            runCurrent()
            assertTrue(f.microphone.isLocked)
            assertEquals(failure("microphone_busy"), f.engine.start().events.toList())
            capture.stop() // Even a pending stop may not finalize after cancellation.
            if (explicit) {
                capture.cancel()
                assertFalse(f.microphone.isLocked) // cancel() returns only after recorder cleanup.
            } else {
                collection.cancel()
            }
            runCurrent() // No need to advance virtual time to the next read or deadline.
            assertTrue(collection.isCompleted)
            assertEquals(!explicit, collection.isCancelled)
            assertEquals(listOf("close", "unlock"), f.calls.takeLast(2))
            assertTrue(observed.isEmpty())
            assertFalse("decode" in f.calls)
            assertTrue(f.captureBuffer.all { it == 0.toShort() })
        }
    }

    @Test fun lateNativeFinalIsDroppedAfterEitherKindOfCancellation() = runTest {
        for (explicit in listOf(true, false)) {
            val f = Fixture(testScheduler)
            f.readCount = { _, asked -> asked }
            val entered = CompletableDeferred<Unit>()
            val finishNative = CompletableDeferred<Unit>()
            f.decode = {
                // Simulate existing SP5's inability to return until in-flight JNI finishes.
                withContext(NonCancellable) {
                    entered.complete(Unit)
                    finishNative.await()
                    Qwen3AsrShortDecoder.Result.Success("迟到的合成定稿")
                }
            }
            val capture = f.engine.start()
            val observed = mutableListOf<SpeechInputEvent>()
            val collection = launch { capture.events.toList(observed) }
            try {
                entered.await()
                assertEquals(listOf("close", "unlock", "decode"), f.calls.takeLast(3))
                assertFalse(f.microphone.isLocked)
                if (explicit) capture.cancel() else collection.cancel()
                runCurrent()
                assertFalse(collection.isCompleted)
                assertTrue(observed.isEmpty())
            } finally {
                finishNative.complete(Unit)
            }
            collection.join()
            assertTrue(observed.isEmpty())
            assertEquals(!explicit, collection.isCancelled)
            assertTrue(f.decoderBuffer.all { it == 0.toShort() })
        }
    }

    @Test fun captureDeadlineDoesNotApplyToNativeFinalization() = runTest {
        val f = Fixture(testScheduler)
        f.readCount = { _, asked -> asked }
        val entered = CompletableDeferred<Unit>()
        val finishNative = CompletableDeferred<Unit>()
        f.decode = {
            entered.complete(Unit)
            finishNative.await()
            Qwen3AsrShortDecoder.Result.Success("合成定稿")
        }
        val results = async { f.engine.start().events.toList() }
        entered.await()
        advanceTimeBy(12_001)
        runCurrent()
        assertFalse(results.isCompleted)
        assertFalse(f.microphone.isLocked)
        finishNative.complete(Unit)
        assertEquals(success, results.await())
    }

    private class Fixture(scheduler: TestCoroutineScheduler) : Qwen3AsrPcmPlatform {
        val calls = mutableListOf<String>()
        val requests = mutableListOf<Int>()
        val microphone = Mutex()
        var permitted = true
        var assetsReady = true
        var openError: RuntimeException? = null
        var startError: RuntimeException? = null
        var closeError: RuntimeException? = null
        var elapsedOffset = 0L
        var readCount: (Int, Int) -> Int = { _, _ -> 0 }
        var decode: suspend () -> Qwen3AsrShortDecoder.Result = { Qwen3AsrShortDecoder.Result.Success("合成定稿") }
        lateinit var captureBuffer: ShortArray
        lateinit var decoderBuffer: ShortArray
        lateinit var decoded: List<Short>
        private var recorderOpen = false
        val engine = Qwen3AsrSpeechInputEngine(
            this,
            assetsReady = { assetsReady.also { calls += "assets" } },
            withIdleMicrophone = ::reserve,
            decode = { pcm, sampleRate, channels ->
                assertFalse(recorderOpen)
                assertFalse(microphone.isLocked)
                assertEquals(16_000, sampleRate)
                assertEquals(1, channels)
                calls += "decode"
                decoderBuffer = pcm
                decoded = pcm.toList()
                decode()
            },
            worker = StandardTestDispatcher(scheduler),
            nowMs = { scheduler.currentTime + elapsedOffset },
        )

        private suspend fun reserve(action: suspend () -> Unit): Boolean {
            if (!microphone.tryLock()) return false
            calls += "reserve"
            try {
                action()
                return true
            } finally {
                assertFalse(recorderOpen)
                microphone.unlock()
                calls += "unlock"
            }
        }

        override fun hasRecordAudioPermission() = permitted.also { calls += "permission" }

        override fun open(): Qwen3AsrPcmPlatform.Recorder {
            assertTrue(microphone.isLocked)
            assertFalse(recorderOpen)
            calls += "open"
            openError?.let { throw it }
            recorderOpen = true
            return object : Qwen3AsrPcmPlatform.Recorder {
                override fun start() {
                    assertTrue(microphone.isLocked && recorderOpen)
                    calls += "start"
                    startError?.let { throw it }
                }

                override fun read(pcm: ShortArray, offset: Int, count: Int): Int {
                    assertTrue(microphone.isLocked && recorderOpen)
                    assertEquals(160_000, pcm.size)
                    assertTrue(count > 0 && offset + count <= pcm.size)
                    requests += count
                    captureBuffer = pcm
                    val read = readCount(offset, count)
                    if (read in 1..count) repeat(read) { pcm[offset + it] = (offset + it + 1).toShort() }
                    return read
                }

                override fun close() {
                    assertTrue(microphone.isLocked && recorderOpen)
                    recorderOpen = false
                    calls += "close"
                    closeError?.let { throw it }
                }
            }
        }
    }

    private val success = listOf(SpeechInputEvent.Final(0, "合成定稿", SpeechInputRoute.LOCAL_QWEN), SpeechInputEvent.Completed)
    private fun failure(code: String) = listOf(SpeechInputEvent.Failed(code))
}
