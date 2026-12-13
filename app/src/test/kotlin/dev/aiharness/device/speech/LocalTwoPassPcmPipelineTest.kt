package dev.aiharness.device.speech

import com.k2fsa.sherpa.onnx.SpeechSegment
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.speech.LocalStreamingPcmPipeline.Result.Failure
import dev.aiharness.device.speech.LocalTwoPassPcmPipeline.Result
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.FailureReason
import dev.aiharness.device.speech.SileroVadSegmenter.Boundary
import dev.aiharness.device.speech.ZipformerStreamingDecoder.Draft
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
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalTwoPassPcmPipelineTest {
    @Test fun earlyReplacingDraftsAndExactSentenceSlicesFromReusedChunks() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler), listOf(11 to 560, 599 to 90))
        val source = ShortArray(620) { (it * 13 - 4000).toShort() }
        val borrowed = ShortArray(310)
        val atDraft = CompletableDeferred<Unit>()
        val resumeDraft = CompletableDeferred<Unit>()
        var pulls = 0
        val drafts = mutableListOf<String>()
        val task = async {
            f.pipeline.run(16_000, 1, nextChunk = {
                when (++pulls) {
                    1 -> source.copyInto(borrowed, endIndex = 310)
                    2 -> {
                        assertContentEquals(source.copyOfRange(0, 310), borrowed)
                        source.copyInto(borrowed, startIndex = 310)
                    }
                    3 -> {
                        assertContentEquals(source.copyOfRange(310, 620), borrowed)
                        borrowed.fill(Short.MIN_VALUE) // Reuse is allowed even on the EOF pull.
                        null
                    }
                    else -> error("unexpected pull")
                }
            }, onDraft = {
                assertEquals(SpeechInputRoute.LOCAL_STREAMING, it.route)
                assertTrue(LocalInferenceGuard.meetingActive)
                assertTrue(f.slices.isEmpty())
                drafts += it.text
                if (drafts.size == 1) {
                    atDraft.complete(Unit)
                    resumeDraft.await()
                }
            })
        }
        atDraft.await()
        assertEquals(1, pulls)
        assertEquals(listOf("whole draft 1"), drafts)
        assertFalse(task.isCompleted)
        resumeDraft.complete(Unit)

        val batch = assertIs<Result.Completed>(task.await())
        assertEquals(listOf("whole draft 1", ""), drafts)
        assertEquals(listOf(0, 1), batch.sentences.map { it.sentenceIndex })
        assertEquals(listOf(Boundary(11, 571), Boundary(599, 620)), batch.sentences.map { it.boundary })
        assertEquals(listOf("final sentence 1", "final sentence 2"), batch.sentences.map { it.text })
        assertTrue(batch.sentences.all { it.route == SpeechInputRoute.LOCAL_QWEN })
        assertFalse(batch.toString().contains("final sentence"))
        // Neither VAD padding nor its float payload is part of the short decoder's input.
        assertContentEquals(source.copyOfRange(11, 571), f.pcmSeen[0])
        assertContentEquals(source.copyOfRange(599, 620), f.pcmSeen[1])
        assertTrue(borrowed.all { it == Short.MIN_VALUE })
        assertEquals(listOf("vad", "zip stream", "zip recognizer", "qwen stream", "qwen recognizer",
            "qwen stream", "qwen recognizer"), f.closed)
        assertEquals(3, f.unloads)
        f.assertClean()
    }

    @Test fun validSilenceReturnsNoFinalsAndDoesNotCheckQwenAssets() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        val borrowed = ShortArray(241) { 7 }
        assertEquals(Result.Completed(emptyList()), f.run(listOf(borrowed)))
        assertTrue(borrowed.all { it == 7.toShort() })
        f.assertNoQwen()
        f.assertClean()
    }

    @Test fun invalidInputAndSessionOverflowPreserveSp10Limits() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        assertEquals(Result.StreamingFailed(Failure.INVALID_PCM_FORMAT), f.pipeline.run(48_000, 1, { error("pulled") }, {}))
        assertEquals(Result.StreamingFailed(Failure.INVALID_PCM_FORMAT), f.pipeline.run(16_000, 2, { error("pulled") }, {}))
        assertEquals(Result.StreamingFailed(Failure.EMPTY_PCM), f.run(emptyList()))
        assertEquals(Result.StreamingFailed(Failure.EMPTY_CHUNK), f.run(listOf(ShortArray(0))))
        assertEquals(Result.StreamingFailed(Failure.CHUNK_TOO_LONG), f.run(listOf(ShortArray(8_001))))
        assertTrue(f.retention.isEmpty())
        val fullChunk = ShortArray(8_000) { -17 }
        val limit = List(60) { fullChunk }
        assertEquals(Result.Completed(emptyList()), f.run(limit))
        assertEquals(Result.StreamingFailed(Failure.SESSION_TOO_LONG), f.run(limit + shortArrayOf(1)))
        assertEquals(2, f.retention.size)
        assertTrue(f.retention.all { it.size == 480_000 })
        assertTrue(fullChunk.all { it == (-17).toShort() })
        f.assertNoQwen()
        f.assertClean()
    }

    @Test fun rejectsMalformedVadOffsetsWithoutStartingQwenEvenAfterAValidBoundary() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        for ((start, length) in listOf(-1 to 5, 9 to 1, 10 to 0, 512 to 1, 500 to 13, Int.MAX_VALUE to 2)) {
            val f = Fixture(worker, listOf(0 to 10, start to length))
            assertEquals(Result.StreamingFailed(Failure.VAD_FAILED), f.run(listOf(ShortArray(511) { 61 })))
            f.assertNoQwen()
            f.assertClean()
        }
    }

    @Test fun rejectsOverlongSourceSentenceWithoutTruncatingSplittingOrDecodingEarlierSentences() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler), listOf(0 to 5, 7 to 160_001))
        assertEquals(Result.SentenceTooLong(1), f.run(List(21) { ShortArray(8_000) { 9 } }))
        f.assertNoQwen()
        f.assertClean()
    }

    @Test fun acceptsExactQwenLimitWithoutCombiningAdjacentSentences() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler), listOf(0 to 160_000, 160_000 to 1))
        val chunks = List(20) { ShortArray(8_000) { -33 } } + shortArrayOf(83)
        val batch = assertIs<Result.Completed>(f.run(chunks))
        assertEquals(listOf(Boundary(0, 160_000), Boundary(160_000, 160_001)), batch.sentences.map { it.boundary })
        assertEquals(listOf(160_000, 1), f.pcmSeen.map { it.size })
        assertTrue(f.pcmSeen[0].all { it == (-33).toShort() })
        assertContentEquals(shortArrayOf(83), f.pcmSeen[1])
        f.assertClean()
    }

    @Test fun failureOnSecondQwenSentenceReturnsNoPartialFinalsAndStopsTheBatch() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler), listOf(0 to 10, 10 to 11, 22 to 5))
        f.onQwenResult = { if (it == 2) throw UnsatisfiedLinkError("private backend details") }
        val drafts = mutableListOf<String>()
        val result = f.run(listOf(ShortArray(33) { 27 })) { drafts += it.text }
        assertEquals(Result.FinalizationFailed(1, FailureReason.DECODE_FAILED), result)
        assertEquals(listOf("whole draft 1"), drafts) // Already entered; the host must clear it.
        assertEquals(2, f.qwenReadyCalls)
        assertEquals(2, f.closed.count { it == "qwen recognizer" })
        f.assertClean()
    }

    @Test fun cancelledWhilePullingClearsRetainedPcmAndDoesNotStartQwen() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler), listOf(0 to 10))
        val borrowed = ShortArray(100) { 25 }
        val waitingForInput = CompletableDeferred<Unit>()
        var pulls = 0
        var returned = false
        val task = async {
            f.pipeline.run(16_000, 1, nextChunk = {
                if (++pulls == 1) borrowed else {
                    waitingForInput.complete(Unit)
                    awaitCancellation()
                }
            }, onDraft = {})
            returned = true
        }
        waitingForInput.await()
        assertContentEquals(borrowed, f.retention.single().copyOfRange(0, borrowed.size))
        task.cancel()
        assertFailsWith<CancellationException> { task.await() }
        assertFalse(returned)
        assertEquals(listOf("vad", "zip stream", "zip recognizer"), f.closed)
        assertTrue(borrowed.all { it == 25.toShort() })
        f.assertNoQwen()
        f.assertClean()
    }

    @Test fun cancellationOnSecondQwenResultClearsBothPcmOwnersAndDoesNotReturnLateBatch() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler), listOf(0 to 5, 6 to 5, 12 to 5))
        var returned = false
        val task = async {
            val job = currentCoroutineContext().job
            f.onQwenResult = { if (it == 2) job.cancel() }
            f.run(listOf(ShortArray(20) { -27 }))
            returned = true
        }
        assertFailsWith<CancellationException> { task.await() }
        assertEquals(2, f.qwenReadyCalls)
        assertEquals(2, f.closed.count { it == "qwen recognizer" })
        assertFalse(returned)
        f.assertClean()
    }

    private class Fixture(worker: CoroutineDispatcher, tail: List<Pair<Int, Int>> = emptyList()) {
        val retention = mutableListOf<ShortArray>()
        val slices = mutableListOf<ShortArray>()
        val pcmSeen = mutableListOf<ShortArray>()
        private val qwenFloats = mutableListOf<FloatArray>()
        val closed = mutableListOf<String>()
        var qwenReadyCalls = 0
            private set
        var unloads = 0
            private set
        var onQwenResult: (Int) -> Unit = {}

        private fun close(name: String) {
            assertTrue(LocalInferenceGuard.meetingActive, name)
            closed += name
        }

        private val streaming = LocalStreamingPcmPipeline(
            ZipformerStreamingDecoder({ true }, { zipRecognizer() }, { error("unexpected nested unload") }, worker),
            SileroVadSegmenter({ true }, { detector(tail) }, { error("unexpected nested unload") }, worker),
            { unloads++ }, worker,
        )
        private val qwen = Qwen3AsrShortDecoder(
            assetsReady = { assertTrue(LocalInferenceGuard.meetingActive); qwenReadyCalls++; true },
            openRecognizer = { qwenRecognizer(qwenReadyCalls) },
            unloadIdleChat = { unloads++ }, worker = worker,
        )
        val pipeline = LocalTwoPassPcmPipeline(streaming, decodeSentence = { pcm, hz, channels ->
            assertFalse(LocalInferenceGuard.meetingActive)
            assertTrue(closed.containsAll(listOf("vad", "zip stream", "zip recognizer")))
            assertTrue(slices.all { previous -> previous.all { it == 0.toShort() } })
            assertEquals(16_000, hz)
            assertEquals(1, channels)
            slices += pcm
            pcmSeen += pcm.copyOf()
            val result = qwen.decode(pcm, hz, channels)
            assertFalse(LocalInferenceGuard.meetingActive)
            result
        }, allocateRetention = { ShortArray(it).also { pcm -> retention += pcm } })

        suspend fun run(chunks: List<ShortArray>, onDraft: suspend (Draft) -> Unit = {}): Result {
            val iterator = chunks.iterator()
            return pipeline.run(16_000, 1, { if (iterator.hasNext()) iterator.next() else null }, onDraft)
        }

        fun assertNoQwen() {
            assertTrue(slices.isEmpty())
            assertEquals(0, qwenReadyCalls)
        }

        fun assertClean() {
            assertFalse(LocalInferenceGuard.meetingActive)
            for (pcm in retention + slices) assertTrue(pcm.all { it == 0.toShort() })
            assertTrue(qwenFloats.all { pcm -> pcm.all { it == 0f } })
        }

        private fun zipRecognizer() = object : ZipformerStreamingDecoder.Recognizer {
            override fun createStream() = object : ZipformerStreamingDecoder.Stream {
                private var chunk = 0
                private var ready = false
                override fun acceptWaveform(samples: FloatArray) { chunk++; ready = true }
                override fun inputFinished(): Unit = throw AssertionError("Two-pass must not finish Zipformer")
                override fun isReady() = ready
                override fun decode() { ready = false }
                override fun result() = if (chunk == 1) "whole draft 1" else ""
                override fun close() = close("zip stream")
            }
            override fun close() = close("zip recognizer")
        }

        private fun detector(tail: List<Pair<Int, Int>>) = object : SileroVadSegmenter.Detector {
            private val queue = ArrayDeque<SpeechSegment>()
            override fun acceptWaveform(samples: FloatArray) = Unit
            override fun isEmpty() = queue.isEmpty()
            override fun front() = queue.first()
            override fun pop() { queue.removeFirst() }
            override fun flush() {
                tail.forEach { (start, count) -> queue += SpeechSegment(start, FloatArray(count) { 1f }) }
            }
            override fun close() = close("vad")
        }

        private fun qwenRecognizer(call: Int) = object : Qwen3AsrShortDecoder.Recognizer {
            override fun createStream() = object : Qwen3AsrShortDecoder.Stream {
                override fun acceptWaveform(samples: FloatArray) { qwenFloats += samples }
                override fun decode() { assertTrue(LocalInferenceGuard.meetingActive) }
                override fun result(): Qwen3AsrShortDecoder.Reading {
                    onQwenResult(call)
                    return Qwen3AsrShortDecoder.Reading("final sentence $call", 4)
                }
                override fun close() = close("qwen stream")
            }
            override fun close() = close("qwen recognizer")
        }
    }
}
