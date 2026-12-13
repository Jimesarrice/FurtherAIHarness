package dev.aiharness.feature.chat

import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_QWEN
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_STREAMING
import dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE
import dev.aiharness.core.engine.SpeechInputSession.Phase
import dev.aiharness.feature.chat.ChatStreamingDictationSource.Event
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatStreamingDictationControllerTest {
    @Test fun `whole drafts replace and clear while stop drains a separate batch for manual review`() = runTest {
        val capture = FakeCapture()
        var starts = 0
        val controller = ChatDictationController(source { starts++; capture }, backgroundScope)
        controller.start(LOCAL_STREAMING)
        controller.selectStreaming()
        controller.start(SYSTEM_ON_DEVICE)
        runCurrent()
        assertEquals(0, starts)
        controller.start(LOCAL_STREAMING)
        runCurrent()
        assertEquals(1, starts)
        capture.emit(Event.SessionDraft("preview"))
        assertEquals("preview", controller.state.value.partial)
        capture.emit(Event.SessionDraft("whole replacement"))
        assertEquals("whole replacement", controller.state.value.partial)
        capture.emit(Event.SessionDraft(""))
        assertEquals("", controller.state.value.partial)

        controller.stop()
        controller.stop()
        runCurrent()
        assertEquals(1, capture.stops)
        assertEquals(Phase.STOPPING, controller.state.value.phase)
        capture.emit(Event.SessionDraft("unrelated to sentence zero"))
        assertEquals("unrelated to sentence zero", controller.state.value.partial)
        capture.emit(batch())
        assertEquals("", controller.state.value.partial)
        assertEquals("", controller.state.value.final)
        assertFalse(controller.state.value.canAdd)
        controller.addToDraft { _, _, _ -> error("open stream must not append") }

        capture.close()
        runCurrent()
        assertEquals(1, capture.cancels)
        assertEquals(Phase.COMPLETED, controller.state.value.phase)
        assertTrue(controller.state.value.canAdd)
        assertEquals("first\nsecond", controller.state.value.final)
        val writes = mutableListOf<String>()
        controller.addToDraft { text, isCurrent, done ->
            assertTrue(isCurrent())
            writes += text
            done(RecordingDraftResult.SAVED)
            assertFalse(isCurrent())
        }
        controller.addToDraft { _, _, _ -> error("already saved") }
        assertEquals(listOf("first\nsecond"), writes)
    }

    @Test fun `streaming only uses its own source and accepts only a single Zipformer final`() = runTest {
        val capture = FakeCapture()
        val invalid = object : ChatStreamingDictationSource.Capture {
            override val events = flow { emit(batch()) }
            override suspend fun stop() = Unit
            override suspend fun cancel() = Unit
        }
        val sources = ArrayDeque<ChatStreamingDictationSource.Capture>(listOf(capture, invalid))
        val controller = ChatDictationController(
            ChatDictationSource(
                FakeSingleEngine(),
                streamingSource = ChatStreamingDictationSource { error("The two-pass source must not start") },
                streamingOnlySource = ChatStreamingDictationSource { sources.removeFirst() },
            ) { error("Streaming must not enter the system microphone wrapper") },
            backgroundScope,
        )
        controller.selectStreaming()
        controller.start(LOCAL_STREAMING, streamingOnly = true)
        runCurrent()
        capture.emit(Event.SessionDraft("preview"))
        capture.emit(Event.Completed(listOf(SpeechInputEvent.Final(0, "zipformer", LOCAL_STREAMING))))
        assertFalse(controller.state.value.canAdd)
        capture.close()
        runCurrent()
        assertEquals(Phase.COMPLETED, controller.state.value.phase)
        assertEquals("zipformer", controller.state.value.final)
        controller.cancel()
        controller.selectStreaming()
        controller.start(LOCAL_STREAMING, streamingOnly = true)
        runCurrent()
        assertEquals(Phase.FAILED, controller.state.value.phase)
        assertFalse(controller.state.value.canAdd)
    }

    @Test fun `empty batch completes without making preview attachable`() = runTest {
        val capture = FakeCapture()
        val controller = ChatDictationController(source { capture }, backgroundScope)
        controller.selectStreaming()
        controller.start(LOCAL_STREAMING)
        runCurrent()
        capture.emit(Event.SessionDraft("nonempty preview"))
        capture.emit(Event.Completed(emptyList()))
        capture.close()
        runCurrent()
        assertEquals(ChatDictationState(route = LOCAL_STREAMING, phase = Phase.COMPLETED,
            failure = "empty_recognition_result"), controller.state.value)
        controller.addToDraft { _, _, _ -> error("silent capture must not append") }
    }

    @Test fun `failed incomplete or malformed streams never expose a final batch`() = runTest {
        val valid = batch()
        val cases = listOf(
            listOf(Event.Failed("finalization_decode_failed")) to "finalization_decode_failed",
            emptyList<Event>() to "recognition_failed",
            listOf(valid, Event.SessionDraft("late")) to "recognition_failed",
            listOf(valid, Event.Failed("pipeline_failed")) to "recognition_failed",
            listOf(valid, Event.Completed(emptyList())) to "recognition_failed",
            listOf(Event.Completed(emptyList()), valid) to "recognition_failed",
            listOf(Event.Completed(valid.sentences.reversed())) to "recognition_route_invalid",
            listOf(Event.Completed(valid.sentences + valid.sentences.first())) to "recognition_route_invalid",
            listOf(Event.Completed(listOf(valid.sentences.first().copy(route = LOCAL_STREAMING)))) to "recognition_route_invalid",
            listOf(Event.Completed(listOf(valid.sentences.first().copy(text = " ")))) to "empty_recognition_result",
            listOf(valid) to "recognition_failed", // Abnormal close after Completed.
        )
        for ((sequence, expected) in cases) {
            val active = object : ChatStreamingDictationSource.Capture {
                override val events = flow {
                    emit(Event.SessionDraft("discard this"))
                    sequence.forEach { emit(it) }
                    if (sequence == listOf(valid)) error("private implementation details")
                }
                override suspend fun stop() = Unit
                override suspend fun cancel() = Unit
            }
            val controller = ChatDictationController(source { active }, backgroundScope)
            controller.selectStreaming()
            controller.start(LOCAL_STREAMING)
            runCurrent()
            assertEquals(ChatDictationState(route = LOCAL_STREAMING, phase = Phase.FAILED, failure = expected),
                controller.state.value)
            controller.addToDraft { _, _, _ -> error("invalid stream must not append") }
        }
    }

    @Test fun `cancel invalidates an in flight batch and blocks every route until cleanup`() = runTest {
        val releaseCleanup = CompletableDeferred<Unit>()
        val stale = FakeCapture(releaseCleanup)
        val fresh = FakeCapture()
        var streamingStarts = 0
        val system = FakeSingleEngine()
        val qwen = FakeSingleEngine()
        var systemReservations = 0
        val inputs = ChatDictationSource(system, qwen,
            streamingSource = ChatStreamingDictationSource { if (streamingStarts++ == 0) stale else fresh }) { capture ->
            systemReservations++
            capture()
            true
        }
        val oldPage = ChatDictationController(inputs, backgroundScope)
        val newPage = ChatDictationController(inputs, backgroundScope)
        try {
            oldPage.selectStreaming()
            oldPage.start(LOCAL_STREAMING)
            runCurrent()
            stale.emit(Event.SessionDraft("old partial"))
            stale.emit(batch())
            oldPage.cancel()
            assertEquals(ChatDictationState(), oldPage.state.value)
            runCurrent()
            assertEquals(1, stale.cancels)
            assertTrue(newPage.captureBusy.value)
            newPage.start()
            newPage.selectQwen()
            newPage.start(LOCAL_QWEN)
            oldPage.selectStreaming()
            oldPage.start(LOCAL_STREAMING)
            runCurrent()
            assertEquals(0, systemReservations)
            assertEquals(0, system.starts)
            assertEquals(0, qwen.starts)
            assertEquals(1, streamingStarts)
            stale.emit(batch())
            assertFalse(oldPage.state.value.canAdd)
        } finally {
            releaseCleanup.complete(Unit)
        }
        runCurrent()
        assertFalse(newPage.captureBusy.value)
        assertEquals(1, streamingStarts) // No blocked start was queued.
        oldPage.start(LOCAL_STREAMING)
        runCurrent()
        stale.emit(Event.SessionDraft("late from earlier capture"))
        stale.emit(batch())
        assertEquals(ChatDictationState(route = LOCAL_STREAMING, phase = Phase.LISTENING), oldPage.state.value)
        fresh.emit(Event.SessionDraft("current preview"))
        assertEquals("current preview", oldPage.state.value.partial)
        assertEquals(2, streamingStarts)
    }

    @Test fun `switching sessions before close or before manual append drops the old result`() = runTest {
        val first = FakeCapture()
        val second = FakeCapture()
        val captures = listOf(first, second).iterator()
        val controller = ChatDictationController(source { captures.next() }, backgroundScope)
        var visible = true
        controller.selectStreaming()
        controller.start(LOCAL_STREAMING) { visible }
        runCurrent()
        first.emit(batch())
        visible = false
        first.close()
        runCurrent()
        assertEquals(ChatDictationState(), controller.state.value)
        assertFalse(controller.captureBusy.value)

        visible = true
        controller.selectStreaming()
        controller.start(LOCAL_STREAMING) { visible }
        runCurrent()
        second.emit(batch())
        second.close()
        runCurrent()
        assertTrue(controller.state.value.canAdd)
        visible = false
        controller.addToDraft { _, _, _ -> error("not the current page") }
        assertEquals(ChatDictationState(), controller.state.value)
    }

    private fun batch() = Event.Completed(listOf(
        SpeechInputEvent.Final(0, "  first  ", LOCAL_QWEN), SpeechInputEvent.Final(1, "second", LOCAL_QWEN),
    ))

    @Test fun `streaming shows preparing until the capture reports that it is recording`() = runTest {
        val capture = FakeCapture().also { it.started = CompletableDeferred() }
        val controller = ChatDictationController(source { capture }, backgroundScope)
        controller.selectStreaming()
        controller.start(LOCAL_STREAMING)
        runCurrent()
        assertEquals(ChatDictationState(route = LOCAL_STREAMING, phase = Phase.LISTENING, preparing = true), controller.state.value)
        capture.emit(Event.SessionDraft("early preview"))
        assertTrue(controller.state.value.preparing)
        capture.started!!.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.preparing)
        assertEquals(Phase.LISTENING, controller.state.value.phase)
        assertEquals("early preview", controller.state.value.partial)
    }

    @Test fun `a capture that fails before recording never leaves preparing set`() = runTest {
        val capture = FakeCapture().also { it.started = CompletableDeferred() }
        val controller = ChatDictationController(source { capture }, backgroundScope)
        controller.selectStreaming()
        controller.start(LOCAL_STREAMING)
        runCurrent()
        assertTrue(controller.state.value.preparing)
        capture.emit(Event.Failed("streaming_assets_not_ready"))
        capture.close()
        runCurrent()
        assertEquals(ChatDictationState(route = LOCAL_STREAMING, phase = Phase.FAILED, failure = "streaming_assets_not_ready"),
            controller.state.value)
    }

    @Test fun `a capture that does not report readiness is never shown as preparing`() = runTest {
        val capture = FakeCapture()
        val controller = ChatDictationController(source { capture }, backgroundScope)
        controller.selectStreaming()
        controller.start(LOCAL_STREAMING)
        runCurrent()
        assertEquals(ChatDictationState(route = LOCAL_STREAMING, phase = Phase.LISTENING), controller.state.value)
    }

    private fun source(start: () -> ChatStreamingDictationSource.Capture) = ChatDictationSource(
        FakeSingleEngine(), streamingSource = ChatStreamingDictationSource { start() },
    ) { error("streaming must not enter the system microphone wrapper") }

    private class FakeSingleEngine : SpeechInputEngine {
        var starts = 0
        override fun start(): SpeechInputEngine.Capture {
            starts++
            return object : SpeechInputEngine.Capture {
                override val events = emptyFlow<SpeechInputEvent>()
                override suspend fun stop() = Unit
                override suspend fun cancel() = Unit
            }
        }
    }

    /** Retains a collector to simulate events already queued before cancellation. */
    private class FakeCapture(private val cleanup: CompletableDeferred<Unit>? = null) : ChatStreamingDictationSource.Capture {
        private var listener: FlowCollector<Event>? = null
        private val closed = CompletableDeferred<Unit>()
        override val events = object : Flow<Event> {
            override suspend fun collect(collector: FlowCollector<Event>) {
                listener = collector
                closed.await()
            }
        }
        var started: CompletableDeferred<Unit>? = null
        override val recordingStarted: kotlinx.coroutines.Deferred<Unit>? get() = started
        var stops = 0
        var cancels = 0
        fun close() { closed.complete(Unit) }
        suspend fun emit(event: Event) = checkNotNull(listener).emit(event)
        override suspend fun stop() { stops++ }
        override suspend fun cancel() { cancels++; cleanup?.await() }
    }
}
