package dev.aiharness.device

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class MeetingArchiveChunkMetadataTest {
    @Test
    fun `accepts recorder sample bounds that yield a positive duration`() {
        assertEquals(MeetingArchiveChunkTiming(0, 1), inspect(encode(16), endOffset = 1))
        assertEquals(MeetingArchiveChunkTiming(0, 10_000), inspect(encode(160_000), endOffset = 10_000))
    }

    @Test
    fun `binds the nonaligned start to exactly the floored duration`() {
        val wav = encode(31) // 1.9375 ms, not 2 ms.
        assertEquals(MeetingArchiveChunkTiming(1_999, 1), inspect(wav, startMs = 1_999, endOffset = 2_000))
        for (end in listOf(-1L, 1_998L, 1_999L, 2_001L)) {
            assertNull(inspect(wav, startMs = 1_999, endOffset = end), "endOffset=$end")
        }
    }

    @Test
    fun `accepts a wide canonical offset and the largest positive Int segment`() {
        val start = 100_000_000_000_000L
        val key = "pending-100000000000000-2147483647.wav"
        assertEquals(MeetingArchiveChunkTiming(start, 2), inspect(encode(32), key = key, endOffset = start + 2))
    }

    @Test
    fun `rejects noncanonical and out of range journal keys even with a matching archive suffix`() {
        val wav = encode(32)
        for (key in listOf(
            "audio-00000000000000-1.wav", "pending-0000000000000-1.wav", "pending-000000000000000-1.wav",
            "pending-+0000000000000-1.wav", "pending--0000000000000-1.wav", "pending-٠0000000000000-1.wav",
            "pending-00000000000000-0.wav", "pending-00000000000000-01.wav", "pending-00000000000000--1.wav",
            "pending-00000000000000-+1.wav", "pending-00000000000000-١.wav", "pending-00000000000000-2147483648.wav",
            "pending-9223372036854775808-1.wav", "pending-00000000000000-1.WAV", "pending-00000000000000-1.wav\n",
        )) {
            assertNull(inspect(wav, key = key), key)
        }
    }

    @Test
    fun `requires the exact separately supplied archive basename`() {
        val wav = encode(32)
        for (basename in listOf(
            "audio-00000000000001-1.wav", "audio-00000000000000-2.wav", "audio-0-1.wav",
            "pending-00000000000000-1.wav", "Audio-00000000000000-1.wav", "audio-00000000000000-1.WAV",
            "./audio-00000000000000-1.wav", "../audio-00000000000000-1.wav", "dir\\audio-00000000000000-1.wav",
            "audio-00000000000000-1.wav ", "audio-00000000000000-1.wav\n", "import.wav",
        )) {
            assertNull(inspect(wav, basename = basename), basename)
        }
    }

    @Test
    fun `checks each fixed WAV field and both chunk lengths`() {
        val wav = encode(32)
        for (fieldStart in listOf(0, 4, 8, 12, 16, 20, 22, 24, 28, 32, 34, 36, 40)) {
            val header = wav.copyOf(44).apply { this[fieldStart]++ }
            assertNull(inspect(wav, header = header), "field at byte $fieldStart")
        }
    }

    @Test
    fun `rejects incomplete headers truncated payload and any trailing bytes`() {
        val wav = encode(32)
        assertNull(inspect(wav, header = wav.copyOf(43)))
        assertNull(inspect(wav, header = wav.copyOf(45)))
        for (length in listOf(-1L, 44L, wav.size - 1L, wav.size + 1L, Long.MAX_VALUE)) {
            assertNull(inspect(wav, length = length), "actualLength=$length")
        }
    }

    @Test
    fun `rejects odd data length even when RIFF and file lengths agree`() {
        val wav = encode(32).let { it.copyOf(it.size + 1) }.apply {
            this[4] = 101 // 36 + 65
            this[40] = 65
        }
        assertNull(inspect(wav))
    }

    @Test
    fun `rejects empty oversized and submillisecond chunks`() {
        for (count in listOf(0, 1, 15, 160_001)) {
            assertNull(inspect(encode(count), endOffset = count * 1_000L / 16_000), "samples=$count")
        }
    }

    @Test
    fun `accepts the largest representable end but not a wrapped end`() {
        val wav = encode(32)
        val start = Long.MAX_VALUE - 2
        assertEquals(MeetingArchiveChunkTiming(start, 2), inspect(wav, startMs = start, endOffset = Long.MAX_VALUE))
        assertNull(inspect(wav, startMs = Long.MAX_VALUE - 1, endOffset = Long.MIN_VALUE))
        assertNull(inspect(wav, startMs = Long.MAX_VALUE - 1, endOffset = Long.MAX_VALUE))
    }

    private fun encode(count: Int): ByteArray = PcmWav.encode(ShortArray(count) { it.toShort() })

    private fun inspect(
        wav: ByteArray,
        startMs: Long = 0,
        endOffset: Long = 2,
        key: String = "pending-${startMs.toString().padStart(14, '0')}-1.wav",
        basename: String = "audio-${key.removePrefix("pending-")}",
        header: ByteArray = wav.copyOf(44),
        length: Long = wav.size.toLong(),
    ): MeetingArchiveChunkTiming? = checkMeetingArchiveChunkMetadata(key, endOffset, basename, header, length)
}
