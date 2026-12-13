package dev.aiharness.device

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.Test

class MeetingTranscriptDisplaySourceTest {
    @Test fun `only exact display blocks cross the app boundary`() = runTest {
        val utterance = MeetingUtterance(10, 30, "Speaker", "café\r\nsecond line")
        val rendered = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, 0, END, listOf(utterance, utterance)))
        val journal = MeetingTranscriptRowProjection.Journal(SESSION, listOf(
            MeetingTranscriptRowProjection.Record("create", null, HEADER),
            MeetingTranscriptRowProjection.Record(KEY, END, rendered.text),
        ))
        val chunk = MeetingPlaybackChunk(SESSION, KEY, END, "a".repeat(64),
            List(2) { MeetingPlaybackUtterance(it, utterance.startMs, utterance.endMs) }, rendered.candidate)
        val transcript = "$HEADER\n${rendered.text}"
        val source = meetingTranscriptSource { selected, expected, projection, request ->
            assertEquals("meeting-$SESSION", selected)
            assertEquals(transcript, expected)
            assertTrue(projection.isCurrentFor(request, SESSION))
            projection.publish(request, expected, journal, listOf(chunk))
        }
        val blocks = assertNotNull(source.read("meeting-$SESSION", transcript))
        val exactUtterance = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, 0, END, listOf(utterance))).text
        assertEquals(listOf(HEADER, "\n", exactUtterance, "\n", exactUtterance), blocks)
        assertTrue(blocks[2].contains("café\r\nsecond line"))
        assertEquals(transcript, blocks.joinToString(""))
    }

    @Test fun `plain and wrong text snapshots are not projected`() = runTest {
        val plain = meetingTranscriptSource { _, expected, projection, request -> projection.publish(request, expected) }
        val wrongText = meetingTranscriptSource { _, _, projection, request -> projection.publish(request, "other") }
        assertNull(plain.read("meeting-$SESSION", HEADER))
        assertNull(wrongText.read("meeting-$SESSION", HEADER))
    }

    private companion object {
        const val SESSION = "mt9o-display"
        const val KEY = "pending-00000000000000-1.wav"
        const val END = 1_000L
        const val HEADER = "# Synthetic header\n"
    }
}
