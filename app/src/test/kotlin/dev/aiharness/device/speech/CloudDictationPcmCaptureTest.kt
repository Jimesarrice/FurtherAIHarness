package dev.aiharness.device.speech

import com.k2fsa.sherpa.onnx.SpeechSegment
import dev.aiharness.device.TwoPassAssetsUnavailable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CloudDictationPcmCaptureTest {
    @Test fun utteranceIsExactLittleEndianAndRejectsInvalidOrOverTenSeconds() {
        val pcm = ShortArray(160_001)
        pcm[1] = 0x1234
        pcm[2] = -2
        assertContentEquals(byteArrayOf(0x34, 0x12, -2, -1), cloudUtterance(pcm, 1, 3, span(1, 3)))
        assertEquals(320_000, cloudUtterance(pcm, 0, pcm.size, span(1, pcm.size)).size)
        assertEquals("cloud_utterance_too_long", assertFailsWith<CloudCaptureFailure> {
            cloudUtterance(pcm, 0, pcm.size, span(0, pcm.size))
        }.code)
        assertEquals("cloud_capture_failed", assertFailsWith<CloudCaptureFailure> {
            cloudUtterance(pcm, 1, pcm.size, span(0, 1))
        }.code)
    }

    @Test fun micBusyAndPermissionAbsentNeverOpenMic() = runTest {
        val f = Fixture(this).apply { busy = true }
        assertEquals("microphone_busy", failure(f))
        f.permission = false
        assertEquals("record_audio_permission_missing", failure(f))
        assertEquals(0, f.opens)
        assertEquals(1, f.claims)
    }

    @Test fun lostPermissionAfterAssetClaimNeverOpensMicOrValidatesRecipient() = runTest {
        val f = Fixture(this).apply { onClaim = { permission = false } }
        assertEquals("record_audio_permission_missing", failure(f))
        assertEquals(0, f.opens)
        assertEquals(0, f.authorizations)
    }

    @Test fun stoppedCaptureReleasesMicAndDetectorWithoutFlushing() = runTest {
        val f = Fixture(this)
        val job = launch { f.run { error("No completed boundary") } }
        runCurrent()
        assertTrue(f.lease)
        assertEquals(1, f.opens)
        assertEquals(1, f.starts)
        job.cancel(); runCurrent()
        assertFalse(f.lease)
        assertEquals(listOf("mic", "vad", "lease"), f.cleanup)
        assertEquals(0, f.flushes)
        assertTrue(f.borrowedChunk!!.all { it == 0.toShort() })
    }

    @Test fun rejectedBoundaryIsWipedAndTerminatesWithoutFlush() = runTest {
        val f = Fixture(this).apply { withBoundary = true }
        var rejected: ByteArray? = null
        assertEquals("cloud_backpressure", assertFailsWith<CloudCaptureFailure> {
            f.run { rejected = it; assertContentEquals(byteArrayOf(23, 0, 23, 0), it); false }
        }.code)
        assertTrue(rejected!!.all { it == 0.toByte() })
        assertEquals(listOf("mic", "vad", "lease"), f.cleanup)
        assertEquals(0, f.flushes)
    }

    @Test fun revocationDuringFinalPermissionCheckPreventsNativeStart() = runTest {
        val f = Fixture(this).apply { onPermissionAfterOpen = { admission.revoke() } }
        assertFailsWith<CancellationException> { f.run { error("No PCM after revocation") } }
        assertEquals(0, f.starts)
        assertNoReadOrFlushAndReleased(f)
    }

    @Test fun revocationDuringCommittedNativeStartClosesBeforeFirstRead() = runTest {
        val f = Fixture(this).apply { onStart = { admission.revoke() } }
        assertFailsWith<CancellationException> { f.run { error("No PCM after revocation") } }
        assertEquals(1, f.starts)
        assertNoReadOrFlushAndReleased(f)
    }

    @Test fun coroutineCancellationDuringNativeStartClosesBeforeFirstRead() = runTest {
        val f = Fixture(this)
        lateinit var job: Job
        f.onStart = { job.cancel() }
        job = launch { f.run { error("No PCM after cancellation") } }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, f.starts)
        assertNoReadOrFlushAndReleased(f)
    }

    private fun assertNoReadOrFlushAndReleased(f: Fixture) {
        assertEquals(1, f.opens)
        assertEquals(0, f.reads)
        assertEquals(0, f.flushes)
        assertFalse(f.lease)
        assertEquals(listOf("mic", "vad", "lease"), f.cleanup)
    }

    private suspend fun failure(f: Fixture): String = assertFailsWith<CloudCaptureFailure> { f.run { error("No PCM") } }.code
    private fun span(start: Int, end: Int) = SileroVadSegmenter.Boundary(start, end)

    private class Fixture(scope: TestScope) : Qwen3AsrPcmPlatform {
        var busy = false
        var permission = true
        var onClaim: Fixture.() -> Unit = {}
        var onPermissionAfterOpen: Fixture.() -> Unit = {}
        var onStart: Fixture.() -> Unit = {}
        val admission = CloudMicStartAdmission()
        var lease = false
        var claims = 0
        var authorizations = 0
        var opens = 0
        var starts = 0
        var reads = 0
        var flushes = 0
        var withBoundary = false
        var borrowedChunk: ShortArray? = null
        val cleanup = mutableListOf<String>()
        val worker = StandardTestDispatcher(scope.testScheduler)
        val capture = CloudDictationPcmCapture(
            platform = this,
            withVad = { use -> claims++; onClaim(); use(File("synthetic-silero")); null },
            withMic = { use ->
                if (busy) false else {
                    lease = true
                    try { use(); true } finally { lease = false; cleanup += "lease" }
                }
            },
            segmenter = {
                SileroVadSegmenter({ true }, {
                    object : SileroVadSegmenter.Detector {
                        var offered = false
                        override fun acceptWaveform(samples: FloatArray) = Unit
                        override fun isEmpty() = !withBoundary || offered
                        override fun front() = SpeechSegment(0, FloatArray(2))
                        override fun pop() { offered = true }
                        override fun flush() { flushes++ }
                        override fun close() { assertTrue(lease); cleanup += "vad" }
                    }
                }, {})
            },
            reserveInference = { it(); true },
            worker = worker,
            ownerThread = worker,
            clock = { scope.testScheduler.currentTime },
        )
        suspend fun run(offer: (ByteArray) -> Boolean) = capture.run({ true }, { authorizations++; true }, admission, offer)
        override fun hasRecordAudioPermission(): Boolean {
            if (opens == 1 && starts == 0) onPermissionAfterOpen()
            return permission
        }
        override fun open(): Qwen3AsrPcmPlatform.Recorder {
            opens++
            return object : Qwen3AsrPcmPlatform.Recorder {
                var first = true
                override val bufferCapacitySamples = 16_000
                override fun start() { assertTrue(lease); starts++; onStart() }
                override fun read(pcm: ShortArray, offset: Int, count: Int): Int {
                    reads++
                    if (!first) return 0
                    first = false
                    borrowedChunk = pcm
                    pcm.fill(23, offset, offset + count)
                    return count
                }
                override fun close() { assertTrue(lease); cleanup += "mic" }
            }
        }
    }
}
