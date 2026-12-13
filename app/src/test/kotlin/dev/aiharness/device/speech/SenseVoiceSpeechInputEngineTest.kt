package dev.aiharness.device.speech

import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class SenseVoiceSpeechInputEngineTest {
    @Test fun onlyExplicitStopTranscribesAndFinalizesAfterRelease() = runTest {
        val fixture = Fixture(testScheduler)
        val capture = fixture.engine.start()
        val observed = async { capture.events.toList() }
        runCurrent()
        assertEquals(listOf("open"), fixture.calls)
        capture.stop()
        assertEquals(listOf(SpeechInputEvent.Final(0, "synthetic", SpeechInputRoute.LOCAL_SENSEVOICE),
            SpeechInputEvent.Completed), observed.await())
        assertEquals(listOf("open", "close", "unlock", "decode"), fixture.calls)
    }

    @Test fun limitIsNotConsentAndMissingAssetsDoNotOpenRecorder() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.assetsReady = false
        assertEquals(listOf(SpeechInputEvent.Failed("sensevoice_assets_not_ready")), fixture.engine.start().events.toList())
        assertEquals(emptyList(), fixture.calls)
        fixture.assetsReady = true
        fixture.readFull = true
        assertEquals(listOf(SpeechInputEvent.Failed("capture_timeout")), fixture.engine.start().events.toList())
        assertEquals(listOf("open", "close", "unlock"), fixture.calls)
    }

    @Test fun cancelDuringDecodeDoesNotPublishEvenAfterDecodeReturns() = runTest {
        val fixture = Fixture(testScheduler)
        val nativeEntered = CompletableDeferred<Unit>()
        val nativeExit = CompletableDeferred<Unit>()
        fixture.decode = {
            withContext(NonCancellable) { nativeEntered.complete(Unit); nativeExit.await(); "late" }
        }
        val capture = fixture.engine.start()
        val observed = mutableListOf<SpeechInputEvent>()
        val collection = launch { capture.events.toList(observed) }
        runCurrent()
        capture.stop()
        nativeEntered.await()
        capture.cancel()
        runCurrent()
        assertFalse(collection.isCompleted)
        nativeExit.complete(Unit)
        collection.join()
        assertTrue(observed.isEmpty())
        assertTrue(fixture.decoded.all { it == 0.toShort() })
    }

    @Test fun segmentationMergesOnlyCloseShortRangesAndPreservesOriginalOffsetsAndStreamLimit() = runTest {
        val boundaries = listOf(range(16_000, 20_000), range(24_000, 40_000), range(50_000, 550_000))
        val sizes = mutableListOf<Int>()
        val buffers = mutableListOf<FloatArray>()
        val segments = SenseVoiceDecoder.decodeRanges(ShortArray(550_000) { 1024 }, boundaries,
            object : SenseVoiceDecoder.Recognizer {
                override fun decode(samples: FloatArray): String {
                    assertEquals(0.03125f, samples.first())
                    buffers += samples
                    sizes += samples.size
                    return "  piece ${sizes.size}  "
                }
                override fun close() = Unit
            })
        assertEquals(listOf(24_000, 480_000, 20_000), sizes)
        assertEquals(listOf(1_000L, 3_125L, 33_125L), segments.map { it.startMs })
        assertEquals(listOf(2_500L, 33_125L, 34_375L), segments.map { it.endMs })
        assertEquals(listOf("piece 1", "piece 2", "piece 3"), segments.map { it.text })
        assertTrue(buffers.all { buffer -> buffer.all { it == 0f } })
    }

    private fun range(start: Int, end: Int) = SileroVadSegmenter.Boundary(start, end)

    private class Fixture(scheduler: TestCoroutineScheduler) : Qwen3AsrPcmPlatform {
        val calls = mutableListOf<String>()
        var assetsReady = true
        var readFull = false
        var decode: suspend () -> String = { "synthetic" }
        lateinit var decoded: ShortArray
        val engine = SenseVoiceSpeechInputEngine(this, { assetsReady }, { action ->
            try { action(); true } finally { calls += "unlock" }
        }, { pcm ->
            assertEquals(listOf("open", "close", "unlock"), calls)
            assertContentEquals(shortArrayOf(1024), pcm)
            calls += "decode"
            decoded = pcm
            decode()
        }, StandardTestDispatcher(scheduler), { scheduler.currentTime })

        override fun hasRecordAudioPermission() = true
        override fun open(): Qwen3AsrPcmPlatform.Recorder {
            calls += "open"
            return object : Qwen3AsrPcmPlatform.Recorder {
                override fun start() = Unit
                override fun read(pcm: ShortArray, offset: Int, count: Int): Int = when {
                    readFull -> count
                    offset == 0 -> { pcm[0] = 1024; 1 }
                    else -> 0
                }
                override fun close() { calls += "close" }
            }
        }
    }
}
