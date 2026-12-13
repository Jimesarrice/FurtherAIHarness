package dev.aiharness.device

import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class MeetingArchiveUtteranceVerificationTest {
    private val originalWav = syntheticWav(95) // 5.9375 ms, committed as 5 ms.
    private val utterance = MeetingUtterance(startMs = 2, endMs = 5, speaker = "fixture", text = "[00:00:00–00:00:01]")
    private val binding = TrustedMeetingArchiveUtteranceBinding(
        recordingSessionId = "fixture-session",
        committedPendingChunkKey = "pending-00000000001999-7.wav",
        committedEndOffsetMs = 2_004,
        wavSha256Hex = digestHex(originalWav),
        chunkLocalStartMs = utterance.startMs,
        chunkLocalEndMs = utterance.endMs,
    )

    @Test
    fun `returns exact structured endpoints and verified WAV for the selected chunk`() {
        val result = assertNotNull(verify())
        assertEquals(2L, result.chunkLocalStartMs)
        assertEquals(5L, result.chunkLocalEndMs)
        assertContentEquals(originalWav, result.copyWavBytes())
    }

    @Test
    fun `rejects another session even when basename and bytes match`() {
        assertNull(verify(selectedSessionId = "other-session"))
        assertNull(verify(selectedSessionId = "Fixture-session"))
    }

    @Test
    fun `rejects invalid session IDs even when both inputs agree`() {
        for (id in listOf("", " ", "fixture-session\n", "../fixture-session", "fixture\\session", "中", "a".repeat(101))) {
            assertNull(verify(binding.copy(recordingSessionId = id), selectedSessionId = id), id)
        }
    }

    @Test
    fun `rejects wrong chunk basename key or committed end`() {
        assertNull(verify(basename = "audio-00000000001999-8.wav"))
        assertNull(verify(basename = "./audio-00000000001999-7.wav"))
        assertNull(verify(binding.copy(committedPendingChunkKey = "pending-1999-7.wav")))
        assertNull(verify(binding.copy(committedEndOffsetMs = 2_005)))
    }

    @Test
    fun `rejects invalid utterance ranges against floored duration`() {
        for ((start, end) in listOf(-1L to 2L, 2L to 2L, 4L to 2L, 0L to 6L, 2L to Long.MAX_VALUE)) {
            assertNull(verify(binding.copy(chunkLocalStartMs = start, chunkLocalEndMs = end)), "$start..$end")
        }
    }

    @Test
    fun `accepts minimum and maximum verifiable lengths and rejects lengths outside them`() {
        for (sampleCount in listOf(16, 160_000, 15, 160_001)) {
            val wav = syntheticWav(sampleCount)
            val durationMs = sampleCount / 16L
            val candidate = binding.copy(
                committedEndOffsetMs = 1_999 + durationMs,
                wavSha256Hex = digestHex(wav),
                chunkLocalStartMs = 0,
                chunkLocalEndMs = maxOf(1, durationMs),
            )
            if (sampleCount in 16..160_000) assertNotNull(verify(candidate, wav = wav))
            else assertNull(verify(candidate, wav = wav))
        }
        assertNull(verify(wav = ByteArray(0)))
    }

    @Test
    fun `rejects malformed SHA-256 strings`() {
        for (digest in listOf("", "a".repeat(63), "a".repeat(65), "z".repeat(64), "A".repeat(64))) {
            assertNull(verify(binding.copy(wavSha256Hex = digest)), digest)
        }
    }

    @Test
    fun `rejects a same length substitution that changes only PCM payload`() {
        val substitute = originalWav.copyOf().apply { this[lastIndex]++ }
        assertNull(verify(wav = substitute))
    }

    @Test
    fun `rejects invalid WAV metadata even when the digest matches`() {
        val badHeader = originalWav.copyOf().apply { this[24]++ } // Change the sample rate only.
        assertNull(verify(binding.copy(wavSha256Hex = digestHex(badHeader)), wav = badHeader))
    }

    @Test
    fun `later input and output mutations cannot change the verified snapshot`() {
        val supplied = originalWav.copyOf()
        val result = assertNotNull(verify(wav = supplied))
        supplied.fill(0)
        assertContentEquals(originalWav, result.copyWavBytes())
        result.copyWavBytes().fill(0)
        assertContentEquals(originalWav, result.copyWavBytes())
    }

    @Test
    fun `copies only the nonzero interval as signed little endian PCM`() {
        val clip = shortArrayOf(-32768, -32767, -1025, -256, -129, -128, -1, 0, 1, 127, 128, 255, 256, 513, 32640, 32767)
        val wav = PcmWav.encode(ShortArray(32) { 1234 } + clip + ShortArray(16) { -4321 })
        assertContentEquals(clip, verifyClip(wav, durationMs = 4, startMs = 2, endMs = 3).copyPcmSamples())
    }

    @Test
    fun `copies one millisecond at minimum length and at the exact maximum endpoint`() {
        val first = ShortArray(16) { (it * 257).toShort() }
        val last = ShortArray(16) { (-it * 257 - 1).toShort() }
        assertContentEquals(first, verifyClip(PcmWav.encode(first), 1, 0, 1).copyPcmSamples())
        val wav = PcmWav.encode(ShortArray(159_984) { 999 } + last)
        assertContentEquals(last, verifyClip(wav, 10_000, 9_999, 10_000).copyPcmSamples())
    }

    @Test
    fun `excludes fractional millisecond samples past the floored endpoint`() {
        val whole = ShortArray(80) { (1000 - it * 111).toShort() }
        val wav = PcmWav.encode(whole + ShortArray(15) { 12345 })
        assertContentEquals(whole, verifyClip(wav, 5, 0, 5).copyPcmSamples())
    }

    @Test
    fun `mutating input and cropped samples cannot alter the snapshot or later crops`() {
        val supplied = originalWav.copyOf()
        val result = assertNotNull(verify(wav = supplied))
        val expected = ShortArray(48) { ((32 + it) * 31).toShort() }
        supplied.fill(0)
        val crop = result.copyPcmSamples()
        assertContentEquals(expected, crop)
        crop.fill(-1)
        assertContentEquals(originalWav, result.copyWavBytes())
        assertContentEquals(expected, result.copyPcmSamples())
    }

    private fun verifyClip(wav: ByteArray, durationMs: Long, startMs: Long, endMs: Long) = assertNotNull(
        verify(
            binding.copy(
                committedEndOffsetMs = 1_999 + durationMs,
                wavSha256Hex = digestHex(wav),
                chunkLocalStartMs = startMs,
                chunkLocalEndMs = endMs,
            ),
            wav = wav,
        ),
    )

    private fun verify(
        trustedBinding: TrustedMeetingArchiveUtteranceBinding = binding,
        selectedSessionId: String = "fixture-session",
        basename: String = "audio-00000000001999-7.wav",
        wav: ByteArray = originalWav,
    ) = VerifiedMeetingArchiveUtterance.verify(trustedBinding, selectedSessionId, basename, wav)

    private fun syntheticWav(samples: Int): ByteArray = PcmWav.encode(ShortArray(samples) { (it * 31).toShort() })

    private fun digestHex(wav: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(wav).toHexString()
}
