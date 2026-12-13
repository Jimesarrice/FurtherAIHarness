package dev.aiharness.device.speech

import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_QWEN
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_STREAMING
import dev.aiharness.device.speech.LocalTwoPassPcmPipeline.FinalSentence
import dev.aiharness.device.speech.LocalTwoPassPcmPipeline.Result
import dev.aiharness.device.speech.SileroVadSegmenter.Boundary
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Draft
import dev.aiharness.feature.chat.ChatStreamingDictationSource.Event
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class LocalTwoPassChatDictationAdapterTest {
    @Test fun `keeps whole drafts and Qwen sentence batch separate and relays stop`() = runTest {
        val paused = CompletableDeferred<Unit>()
        val allowDrain = CompletableDeferred<Unit>()
        val engine = LocalTwoPassSpeechCapture(
            platform = NeverOpenPlatform,
            captureAllowed = { true }, verifiedAssetsReady = { true },
            withIdleMicrophone = { error("fake driver never starts PCM capture") },
            runPipeline = { next, draft, input ->
                draft(Draft("whole provisional"))
                draft(Draft("replacement"))
                paused.complete(Unit)
                allowDrain.await()
                input.start() // Already stopped; no mic lock or PCM open, but normal EOF is delivered.
                assertEquals(null, next())
                draft(Draft(""))
                Result.Completed(listOf(
                    FinalSentence(0, Boundary(0, 2), "first"),
                    FinalSentence(1, Boundary(3, 8), "second"),
                ))
            },
            worker = StandardTestDispatcher(testScheduler), nowMs = { error("no audio capture") },
        )
        val active = engine.asChatStreamingDictationSource(StandardTestDispatcher(testScheduler)).start { true }
        val received = mutableListOf<Event>()
        val task = async { active.events.toList(received) }
        paused.await()
        runCurrent()
        assertFalse(task.isCompleted)
        assertEquals(listOf("whole provisional", "replacement"), received.map {
            assertIs<Event.SessionDraft>(it).also { draft -> assertEquals(LOCAL_STREAMING, draft.route) }.text
        })
        active.stop()
        allowDrain.complete(Unit)
        assertEquals(4, task.await().size)
        assertEquals("", assertIs<Event.SessionDraft>(received[2]).text)
        assertEquals(Event.Completed(listOf(
            SpeechInputEvent.Final(0, "first", LOCAL_QWEN), SpeechInputEvent.Final(1, "second", LOCAL_QWEN),
        )), received.last())
    }

    @Test fun `publishes one Zipformer final only after clean capture EOF`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val drain = CompletableDeferred<Unit>()
        val engine = LocalTwoPassSpeechCapture(
            platform = NeverOpenPlatform,
            captureAllowed = { true }, verifiedAssetsReady = { true },
            withIdleMicrophone = { error("Already stopped; do not open audio") },
            runPipeline = streamingOnlyPipeline { rate, channels, next, _, input ->
                assertEquals(16_000, rate)
                assertEquals(1, channels)
                entered.complete(Unit)
                drain.await()
                input.start()
                assertEquals(null, next())
                LocalStreamingPcmPipeline.FinishedResult.Completed("zipformer final")
            },
            worker = StandardTestDispatcher(testScheduler), nowMs = { error("no audio capture") },
        )
        val capture = engine.asChatStreamingDictationSource(StandardTestDispatcher(testScheduler)).start { true }
        val task = async { capture.events.toList() }
        entered.await()
        capture.stop()
        drain.complete(Unit)
        assertEquals(listOf(Event.Completed(listOf(SpeechInputEvent.Final(0, "zipformer final", LOCAL_STREAMING)))), task.await())
    }

    @Test fun `relays a distinct Zipformer finalization failure without a transcript`() = runTest {
        val engine = LocalTwoPassSpeechCapture(
            platform = NeverOpenPlatform,
            captureAllowed = { true }, verifiedAssetsReady = { true },
            withIdleMicrophone = { error("fake driver never starts PCM capture") },
            runPipeline = streamingOnlyPipeline { _, _, _, _, _ ->
                LocalStreamingPcmPipeline.FinishedResult.FinalizationFailed(
                    ZipformerStreamingDecoder.FinishResult.Failure.DECODE_LIMIT,
                )
            },
            worker = StandardTestDispatcher(testScheduler), nowMs = { error("no audio capture") },
        )
        val received = engine.asChatStreamingDictationSource(StandardTestDispatcher(testScheduler)).start { true }.events.toList()
        assertEquals(listOf(Event.Failed("streaming_only_finalization_decode_limit")), received)
    }

    @Test fun `preserves stable second pass failure without a batch`() = runTest {
        val engine = LocalTwoPassSpeechCapture(
            platform = NeverOpenPlatform,
            captureAllowed = { true }, verifiedAssetsReady = { true },
            withIdleMicrophone = { error("fake driver never starts PCM capture") },
            runPipeline = { _, draft, _ ->
                draft(Draft("discard this"))
                Result.FinalizationFailed(1, Qwen3AsrShortDecoder.FailureReason.DECODE_FAILED)
            },
            worker = StandardTestDispatcher(testScheduler), nowMs = { error("no audio capture") },
        )
        val received = engine.asChatStreamingDictationSource(StandardTestDispatcher(testScheduler)).start { true }.events.toList()
        assertEquals(2, received.size)
        assertEquals("discard this", assertIs<Event.SessionDraft>(received.first()).text)
        assertEquals(Event.Failed("finalization_decode_failed"), received.last())
    }

    @Test fun `stop and cancel before collecting do not enter backend`() = runTest {
        val source = LocalTwoPassSpeechCapture(
            platform = NeverOpenPlatform,
            captureAllowed = { error("must not check when stopped or cancelled before collection") },
            verifiedAssetsReady = { error("must not check assets") },
            withIdleMicrophone = { error("must not reserve") },
            runPipeline = { _, _, _ -> error("must not decode") },
            worker = StandardTestDispatcher(testScheduler), nowMs = { error("no audio capture") },
        ).asChatStreamingDictationSource(StandardTestDispatcher(testScheduler))
        val stopped = source.start { true }
        stopped.stop()
        assertEquals(listOf(Event.Completed(emptyList())), stopped.events.toList())
        val cancelled = source.start { true }
        cancelled.cancel()
        assertEquals(emptyList(), cancelled.events.toList())
    }

    private object NeverOpenPlatform : Qwen3AsrPcmPlatform {
        override fun hasRecordAudioPermission() = true // In-memory precondition, not an Android permission call.
        override fun open(): Qwen3AsrPcmPlatform.Recorder = error("must never open a recorder")
    }
}
