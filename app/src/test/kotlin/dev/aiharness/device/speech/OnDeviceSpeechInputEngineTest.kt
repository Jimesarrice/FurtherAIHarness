package dev.aiharness.device.speech

import android.speech.SpeechRecognizer
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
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
class OnDeviceSpeechInputEngineTest {
    @Test fun captureIsLazyAndEarlyStopCompletesWithoutCallingPlatform() = runTest {
        val f = Fixture(testScheduler)
        val capture = f.engine.start()
        assertTrue(f.platform.calls.isEmpty())
        capture.stop()
        capture.stop()
        assertEquals(listOf(SpeechInputEvent.Completed), capture.events.toList())
        assertFailsWith<IllegalStateException> { capture.events.toList() }
        assertTrue(f.platform.calls.isEmpty())
    }

    @Test fun earlyCancelPreventsRecognitionEvenAfterStop() = runTest {
        val f = Fixture(testScheduler)
        val cancelled = f.engine.start()
        cancelled.cancel()
        cancelled.cancel()
        cancelled.stop()
        assertTrue(cancelled.events.toList().isEmpty())

        val stopped = f.engine.start()
        stopped.stop()
        stopped.cancel()
        assertTrue(stopped.events.toList().isEmpty())
        assertTrue(f.platform.calls.isEmpty())
    }

    @Test fun unavailableVersionPermissionOrServiceFailsClosed() = runTest {
        val f = Fixture(testScheduler)
        suspend fun expectFailure(code: String, vararg calls: String) {
            assertEquals(listOf(SpeechInputEvent.Failed(code)), f.engine.start().events.toList())
            assertEquals(calls.toList(), f.platform.calls)
            f.platform.calls.clear()
        }
        f.platform.version = 30
        expectFailure("unsupported_android_version", "sdk")
        f.platform.version = 31
        f.platform.permitted = false
        expectFailure("record_audio_permission_missing", "sdk", "permission")
        f.platform.permitted = true
        f.platform.available = false
        expectFailure("on_device_recognition_unavailable", "sdk", "permission", "available")
    }

    @Test fun partialsReplaceOneSentenceAndStopAllowsOneInFlightFinal() = runTest {
        val f = Fixture(testScheduler)
        val capture = f.engine.start()
        val observed = mutableListOf<SpeechInputEvent>()
        val collection = launch(start = CoroutineStart.UNDISPATCHED) { capture.events.toList(observed) }
        assertTrue(f.platform.calls.isEmpty()) // First dispatch to the injected main dispatcher.
        runCurrent()
        assertEquals(listOf("sdk", "permission", "available", "create", "start"), f.platform.calls)
        val handle = f.platform.handles.single()
        withContext(f.main) { handle.listener.onPartial("甲") }
        runCurrent()
        withContext(f.main) { handle.listener.onPartial("甲乙") }
        runCurrent()
        withContext(f.main) { handle.listener.onPartial(null) }
        runCurrent()

        val stopping = launch(start = CoroutineStart.UNDISPATCHED) { capture.stop() }
        assertTrue("stop" !in f.platform.calls)
        stopping.join()
        capture.stop()
        assertTrue(collection.isActive)
        withContext(f.main) {
            handle.listener.onEndOfSpeech()
            handle.listener.onFinal("  甲乙丙  ")
            handle.listener.onError(SpeechRecognizer.ERROR_CLIENT)
            handle.listener.onFinal("迟到定稿")
        }
        collection.join()
        assertEquals(listOf(partial("甲"), partial("甲乙"), partial(""), final("甲乙丙"), SpeechInputEvent.Completed), observed)
        assertEquals(listOf("start", "stop", "destroy"), f.platform.calls.takeLast(3))
    }

    @Test fun terminalOutcomeReplacesDraftButCompletionIsNotConflatedAway() = runTest {
        val f = Fixture(testScheduler)
        val resumeCollector = CompletableDeferred<Unit>()
        val observed = mutableListOf<SpeechInputEvent>()
        val collection = launch {
            f.engine.start().events.collect {
                observed += it
                if (it is SpeechInputEvent.Partial) resumeCollector.await()
            }
        }
        runCurrent()
        withContext(f.main) { f.platform.handles.single().listener.onPartial("已送达临时结果") }
        runCurrent()
        assertEquals(listOf<SpeechInputEvent>(partial("已送达临时结果")), observed)
        withContext(f.main) {
            val listener = f.platform.handles.single().listener
            listener.onPartial("待送达临时结果")
            listener.onPartial("替换")
            listener.onFinal("定稿")
            listener.onPartial("迟到临时")
        }
        assertEquals("destroy", f.platform.calls.last())
        resumeCollector.complete(Unit)
        collection.join()
        assertEquals(listOf(partial("已送达临时结果"), final("定稿"), SpeechInputEvent.Completed), observed)
    }

