package dev.aiharness.device

import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class MeetingUtteranceLocatorTest {
    @Test
    fun `actual recorder stamps floor seconds across an hour boundary`() {
        val chunkStart = 3_598_250L
        assertEquals(ApproximateMeetingChunkLocation(0), locateGenerated(3_598_990, chunkStart, 3_000))
        assertEquals(ApproximateMeetingChunkLocation(750), locateGenerated(3_599_999, chunkStart, 3_000))
        assertEquals(ApproximateMeetingChunkLocation(1_750), locateGenerated(3_600_821, chunkStart, 3_000))
    }

    @Test
    fun `hours do not wrap at a day or stop at two digits`() {
        val startOfBucket = (123 * 3_600L + 4 * 60 + 5) * 1_000
        val stamp = recorderStamp(startOfBucket + 999)
        assertEquals("123:04:05", stamp)
        assertEquals(ApproximateMeetingChunkLocation(125), locateMeetingUtteranceStart(stamp, startOfBucket - 125, 200))
    }

    @Test
    fun `actual localized recorder stamps work independently of the current locale`() {
        val stamp = recorderStamp(3_723_987, Locale.forLanguageTag("ar-EG"))
        assertEquals("٠١:٠٢:٠٣", stamp)
        withFormatLocale(Locale.US) {
            assertEquals(ApproximateMeetingChunkLocation(250), locateMeetingUtteranceStart(stamp, 3_722_750, 1_000))
        }
    }

    @Test
    fun `only an isolated recorder stamp with a single decimal family is accepted`() {
        val malformed = listOf(
            "", "0:00:01", "000:00:01", "00:0:01", "00:00:1", "00:00:001", "00:60:01", "00:00:60",
            "+00:00:01", "-00:00:01", " 00:00:01", "00:00:01\n", "00:00:01.0", "00:00:01Z", "00：00：01",
            "٠0:٠٠:٠١", "٠٠:00:٠١", "٠٠:٠٠:۰۱", "⁰⁰:⁰⁰:⁰¹", "2026-11-24T00:00:01",
            "[00:00:01–00:00:02] speaker: words", "summary 00:00:01", "9".repeat(1_024) + ":00:01",
        )
        for (stamp in malformed) {
            assertNull(locateMeetingUtteranceStart(stamp, 0, Long.MAX_VALUE), stamp)
        }
    }

    @Test
    fun `invalid chunk offsets and durations are not locatable`() {
        assertNull(locateMeetingUtteranceStart("00:00:00", -1, 1_000))
        assertNull(locateMeetingUtteranceStart("00:00:00", 0, 0))
        assertNull(locateMeetingUtteranceStart("00:00:00", 0, -1))
        assertNull(locateMeetingUtteranceStart("00:00:01", 1, Long.MAX_VALUE))
    }

    @Test
    fun `rejects unrepresentable stamp buckets without rejecting the last complete bucket`() {
        val lastCompleteSecond = (Long.MAX_VALUE / 1_000 - 1) * 1_000
        assertEquals(ApproximateMeetingChunkLocation(1), locateGenerated(lastCompleteSecond, lastCompleteSecond - 1, 2))
        assertNull(locateGenerated(Long.MAX_VALUE, Long.MAX_VALUE - 1, 1)) // Even the exclusive bucket end must fit.
        assertNull(locateMeetingUtteranceStart("9999999999999:00:00", 0, Long.MAX_VALUE)) // Bucket start overflows.
    }

    @Test
    fun `stamp bucket overlapping a short nonaligned chunk clamps to chunk start`() {
        assertEquals(ApproximateMeetingChunkLocation(0), locateMeetingUtteranceStart("00:00:01", 1_999, 1))
    }

    @Test
    fun `disjoint intervals and either exclusive end are not locatable`() {
        assertNull(locateMeetingUtteranceStart("00:00:00", 1_200, 800)) // Bucket is before the chunk.
        assertNull(locateMeetingUtteranceStart("00:00:00", 1_000, 1_000)) // Bucket ends at the chunk start.
        assertNull(locateMeetingUtteranceStart("00:00:02", 1_200, 800)) // Chunk ends at the bucket start.
        assertNull(locateMeetingUtteranceStart("00:00:02", 1_200, 799)) // Bucket is after the chunk.
        assertEquals(ApproximateMeetingChunkLocation(800), locateMeetingUtteranceStart("00:00:02", 1_200, 801))
    }

    private fun locateGenerated(utteranceMs: Long, chunkStartMs: Long, chunkDurationMs: Long) =
        locateMeetingUtteranceStart(recorderStamp(utteranceMs), chunkStartMs, chunkDurationMs)

    private fun recorderStamp(ms: Long, locale: Locale = Locale.US): String =
        withFormatLocale(locale) { MeetingRecorder.stamp(ms) }

    private inline fun <T> withFormatLocale(locale: Locale, block: () -> T): T {
        val previous = Locale.getDefault(Locale.Category.FORMAT)
        return try {
            Locale.setDefault(Locale.Category.FORMAT, locale)
            block()
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, previous)
        }
    }
}
