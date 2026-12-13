package dev.aiharness.feature.chat

import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_QWEN
import dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE
import dev.aiharness.core.engine.SpeechInputSession.Phase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatDictationControllerTest {
    @Test fun `only a clean nonempty completion can be consumed for automatic sending`() = runTest {
        val engine = FakeEngine()
        val controller = ChatDictationController(source(engine), backgroundScope)
        val good = listOf(final("ready"), SpeechInputEvent.Completed)
        val cases = listOf(
            Triple(false, good, false),
            Triple(true, listOf(SpeechInputEvent.Completed), false),
            Triple(true, listOf(partial("not final"), SpeechInputEvent.Completed), false),
            Triple(true, listOf(final("manual only"), SpeechInputEvent.Failed("recognition_failed")), false),
            Triple(true, listOf(SpeechInputEvent.Failed("record_audio_permission_denied")), false),
            Triple(true, listOf(final("missing completed")), false),
            Triple(true, good, true),
        )
        for ((enabled, events, expected) in cases) {
            var sends = 0
            fun trySend() = controller.autoSendToDraft { text, _, done ->
                assertEquals("ready", text)
                sends++
                done(RecordingDraftResult.SAVED)
            }
            controller.start(autoSend = enabled)
            runCurrent()
            val attempt = engine.captures.last()
            events.forEach { attempt.emit(it) }
            trySend()
            assertEquals(0, sends)
            attempt.close()
            runCurrent()
            trySend()
            trySend()
            assertEquals(if (expected) 1 else 0, sends)
            controller.cancel()
            runCurrent()
        }
    }

    @Test fun `a completed hold is not sent before release and swipe still discards it`() = runTest {
        val engine = FakeEngine()
        val controller = ChatDictationController(source(engine), backgroundScope)
        assertTrue(controller.startHold(SYSTEM_ON_DEVICE, autoSend = true) { true })
        runCurrent()
        val attempt = engine.captures.single()
        attempt.emit(final("discard this"))
        attempt.emit(SpeechInputEvent.Completed)
        attempt.close()
        runCurrent()
        controller.autoSendToDraft { _, _, _ -> error("still holding") }
        controller.finishHold(discard = true)
        controller.autoSendToDraft { _, _, _ -> error("discarded") }
        assertEquals(Phase.IDLE, controller.state.value.phase)
    }

    @Test fun `explicit click is required and stop waits for terminal final before manual append`() = runTest {
        val engine = FakeEngine()
        val controller = ChatDictationController(source(engine), backgroundScope)
        runCurrent()
        assertTrue(engine.captures.isEmpty())
        controller.start()
        controller.start()
        runCurrent()
        val first = engine.captures.single()
        first.emit(partial("draft"))
        first.emit(partial("replacement"))
        assertEquals("replacement", controller.state.value.partial)
        controller.addToDraft { _, _, _ -> error("partial must never be added") }
        controller.stop()
        assertEquals(Phase.STOPPING, controller.state.value.phase)
        runCurrent()
        assertEquals(1, first.stops)
        first.emit(final("  final  "))
        assertFalse(controller.state.value.canAdd)
        first.emit(SpeechInputEvent.Completed)
        first.close()
        runCurrent()
        assertEquals(1, first.cancels)
        assertTrue(controller.state.value.canAdd)
        var appended = 0
        controller.addToDraft { text, _, done ->
            assertEquals("final", text)
            appended++
            done(RecordingDraftResult.SAVED)
        }
        controller.addToDraft { _, _, _ -> error("result was already consumed") }
        assertEquals(1, appended)
        assertEquals(ChatDictationState(), controller.state.value)
    }

    @Test fun `cancel releases capture and late events and save callbacks cannot change a new turn`() = runTest {
        val engine = FakeEngine()
        val controller = ChatDictationController(source(engine), backgroundScope)
        controller.start()
        runCurrent()
        val stale = engine.captures.single()
        stale.emit(partial("stale"))
        controller.cancel()
        assertEquals(ChatDictationState(), controller.state.value)
        runCurrent()
        assertEquals(1, stale.cancels)
        controller.start()
        runCurrent()
        val next = engine.captures.last()
        stale.emit(final("late"))
        stale.emit(SpeechInputEvent.Completed)
        assertEquals(ChatDictationState(phase = Phase.LISTENING), controller.state.value)
        next.emit(final("current"))
        next.emit(SpeechInputEvent.Completed)
        var callback: ((RecordingDraftResult) -> Unit)? = null
        controller.addToDraft { _, _, done -> callback = done }
        assertTrue(controller.state.value.saving)
        controller.cancel()
        runCurrent()
        controller.start()
        runCurrent()
        checkNotNull(callback)(RecordingDraftResult.FAILED)
        assertEquals(ChatDictationState(phase = Phase.LISTENING), controller.state.value)
    }

    @Test fun `failure discards partial but a prior final can be retried after save failure`() = runTest {
        val engine = FakeEngine()
        val controller = ChatDictationController(source(engine), backgroundScope)
        controller.start()
        runCurrent()
        val first = engine.captures.single()
        first.emit(partial("not final"))
        first.emit(SpeechInputEvent.Failed("no_speech_recognized"))
        assertFalse(controller.state.value.canAdd)
        assertEquals("", controller.state.value.partial)
        controller.cancel()
        runCurrent()
        controller.start()
        runCurrent()
        val second = engine.captures.last()
        second.emit(final("keep for review"))
        second.emit(SpeechInputEvent.Failed("recognition_failed"))
        assertTrue(controller.state.value.canAdd)
        controller.addToDraft { _, _, done -> done(RecordingDraftResult.FAILED) }
        assertEquals(RecordingDraftResult.FAILED, controller.state.value.draftResult)
        controller.addToDraft { text, _, done ->
            assertEquals("keep for review", text)
            done(RecordingDraftResult.SAVED)
        }
        assertEquals(ChatDictationState(), controller.state.value)
    }

    @Test fun `busy microphone never creates a capture and foreign route is rejected`() = runTest {
        val engine = FakeEngine()
        var idle = false
        val controller = ChatDictationController(ChatDictationSource(engine) { action ->
            idle.also { if (it) action() }
        }, backgroundScope)
        controller.start()
        runCurrent()
        assertTrue(engine.captures.isEmpty())
        assertEquals("microphone_busy", controller.state.value.failure)
        controller.cancel()
        idle = true
        controller.start()
        runCurrent()
        val capture = engine.captures.single()
        capture.emit(final("local"))
        // An untrusted route is rejected inside the collecting coroutine in production.
        runCatching { capture.emit(SpeechInputEvent.Final(0, "foreign", SpeechInputRoute.CLOUD)) }
        assertEquals("recognition_route_invalid", controller.state.value.failure)
        assertEquals("", controller.state.value.final)
        assertFalse(controller.state.value.canAdd)
    }

    @Test fun `system failure never starts Qwen and explicit new capture skips the outer microphone lock`() = runTest {
        val system = FakeEngine()
        val qwen = FakeEngine()
        var reservations = 0
        val controller = ChatDictationController(ChatDictationSource(system, qwen) { action ->
            reservations++
            action()
            true
        }, backgroundScope)
        controller.start(LOCAL_QWEN) // The Qwen start control cannot confer consent by itself.
        runCurrent()
        assertTrue(qwen.captures.isEmpty())
        controller.start()
        runCurrent()
        val old = system.captures.single()
        old.emit(partial("system only"))
        old.emit(SpeechInputEvent.Failed("unsupported_android_version"))
        old.close()
        runCurrent()
        assertEquals("unsupported_android_version", controller.state.value.failure)
        assertTrue(qwen.captures.isEmpty())
        controller.selectQwen()
        runCurrent()
        assertEquals(ChatDictationState(route = LOCAL_QWEN), controller.state.value)
        assertTrue(qwen.captures.isEmpty())
        controller.start(SYSTEM_ON_DEVICE) // A stale system button cannot start the selected Qwen route.
        controller.start(LOCAL_QWEN)
        runCurrent()
        assertEquals(1, reservations)
        assertEquals(1, system.captures.size)
        val fresh = qwen.captures.single()
        old.emit(final("not reusable"))
        assertEquals("", controller.state.value.final)
        fresh.emit(final("  new recording  ", LOCAL_QWEN))
        assertEquals("", controller.state.value.final)
        assertFalse(controller.state.value.canAdd)
        fresh.emit(SpeechInputEvent.Completed)
        assertFalse(controller.state.value.canAdd)
        fresh.close()
        runCurrent()
        assertTrue(controller.state.value.canAdd)
        val writes = mutableListOf<String>()
        controller.addToDraft { text, current, done ->
            assertTrue(current())
            writes += text
            done(RecordingDraftResult.SAVED)
            assertFalse(current())
        }
        assertEquals(listOf("new recording"), writes)
    }

    @Test fun `both routes block new captures until cancelled cleanup finishes across composers`() = runTest {
        val release = CompletableDeferred<Unit>()
        val system = FakeEngine(release)
        val qwen = FakeEngine()
        val source = ChatDictationSource(system, qwen) { action -> action(); true }
        val old = ChatDictationController(source, backgroundScope)
        old.start()
        runCurrent()
        val stale = system.captures.single()
        old.cancel()
        old.selectQwen()
        runCurrent()
        val next = ChatDictationController(source, backgroundScope)
        assertTrue(next.captureBusy.value)
        old.start(LOCAL_QWEN)
        next.start()
        runCurrent()
        assertTrue(qwen.captures.isEmpty())
        assertEquals(1, system.captures.size)
        stale.emit(final("from old page"))
        assertEquals("", old.state.value.final)
        release.complete(Unit)
        runCurrent()
        assertFalse(next.captureBusy.value)
        assertTrue(qwen.captures.isEmpty()) // The blocked click was not queued.
        next.selectQwen()
        next.start(LOCAL_QWEN)
        runCurrent()
        assertEquals(1, qwen.captures.size)
    }

    @Test fun `Qwen rejects malformed finals including events delivered after completion`() = runTest {
        val valid = final("candidate", LOCAL_QWEN)
        val completed = SpeechInputEvent.Completed
        val cases = listOf(
            listOf(final("wrong route", SYSTEM_ON_DEVICE), completed) to "recognition_route_invalid",
            listOf(final("cloud", SpeechInputRoute.CLOUD), completed) to "recognition_route_invalid",
            listOf(valid.copy(sentenceIndex = 1), completed) to "recognition_route_invalid",
            listOf(valid.copy(text = " "), completed) to "empty_recognition_result",
            listOf(completed) to "empty_recognition_result",
            listOf(valid, valid, completed) to "recognition_failed",
            listOf(valid, completed, valid) to "recognition_failed",
            listOf(valid, completed, SpeechInputEvent.Failed("decode_failed")) to "recognition_failed",
            listOf(valid) to "recognition_failed",
            listOf(valid, SpeechInputEvent.Failed("decode_failed")) to "decode_failed",
        )
        for ((events, failure) in cases) {
            val qwen = object : SpeechInputEngine {
                override fun start() = object : SpeechInputEngine.Capture {
                    override val events = flowOf(*events.toTypedArray())
                    override suspend fun stop() = Unit
                    override suspend fun cancel() = Unit
                }
            }
            val controller = ChatDictationController(ChatDictationSource(FakeEngine(), qwen) {
                error("Qwen cannot reserve through the system wrapper")
            }, backgroundScope)
            controller.selectQwen()
            controller.start(LOCAL_QWEN)
            runCurrent()
            assertEquals(failure, controller.state.value.failure, "Events: $events")
            assertEquals("", controller.state.value.final)
            assertFalse(controller.state.value.canAdd)
            controller.addToDraft { _, _, _ -> error("Invalid transcript reached draft writer") }
        }
    }

    @Test fun `leaving before dispatch or during Qwen finalization discards results without retry`() = runTest {
        val qwen = FakeEngine()
        val controller = ChatDictationController(ChatDictationSource(FakeEngine(), qwen) { error("system only") }, backgroundScope)
        var visible = true
        controller.selectQwen()
        controller.start(LOCAL_QWEN) { visible }
        visible = false
        runCurrent()
        assertTrue(qwen.captures.isEmpty())
        visible = true
        controller.selectQwen()
        controller.start(LOCAL_QWEN) { visible }
        runCurrent()
        val capture = qwen.captures.single()
        capture.emit(final("queued", LOCAL_QWEN))
        capture.emit(SpeechInputEvent.Completed)
        visible = false
        capture.close()
        runCurrent()
        assertEquals(ChatDictationState(), controller.state.value)
        assertEquals(1, capture.cancels)
        visible = true
        runCurrent()
        assertEquals(1, qwen.captures.size)
    }

    @Test fun `SenseVoice selection is inert and only a stopped current capture can publish`() = runTest {
        val fast = SpeechInputRoute.LOCAL_SENSEVOICE
        val system = FakeEngine()
        val qwen = FakeEngine()
        val sense = FakeEngine()
        val controller = ChatDictationController(ChatDictationSource(system, qwen, senseVoiceEngine = sense) {
            error("SenseVoice owns the capture reservation")
        }, backgroundScope)
        controller.start(fast)
        controller.selectSenseVoice()
        runCurrent()
        assertTrue(sense.captures.isEmpty())
        controller.start(fast)
        runCurrent()
        val premature = sense.captures.single()
        runCatching { premature.emit(final("premature", fast)) }
        assertEquals("recognition_failed", controller.state.value.failure)
        assertFalse(controller.state.value.canAdd)
        controller.cancel()
        runCurrent()
        controller.selectSenseVoice()
        controller.start(fast)
        runCurrent()
        val missing = sense.captures.last()
        missing.emit(SpeechInputEvent.Failed("sensevoice_assets_not_ready"))
        missing.close()
        runCurrent()
        assertEquals("sensevoice_assets_not_ready", controller.state.value.failure)
        controller.cancel()
        runCurrent()
        controller.selectSenseVoice()
        controller.start(fast)
        runCurrent()
        val valid = sense.captures.last()
        controller.stop()
        runCurrent()
        assertEquals(1, valid.stops)
        missing.emit(final("late", fast))
        valid.emit(final("current", fast))
        valid.emit(SpeechInputEvent.Completed)
        assertFalse(controller.state.value.canAdd)
        valid.close()
        runCurrent()
        assertTrue(controller.state.value.canAdd)
        assertEquals("current", controller.state.value.final)
        assertEquals(fast, controller.state.value.route)
        assertTrue(system.captures.isEmpty())
        assertTrue(qwen.captures.isEmpty())
    }

    private fun source(engine: FakeEngine) = ChatDictationSource(engine) { action -> action(); true }
    private fun partial(text: String) = SpeechInputEvent.Partial(0, text, SYSTEM_ON_DEVICE)
    private fun final(text: String, route: SpeechInputRoute = SYSTEM_ON_DEVICE) = SpeechInputEvent.Final(0, text, route)

    private class FakeEngine(private val cleanup: CompletableDeferred<Unit>? = null) : SpeechInputEngine {
        val captures = mutableListOf<FakeCapture>()
        override fun start() = FakeCapture(cleanup).also { captures += it }
    }

    /** Deliberately retains the collector so tests can emulate late OEM callbacks after release. */
    private class FakeCapture(private val cleanup: CompletableDeferred<Unit>?) : SpeechInputEngine.Capture {
        private lateinit var listener: FlowCollector<SpeechInputEvent>
        private val finished = CompletableDeferred<Unit>()
        var stops = 0
        var cancels = 0
        override val events = object : Flow<SpeechInputEvent> {
            override suspend fun collect(collector: FlowCollector<SpeechInputEvent>) {
                listener = collector
                finished.await()
            }
        }

        suspend fun emit(event: SpeechInputEvent) = listener.emit(event)
        fun close() { finished.complete(Unit) }
        override suspend fun stop() { stops++ }
        override suspend fun cancel() {
            cancels++
            cleanup?.await()
        }
    }
}
