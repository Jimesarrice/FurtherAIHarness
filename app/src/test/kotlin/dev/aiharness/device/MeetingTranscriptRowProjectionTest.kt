package dev.aiharness.device

import dev.aiharness.device.MeetingTranscriptRowProjection.Block
import dev.aiharness.device.MeetingTranscriptRowProjection.Journal
import dev.aiharness.device.MeetingTranscriptRowProjection.Record
import dev.aiharness.device.MeetingTranscriptRowProjection.RowLocation
import dev.aiharness.device.MeetingTranscriptRowProjection.Snapshot
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class MeetingTranscriptRowProjectionTest {
    private val projection = MeetingTranscriptRowProjection()
    private val page = projection.open(SESSION)

    @Test fun `display join preserves multiline duplicate utterances with distinct original ordinals`() {
        val duplicate = MeetingUtterance(200, 320, "Speaker", "café\r\n[00:00–00:09] still the same utterance 🙂\n")
        // All three timestamps render identically despite distinct ranges and non-time-sorted input.
        val (record, chunk) = fixture(listOf(duplicate, duplicate.copy(startMs = 10, endMs = 30), duplicate))
        val (last, lastChunk) = fixture(listOf(duplicate), key = OTHER_KEY)
        val ordinary = Record(null, null, "  ordinary text\nwith its own whitespace  ")
        val records = listOf(ordinary, Record("blank", null, " \t\n"), record, last)
        val displayed = "${ordinary.text}\n${record.text}\n${last.text}"
        val snapshot = publish(displayed, records, listOf(lastChunk, chunk))

        assertEquals(displayed, display(snapshot))
        assertEquals(ordinary.text, (snapshot.blocks.first() as Block.Plain).text)
        val rows = rows(snapshot)
        assertEquals(List(4) { last.text }, rows.map { it.text })
        assertEquals(4, rows.map { it.id }.toSet().size)
        assertEquals((0..2).map { RowLocation(SESSION, KEY, it) } + RowLocation(SESSION, OTHER_KEY, 0),
            rows.map { projection.resolveForTest(page, snapshot, it.id) })
    }

    @Test fun `duplicate record keys include invisible rows and only the unrelated record binds`() {
        val (record, chunk) = fixture()
        val (other, otherChunk) = fixture(key = OTHER_KEY)
        for (duplicate in listOf(record, record.copy(committedEndOffsetMs = END + 1, text = " \t"))) {
            val records = listOf(record, duplicate, other)
            val expected = records.map { it.text }.filter { it.isNotBlank() }.joinToString("\n")
            val snapshot = publish(expected, records, listOf(chunk, otherChunk))
            assertEquals(expected, display(snapshot))
            val row = rows(snapshot).single()
            assertEquals(RowLocation(SESSION, OTHER_KEY, 0), projection.resolveForTest(page, snapshot, row.id))
        }
    }

    @Test fun `duplicate metadata cannot be selected even when only one candidate has spans`() {
        val (record, chunk) = fixture()
        val (other, otherChunk) = fixture(key = OTHER_KEY)
        for (duplicate in listOf(chunk, chunk.copy(journalSpans = null))) {
            val expected = "${record.text}\n${other.text}"
            val snapshot = publish(expected, listOf(record, other), listOf(chunk, otherChunk, duplicate))
            assertEquals(expected, display(snapshot))
            val row = rows(snapshot).single()
            assertEquals(RowLocation(SESSION, OTHER_KEY, 0), projection.resolveForTest(page, snapshot, row.id))
        }
    }

    @Test fun `missing altered and normalized records do not bind even when the display matches`() {
        val (record, chunk) = fixture()
        val unmatched = listOf(
            record.copy(key = null),
            record.copy(key = OTHER_KEY),
            record.copy(committedEndOffsetMs = null),
            record.copy(committedEndOffsetMs = END + 1),
            record.copy(text = record.text.replace("café", "café")),
            record.copy(text = record.text.replace("\r\n", "\n")),
            record.copy(text = record.text.replace("second", "Second")),
        )
        for (candidate in unmatched) assertPlain(candidate.text, publish(candidate.text, listOf(candidate), listOf(chunk)))
        assertPlain(record.text, publish(record.text, emptyList(), listOf(chunk)))
    }

    @Test fun `flattened transcript is not evidence and an exact ordered join is required`() {
        val (record, chunk) = fixture()
        val (other, otherChunk) = fixture(key = OTHER_KEY, utterances = listOf(SAMPLE.copy(text = "another")))
        val displayed = "${record.text}\n${other.text}"
        assertPlain(displayed, publish(displayed, null, listOf(chunk, otherChunk)))
        assertPlain(displayed, publish(displayed, listOf(other, record), listOf(chunk, otherChunk)))
        val reorderedDisplay = "${other.text}\n${record.text}"
        assertPlain(reorderedDisplay, publish(reorderedDisplay, listOf(record, other), listOf(chunk, otherChunk)))
        val normalizedDisplay = displayed.replace("\r\n", "\n")
        assertPlain(normalizedDisplay, publish(normalizedDisplay, listOf(record, other), listOf(chunk, otherChunk)))
    }

    @Test fun `no span or inconsistent ordinal metadata falls back to ordinary display`() {
        val (record, chunk) = fixture()
        assertPlain(record.text, publish(record.text, listOf(record), emptyList()))
        for (altered in listOf(chunk.copy(journalSpans = null), // v1 or spanless v2
            chunk.copy(utterances = emptyList()),
            chunk.copy(utterances = chunk.utterances.map { it.copy(ordinal = 1) }),
            chunk.copy(committedEndOffsetMs = END + 1),
        )) assertPlain(record.text, publish(record.text, listOf(record), listOf(altered)))
    }

    @Test fun `journal and metadata must be supplied for the exact session`() {
        val (record, chunk) = fixture()
        assertPlain(record.text, publish(record.text, listOf(record), listOf(chunk), journalSession = "Session-a"))
        val foreign = chunk.copy(sessionId = "session-b")
        assertPlain(record.text, publish(record.text, listOf(record), listOf(foreign)))
        assertPlain(record.text, publish(record.text, listOf(record), listOf(chunk, foreign)))
    }

    @Test fun `oversized supplied material falls back without truncating the display`() {
        val (record, chunk) = fixture()
        val oversized = "x".repeat(1024 * 1024 + 1)
        assertPlain(oversized, publish(oversized, listOf(record.copy(text = oversized)), listOf(chunk)))
        assertPlain(record.text, publish(record.text, listOf(record, Record(null, null, " ".repeat(oversized.length))), listOf(chunk)))
        assertPlain(record.text, publish(record.text, listOf(record) + List(4096) { Record(null, null, "") }, listOf(chunk)))
        assertPlain(record.text, publish(record.text, listOf(record), List(513) { chunk.copy(pendingKey = "key-$it") }.toMutableList().apply {
            this[0] = chunk
        }))
        val oversizedRecord = record.copy(text = record.text + "x".repeat(64 * 1024))
        assertPlain(oversizedRecord.text, publish(oversizedRecord.text, listOf(oversizedRecord), listOf(chunk)))
    }

    @Test fun `snapshot and row locations are independent of later input or block mutations`() {
        val (record, chunk) = fixture()
        val records = mutableListOf(record)
        val metadata = mutableListOf(chunk)
        val snapshot = publish(record.text, records, metadata)
        records.clear()
        metadata.clear()
        val id = rows(snapshot).single().id
        assertFailsWith<UnsupportedOperationException> { (snapshot.blocks as MutableList<Block>).clear() }
        assertEquals(record.text, display(snapshot))
        assertEquals(RowLocation(SESSION, KEY, 0), projection.resolveForTest(page, snapshot, id))
    }

    @Test fun `byte-identical replacement invalidates old IDs and old or consumed requests`() {
        val (record, chunk) = fixture()
        val journal = Journal(SESSION, listOf(record))
        val first = publish(record.text, journal.records, listOf(chunk))
        val firstId = rows(first).single().id
        val late = assertNotNull(projection.begin(page))
        val replace = assertNotNull(projection.begin(page))
        assertEquals(RowLocation(SESSION, KEY, 0), projection.resolveForTest(page, first, firstId))
        assertNull(projection.publish(late, record.text, journal, listOf(chunk)))

        val second = assertNotNull(projection.publish(replace, record.text, journal, listOf(chunk)))
        val secondId = rows(second).single().id
        assertEquals(first.transcript, second.transcript)
        assertNotEquals(firstId, secondId)
        assertNull(projection.resolveForTest(page, first, firstId))
        assertNull(projection.resolveForTest(page, second, firstId))
        assertNull(projection.resolveForTest(page, first, secondId))
        assertNull(projection.publish(late, record.text, journal, listOf(chunk)))
        assertNull(projection.publish(replace, record.text, journal, listOf(chunk)))
        assertEquals(RowLocation(SESSION, KEY, 0), projection.resolveForTest(page, second, secondId))
    }

    @Test fun `leaving and reopening the same meeting isolate requests snapshots and page tokens`() {
        val (record, chunk) = fixture()
        val journal = Journal(SESSION, listOf(record))
        val first = publish(record.text, journal.records, listOf(chunk))
        val firstId = rows(first).single().id
        val late = assertNotNull(projection.begin(page))
        projection.leave(page)
        assertNull(projection.resolveForTest(page, first, firstId))
        assertNull(projection.publish(late, record.text, journal, listOf(chunk)))

        val reopened = projection.open(SESSION)
        assertNull(projection.begin(page))
        val request = assertNotNull(projection.begin(reopened))
        projection.leave(page) // An old page's cleanup must not close the new activation.
        assertNull(projection.publish(late, record.text, journal, listOf(chunk)))
        val second = assertNotNull(projection.publish(request, record.text, journal, listOf(chunk)))
        val secondId = rows(second).single().id
        assertNull(projection.resolveForTest(reopened, first, firstId))
        assertNull(projection.resolveForTest(reopened, second, firstId))
        assertNull(projection.resolveForTest(page, second, secondId))
        assertEquals(RowLocation(SESSION, KEY, 0), projection.resolveForTest(reopened, second, secondId))
    }

    @Test fun `publication rechecks identity after constructing a late result`() {
        val (record, chunk) = fixture()
        val records = listOf(record)
        val old = assertNotNull(projection.begin(page))
        var replacement: Snapshot? = null
        val interruptedRead = object : List<Record> by records {
            override fun iterator(): Iterator<Record> {
                // The inputs themselves are unchanged. Simulate a newer publication during projection.
                replacement = publish(record.text, records, listOf(chunk))
                return records.iterator()
            }
        }
        assertNull(projection.publish(old, record.text, Journal(SESSION, interruptedRead), listOf(chunk)))
        val current = assertNotNull(replacement)
        assertEquals(RowLocation(SESSION, KEY, 0), projection.resolveForTest(page, current, rows(current).single().id))
    }

    private fun publish(
        displayed: String,
        records: List<Record>?,
        metadata: List<MeetingPlaybackChunk>,
        journalSession: String = SESSION,
    ): Snapshot = assertNotNull(projection.publish(assertNotNull(projection.begin(page)), displayed,
        records?.let { Journal(journalSession, it) }, metadata))

    private fun display(snapshot: Snapshot) = snapshot.blocks.joinToString("") { it.text }
    private fun rows(snapshot: Snapshot) = snapshot.blocks.filterIsInstance<Block.Utterance>()
    private fun assertPlain(expected: String, snapshot: Snapshot) {
        assertEquals(expected, snapshot.transcript)
        assertEquals(expected, display(snapshot))
        assertEquals(emptyList(), rows(snapshot))
    }

    private fun fixture(utterances: List<MeetingUtterance> = listOf(SAMPLE), key: String = KEY): Pair<Record, MeetingPlaybackChunk> {
        val rendered = assertNotNull(MeetingJournalUtteranceSpans.render(key, START, END, utterances))
        return Record(key, END, rendered.text) to MeetingPlaybackChunk(
            SESSION, key, END, "a".repeat(64),
            utterances.mapIndexed { ordinal, utterance -> MeetingPlaybackUtterance(ordinal, utterance.startMs, utterance.endMs) },
            rendered.candidate,
        )
    }

    private companion object {
        const val SESSION = "session-a"
        const val START = 3_661_000L
        const val END = START + 3_000
        const val KEY = "pending-00000003661000-1.wav"
        const val OTHER_KEY = "pending-00000003661000-2.wav"
        val SAMPLE = MeetingUtterance(10, 30, "Speaker", "café\r\nsecond")
    }
}
