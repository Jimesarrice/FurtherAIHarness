package dev.aiharness.device

import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.speech.Qwen3AsrModelFiles
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Reading
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Recognizer
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Stream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PreparedMeetingRecognitionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun usesOnlySuppliedModelsAndSamplesWithLegacyClippingAndOverlapButNoSpeakerIdentity() = runTest {
        val root = temp.newFolder()
        val models = models(root)
        for (file in listOf(models.qwen.convFrontend, models.qwen.encoder, models.qwen.decoder,
            File(models.qwen.tokenizer, "merges.txt"), File(models.qwen.tokenizer, "vocab.json"),
            File(models.qwen.tokenizer, "tokenizer_config.json"), models.segmentation, models.embedding)) {
            file.parentFile!!.mkdirs()
            file.writeText("synthetic ${file.name}")
        }
        File(root, "meeting.json").writeText("{\"voices\":[[0.3,0.4]]}")
        fun snapshot() = root.walkTopDown().filter(File::isFile).associate { it.path to it.readText() }
        val before = snapshot()
        val f = Fixture().apply {
            turns = arrayOf(turn(-0.2f, 0.2f), turn(0.5f, 1.5f), turn(0.75f, 1.0f), turn(7f, 7.125f), turn(9.5f, 10.25f))
            answer = { Reading("  合成短句$it  ", 4) }
        }
        val pcm = ShortArray(160_000).apply {
            this[0] = Short.MIN_VALUE
            this[1] = Short.MAX_VALUE
            this[8_000] = 24
            this[lastIndex] = -1
        }
        val original = pcm.copyOf()
        val result = PreparedMeetingRecognition(f, StandardTestDispatcher(testScheduler)).transcribeLocal(pcm, models)
        assertSame(models, f.suppliedSegmenterModels)
        assertSame(models.qwen, f.suppliedQwenFiles)
        assertEquals(listOf(
            MeetingUtterance(0, 200, UNKNOWN, "合成短句1"),
            MeetingUtterance(500, 1500, OVERLAP, "合成短句2"),
            MeetingUtterance(750, 1000, OVERLAP, "合成短句3"),
            MeetingUtterance(9500, 10000, UNKNOWN, "合成短句4"),
        ), result)
        assertEquals(listOf(3200, 16000, 4000, 8000), f.accepted.map { it.size })
        assertEquals(-1f, f.accepted[0].first())
        assertEquals(32767f / 32768f, f.accepted[0][1])
        assertEquals(24f / 32768f, f.accepted[1].first())
        assertEquals(-1f / 32768f, f.accepted.last().last())
        assertEquals(segmentCalls + "open recognizer" + List(4) { streamCalls }.flatten() + "close recognizer", f.calls)
        assertContentEquals(original, pcm)
        assertTrue(f.buffers.all { buffer -> buffer.all { it == 0f } })
        assertEquals(before, snapshot())
    }

    @Test fun rejectsEmptyAndOversizedPcmWithoutOpeningAHandle() = runTest {
        val f = Fixture()
        val recognizer = PreparedMeetingRecognition(f, StandardTestDispatcher(testScheduler))
        val models = models()
        for (length in listOf(0, 160_001)) assertFailsWith<IllegalArgumentException> {
            recognizer.transcribeLocal(ShortArray(length), models)
        }
        assertTrue(f.calls.isEmpty())
    }

    @Test fun allZeroTooShortNoTurnsAndBlankSpeechReturnEmptyWithoutFallback() = runTest {
        val f = Fixture()
        val recognizer = PreparedMeetingRecognition(f, StandardTestDispatcher(testScheduler))
        val models = models()
        assertTrue(recognizer.transcribeLocal(ShortArray(160_000), models).isEmpty())
        assertTrue(recognizer.transcribeLocal(ShortArray(3199) { 1 }, models).isEmpty())
        assertTrue(f.calls.isEmpty())
        f.turns = emptyArray()
        assertTrue(recognizer.transcribeLocal(pcm(), models).isEmpty())
        assertEquals(segmentCalls, f.calls)
        f.calls.clear()
        f.turns = arrayOf(turn(0f, 3199f / 16000f))
        assertTrue(recognizer.transcribeLocal(pcm(), models).isEmpty())
        assertEquals(segmentCalls, f.calls)
        f.calls.clear()
        f.turns = arrayOf(turn(0f, 0.2f))
        f.answer = { Reading(" \t\n ", 0) }
        assertTrue(recognizer.transcribeLocal(pcm(), models).isEmpty())
        assertEquals(allCalls, f.calls)
    }

    @Test fun malformedSegmentationFailsClosedBeforeAsrEvenAfterAValidTurn() = runTest {
        val malformed = listOf(
            arrayOf(turn(0.1f, 0.6f), turn(Float.NaN, 1f)),
            arrayOf(turn(0.1f, Float.POSITIVE_INFINITY)), arrayOf(turn(0.6f, 0.1f)),
            arrayOf(turn(0.6f, 0.6f)), Array(65) { turn(0f, 1f) },
        )
        for (turns in malformed) {
            val f = Fixture().apply { this.turns = turns }
            assertFailsWith<IllegalStateException> {
                PreparedMeetingRecognition(f, StandardTestDispatcher(testScheduler)).transcribeLocal(pcm(), models())
            }
            assertEquals(segmentCalls, f.calls)
        }
    }

    @Test fun malformedOrRepetitiveAsrFailsEntireChunkWithoutAnyRetryOrPartialResult() = runTest {
        for (reading in listOf(Reading("坏\u0000值", 2), Reading("坏\uD800", 2), Reading("坏值", -1),
            Reading("达到上限", 255), Reading("循环".repeat(12), 24), Reading("x".repeat(2049), 1))) {
            val f = Fixture().apply {
                turns = arrayOf(turn(0f, 0.25f), turn(0.5f, 1f))
                answer = { if (it == 1) Reading("合成首句", 4) else reading }
            }
            assertFailsWith<IllegalStateException> {
                PreparedMeetingRecognition(f, StandardTestDispatcher(testScheduler)).transcribeLocal(pcm(), models())
            }
            assertEquals(segmentCalls + "open recognizer" + streamCalls + streamCalls + "close recognizer", f.calls)
            assertTrue(f.buffers.all { buffer -> buffer.all { it == 0f } })
        }
    }

    @Test fun aggregateOutputBoundDoesNotDependOnlyOnPerUtteranceLimit() = runTest {
        val f = Fixture().apply {
            turns = Array(25) { turn(0f, 1f) }
            val notRepetitive = (0 until 2048).map { (0x4e00 + it).toChar() }.joinToString("")
            answer = { Reading(notRepetitive, 100) }
        }
        assertFailsWith<IllegalStateException> {
            PreparedMeetingRecognition(f, StandardTestDispatcher(testScheduler)).transcribeLocal(pcm(), models())
        }
        assertEquals(segmentCalls + "open recognizer" + List(25) { streamCalls }.flatten() + "close recognizer", f.calls)
    }

    @Test fun releasesEveryOpenedHandleExactlyOnceOnPartialOpenFailuresAndCleanupFailure() = runTest {
        val cases = listOf(
            setOf("open segmenter") to listOf("open segmenter"),
            setOf("segment") to segmentCalls,
            setOf("open recognizer") to segmentCalls + "open recognizer",
            setOf("stream") to segmentCalls + listOf("open recognizer", "stream", "close recognizer"),
            setOf("decode", "close stream") to allCalls.filterNot { it == "result" },
            setOf("close recognizer") to allCalls,
        )
        for ((failures, expected) in cases) {
            val f = Fixture().apply {
                onCall = { if (it in failures) error("synthetic handle failure: $it") }
            }
            assertFailsWith<IllegalStateException> {
                PreparedMeetingRecognition(f, StandardTestDispatcher(testScheduler)).transcribeLocal(pcm(), models())
            }
            assertEquals(expected, f.calls)
            assertTrue(f.buffers.all { buffer -> buffer.all { it == 0f } })
        }
        val f = Fixture().apply { onCall = { if (it == "open recognizer") throw UnsatisfiedLinkError("fixture detail") } }
        val failure = assertFailsWith<IllegalStateException> {
            PreparedMeetingRecognition(f, StandardTestDispatcher(testScheduler)).transcribeLocal(pcm(), models())
        }
        assertFalse(failure.message.orEmpty().contains("fixture detail"))
        assertEquals(segmentCalls + "open recognizer", f.calls)
    }

    @Test fun cancellationDuringHandleCreationClosesWhatActuallyReturned() = runTest {
        val cases = listOf(
            "open segmenter" to listOf("open segmenter", "close segmenter"),
            "open recognizer" to segmentCalls + listOf("open recognizer", "close recognizer"),
            "stream" to segmentCalls + listOf("open recognizer", "stream", "close stream", "close recognizer"),
        )
        for ((cancelAt, expected) in cases) {
            val f = Fixture()
            val decoder = PreparedMeetingRecognition(f, StandardTestDispatcher(testScheduler))
            val task = async {
                val job = currentCoroutineContext().job
                f.onCall = { if (it == cancelAt) job.cancel() }
                decoder.transcribeLocal(pcm(), models())
                error("Cancelled call returned an utterance list")
            }
            assertFailsWith<CancellationException> { task.await() }
            assertEquals(expected, f.calls)
        }
    }

    @Test fun cancelledBlockingNativeResultKeepsLeaseAndHandlesUntilReturnAndPublishesNothing() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val callerThread = Thread.currentThread()
        val f = Fixture().apply {
            onCall = {
                assertNotSame(callerThread, Thread.currentThread(), it)
                if (it == "result") {
                    entered.complete(Unit)
                    check(unblock.await(10, TimeUnit.SECONDS))
                }
            }
        }
        var returned = false
        val task = async {
            checkNotNull(LocalInferenceGuard.tryWithDeferredExclusive {
                PreparedMeetingRecognition(f).transcribeLocal(pcm(), models())
                returned = true
            })
        }
        try {
            withTimeout(5_000) { entered.await() }
            task.cancel()
            assertFalse(task.isCompleted)
            assertNull(LocalInferenceGuard.tryWithDeferredExclusive { Unit })
            // Fixture is blocked inside its result call, before either handle is released.
            assertEquals(allCalls.dropLast(2), f.calls)
        } finally {
            unblock.countDown()
            task.join()
        }
        assertFailsWith<CancellationException> { task.await() }
        assertFalse(returned)
        assertEquals(allCalls, f.calls)
        assertTrue(f.buffers.all { buffer -> buffer.all { it == 0f } })
        assertEquals(Unit, LocalInferenceGuard.tryWithDeferredExclusive { Unit })
    }

    private class Fixture : PreparedMeetingRecognition.Factory {
        var suppliedSegmenterModels: PreparedMeetingModels? = null
        var suppliedQwenFiles: Qwen3AsrModelFiles? = null
        var turns = arrayOf(turn(0f, 1f))
        var answer = { _: Int -> Reading("合成短句", 4) }
        var onCall: (String) -> Unit = {}
        val calls = mutableListOf<String>()
        val accepted = mutableListOf<FloatArray>()
        val buffers = mutableListOf<FloatArray>()

        private fun record(name: String) { calls += name; onCall(name) }

        override fun openSegmenter(models: PreparedMeetingModels): PreparedMeetingRecognition.Segmenter {
            suppliedSegmenterModels = models
            record("open segmenter")
            return object : PreparedMeetingRecognition.Segmenter {
                override fun process(samples: FloatArray): Array<OfflineSpeakerDiarizationSegment> {
                    buffers += samples
                    record("segment")
                    return turns
                }
                override fun close() = record("close segmenter")
            }
        }

        override fun openRecognizer(files: Qwen3AsrModelFiles): Recognizer {
            suppliedQwenFiles = files
            record("open recognizer")
            return object : Recognizer {
                override fun createStream(): Stream {
                    record("stream")
                    return object : Stream {
                        override fun acceptWaveform(samples: FloatArray) {
                            accepted += samples.copyOf()
                            buffers += samples
                            record("accept")
                        }
                        override fun decode() = record("decode")
                        override fun result(): Reading {
                            record("result")
                            return answer(accepted.size)
                        }
                        override fun close() = record("close stream")
                    }
                }
                override fun close() = record("close recognizer")
            }
        }
    }

    private companion object {
        const val UNKNOWN = "说话人未确定"
        const val OVERLAP = "$UNKNOWN（重叠发言，需核对）"
        val segmentCalls = listOf("open segmenter", "segment", "close segmenter")
        val streamCalls = listOf("stream", "accept", "decode", "result", "close stream")
        val allCalls = segmentCalls + "open recognizer" + streamCalls + "close recognizer"
        fun models(root: File = File("unused-fixture-root")) = PreparedMeetingModels(
            checkNotNull(Qwen3AsrModelFiles.resolve { File(root, "supplied/$it") }),
            File(root, "alternate-segmentation.onnx"), File(root, "alternate-embedding.onnx"),
        )
        fun pcm() = ShortArray(16_000) { 1 }
        fun turn(start: Float, end: Float) = OfflineSpeakerDiarizationSegment(start, end, 7)
    }
}
