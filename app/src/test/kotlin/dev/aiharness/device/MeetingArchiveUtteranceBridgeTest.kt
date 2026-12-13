package dev.aiharness.device

import dev.aiharness.device.MeetingPendingChunkReceipt.VerifiedWav
import dev.aiharness.device.MeetingPendingChunkReceipt.VerifiedWav.StagedArchiveUtterance
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class MeetingArchiveUtteranceBridgeTest {
    private val sessionId = "synthetic-meeting"
    private val pendingKey = "pending-00000000004123-7.wav"
    private val archiveBasename = "audio-00000000004123-7.wav"
    private val durationMs = 1_005L
    private val checkedEndOffsetMs = 4_123L + durationMs
    private val pcm = ShortArray(durationMs.toInt() * 16 + 15) { (it * 31).toShort() }
    private val originalWav = PcmWav.encode(pcm)
    private val utterance = MeetingUtterance(237L, durationMs, "synthetic speaker", "synthetic text")

    @Test
    fun `verified worker bytes bind one exact chunk-local utterance through retention`() {
        val workerWav = verifyWorkerRead()
        assertContentEquals(pcm, PcmWav.decode(workerWav.copyWavBytes()))
        val staged = assertNotNull(StagedArchiveUtterance.capture(workerWav, utterance))

        val verified = assertNotNull(verifyRetained(staged))
        assertEquals(237L, verified.chunkLocalStartMs)
        assertEquals(1_005L, verified.chunkLocalEndMs)
        assertContentEquals(originalWav, verified.copyWavBytes())
    }

    @Test
    fun `rejects same WAV selected from a different session`() {
        val staged = assertNotNull(StagedArchiveUtterance.capture(verifyWorkerRead(), utterance))
        assertNull(verifyRetained(staged, selectedSessionId = "different-meeting"))
    }

    @Test
    fun `rejects same WAV selected from a different chunk`() {
        val staged = assertNotNull(StagedArchiveUtterance.capture(verifyWorkerRead(), utterance))
        assertNull(verifyRetained(staged, selectedArchiveBasename = "audio-00000000004123-8.wav"))
    }

    @Test
    fun `same-size PCM replacement after verified worker read cannot become the binding`() {
        val pendingWav = originalWav.copyOf()
        val workerWav = verifyWorkerRead(workerRead = pendingWav)
        // Simulate bytes changed in the pending slot before it becomes the retained archive.
        pendingWav[pendingWav.lastIndex]++
        assertEquals(originalWav.size, pendingWav.size)
        val staged = assertNotNull(StagedArchiveUtterance.capture(workerWav, utterance))

        assertNull(verifyRetained(staged, retainedWav = pendingWav))
        assertNotNull(verifyRetained(staged))
    }

    @Test
    fun `invalid or out-of-range intervals cannot be staged`() {
        val workerWav = verifyWorkerRead()
        for ((start, end) in listOf(
            -1L to 1L, 0L to 0L, 2L to 1L, 0L to durationMs + 1, 0L to Long.MAX_VALUE,
            4_360L to checkedEndOffsetMs, // Recording offsets are not chunk-local.
        )) {
            assertNull(StagedArchiveUtterance.capture(workerWav, utterance.copy(startMs = start, endMs = end)))
        }
    }

    @Test
    fun `mutable input and output arrays cannot alter established digest or snapshots`() {
        val recorderWav = originalWav.copyOf()
        val workerRead = originalWav.copyOf()
        val workerWav = verifyWorkerRead(recorderWav = recorderWav, workerRead = workerRead)
        recorderWav.fill(0)
        workerRead.fill(0)
        workerWav.copyWavBytes().fill(0)
        assertContentEquals(originalWav, workerWav.copyWavBytes())

        val staged = assertNotNull(StagedArchiveUtterance.capture(workerWav, utterance))
        val retainedWav = originalWav.copyOf()
        val verified = assertNotNull(verifyRetained(staged, retainedWav = retainedWav))
        retainedWav.fill(0)
        verified.copyWavBytes().fill(0)
        assertContentEquals(originalWav, verified.copyWavBytes())
        assertNull(verifyRetained(staged, retainedWav = retainedWav))
        assertNotNull(verifyRetained(staged))
    }

    private fun verifyWorkerRead(recorderWav: ByteArray = originalWav, workerRead: ByteArray = originalWav): VerifiedWav {
        val receipt = assertNotNull(MeetingPendingChunkReceipt.fromRecorderWavBeforePublication(
            sessionId, pendingKey, checkedEndOffsetMs, recorderWav,
        ))
        return assertNotNull(VerifiedWav.verify(receipt, sessionId, pendingKey, workerRead))
    }

    // Synthetic-only consumer: a host must separately establish a fresh journal commit,
    // successful retention, current generation, independent identity, and delete/restore fences.
    // A verified byte snapshot does not imply those obligations were met.
    private fun verifyRetained(
        staged: StagedArchiveUtterance,
        selectedSessionId: String = sessionId,
        selectedArchiveBasename: String = archiveBasename,
        retainedWav: ByteArray = originalWav,
    ) = staged.verifyRetainedWav(selectedSessionId, selectedArchiveBasename, retainedWav)
}