    @Test fun cancelDropsTerminalResultQueuedBehindSlowCollector() = runTest {
        val f = Fixture(testScheduler)
        val capture = f.engine.start()
        val resumeCollector = CompletableDeferred<Unit>()
        val observed = mutableListOf<SpeechInputEvent>()
        val collection = launch {
            capture.events.collect {
                observed += it
                resumeCollector.await()
            }
        }
        runCurrent()
        withContext(f.main) { f.platform.handles.single().listener.onPartial("已送达临时结果") }
        runCurrent()
        capture.stop()
        withContext(f.main) { f.platform.handles.single().listener.onFinal("排队中的定稿") }
        capture.cancel()
        resumeCollector.complete(Unit)
        collection.join()
        assertEquals(listOf<SpeechInputEvent>(partial("已送达临时结果")), observed)
        assertEquals(listOf("start", "stop", "destroy"), f.platform.calls.takeLast(3))
    }

    @Test fun deniedErrorAndEmptyFinalHaveOnlySanitizedFailure() = runTest {
        val f = Fixture(testScheduler)
        suspend fun checkTerminal(code: String, callback: (OnDeviceSpeechPlatform.Listener) -> Unit) {
            val results = async { f.engine.start().events.toList() }
            runCurrent()
            withContext(f.main) {
                val listener = f.platform.handles.last().listener
                callback(listener)
                listener.onFinal("迟到定稿")
                listener.onError(SpeechRecognizer.ERROR_CLIENT)
            }
            assertEquals(listOf(SpeechInputEvent.Failed(code)), results.await())
            assertEquals("destroy", f.platform.calls.last())
        }
        checkTerminal("record_audio_permission_denied") { it.onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) }
        checkTerminal("recognition_failed") { it.onError(SpeechRecognizer.ERROR_CLIENT) }
        checkTerminal("no_speech_recognized") { it.onError(SpeechRecognizer.ERROR_NO_MATCH) }
        checkTerminal("empty_recognition_result") { it.onFinal("   ") }
        checkTerminal("empty_recognition_result") { it.onFinal(null) }
    }

    @Test fun exceptionsFailWithoutSdkMessageAndStillDestroyRecognizer() = runTest {
        val f = Fixture(testScheduler)
        f.platform.startError = SecurityException("合成异常详情")
        assertEquals(
            listOf(SpeechInputEvent.Failed("record_audio_permission_denied")),
            f.engine.start().events.toList(),
        )
        assertEquals(listOf("start", "cancel", "destroy"), f.platform.calls.takeLast(3))

        f.platform.startError = null
        f.platform.stopError = IllegalStateException("合成异常详情")
        val capture = f.engine.start()
        val results = async { capture.events.toList() }
        runCurrent()
        capture.stop()
        assertEquals(listOf(SpeechInputEvent.Failed("recognition_failed")), results.await())
        assertEquals(listOf("start", "stop", "cancel", "destroy"), f.platform.calls.takeLast(4))
    }

    @Test fun silenceStopsAtSixtySecondsThenFailsAfterFiveMoreSeconds() = runTest {
        val f = Fixture(testScheduler)
        val results = async { f.engine.start().events.toList() }
        runCurrent()
        advanceTimeBy(59_999)
        runCurrent()
        assertTrue("stop" !in f.platform.calls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("stop", f.platform.calls.last())
        advanceTimeBy(4_999)
        runCurrent()
        assertFalse(results.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(results.isCompleted)
        assertEquals(listOf(SpeechInputEvent.Failed("recognition_finalization_timeout")), results.await())
        assertEquals(listOf("start", "stop", "cancel", "destroy"), f.platform.calls.takeLast(4))
    }

    @Test fun drainTimeoutStartsOnManualStopOrEndOfSpeechAndIsNotReset() = runTest {
        for (manual in listOf(true, false)) {
            val f = Fixture(testScheduler)
            val capture = f.engine.start()
            val results = async { capture.events.toList() }
            runCurrent()
            val listener = f.platform.handles.single().listener
            if (manual) capture.stop() else withContext(f.main) { listener.onEndOfSpeech() }
            advanceTimeBy(4_999)
            capture.stop()
            withContext(f.main) { listener.onEndOfSpeech() }
            assertFalse(results.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(results.isCompleted)
            assertEquals(listOf(SpeechInputEvent.Failed("recognition_finalization_timeout")), results.await())
            assertEquals(if (manual) 1 else 0, f.platform.calls.count { it == "stop" })
            assertEquals(listOf("cancel", "destroy"), f.platform.calls.takeLast(2))
        }
    }

    @Test fun busyCaptureDoesNotAffectOwnerAndCancelledCallbacksCannotAffectNextCapture() = runTest {
        val f = Fixture(testScheduler)
        val capture = f.engine.start()
        val results = async { capture.events.toList() }
        runCurrent()
        val old = f.platform.handles.single()
        assertEquals(listOf(SpeechInputEvent.Failed("recognizer_busy")), f.engine.start().events.toList())
        assertEquals(1, f.platform.handles.size)
        capture.stop()
        withContext(f.main) {
            old.listener.onPartial("排队中的临时结果")
            capture.cancel()
        }
        capture.cancel()
        assertTrue(results.await().isEmpty())
        assertEquals(listOf("stop", "cancel", "destroy"), f.platform.calls.takeLast(3))

        val nextResults = async { f.engine.start().events.toList() }
        runCurrent()
        withContext(f.main) {
            old.listener.onPartial("过期临时结果")
            old.listener.onEndOfSpeech()
            old.listener.onFinal("过期定稿")
            old.listener.onError(SpeechRecognizer.ERROR_CLIENT)
            f.platform.handles.last().listener.onFinal("新定稿")
        }
        assertEquals(listOf(final("新定稿"), SpeechInputEvent.Completed), nextResults.await())
        assertEquals(2, f.platform.calls.count { it == "destroy" })
    }

    @Test fun collectorCancellationAndEarlyFlowReturnReleaseRecognizer() = runTest {
        val f = Fixture(testScheduler)
        val collection = launch { f.engine.start().events.toList() }
        runCurrent()
        collection.cancelAndJoin()
        val old = f.platform.handles.single()
        assertEquals(listOf("start", "cancel", "destroy"), f.platform.calls.takeLast(3))

        val earlyReturn = async { f.engine.start().events.take(1).toList() }
        runCurrent()
        withContext(f.main) {
            old.listener.onFinal("过期定稿")
            f.platform.handles.last().listener.onPartial("仅临时结果")
        }
        assertEquals(listOf(partial("仅临时结果")), earlyReturn.await())
        assertEquals(listOf("start", "cancel", "destroy"), f.platform.calls.takeLast(3))
    }

    private class Fixture(scheduler: TestCoroutineScheduler) {
        val main = StandardTestDispatcher(scheduler, name = "FakeAndroidMain")
        val platform = FakePlatform()
        val engine = OnDeviceSpeechInputEngine(platform, main)
    }

    private class FakePlatform : OnDeviceSpeechPlatform {
        var version = 31
        var permitted = true
        var available = true
        var startError: RuntimeException? = null
        var stopError: RuntimeException? = null
        val calls = mutableListOf<String>()
        val handles = mutableListOf<FakeRecognizer>()
        override val sdkInt get() = version.also { calls += "sdk" }
        override fun hasRecordAudioPermission() = permitted.also { calls += "permission" }
        override fun isOnDeviceRecognitionAvailable() = available.also { calls += "available" }
        override fun create() = FakeRecognizer().also {
            calls += "create"
            handles += it
        }

        inner class FakeRecognizer : OnDeviceSpeechPlatform.Recognizer {
            lateinit var listener: OnDeviceSpeechPlatform.Listener
                private set

            override fun start(listener: OnDeviceSpeechPlatform.Listener) {
                calls += "start"
                this.listener = listener
                startError?.let { throw it }
            }

            override fun stop() {
                calls += "stop"
                stopError?.let { throw it }
            }

            override fun cancel() {
                calls += "cancel"
                listener.onFinal("取消时的回调")
            }

            override fun destroy() {
                calls += "destroy"
                listener.onError(SpeechRecognizer.ERROR_CLIENT)
            }
        }
    }

    private fun partial(text: String) = SpeechInputEvent.Partial(0, text, SpeechInputRoute.SYSTEM_ON_DEVICE)
    private fun final(text: String) = SpeechInputEvent.Final(0, text, SpeechInputRoute.SYSTEM_ON_DEVICE)
}
