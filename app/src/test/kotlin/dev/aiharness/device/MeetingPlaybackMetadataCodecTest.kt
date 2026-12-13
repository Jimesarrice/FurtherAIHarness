package dev.aiharness.device

import dev.aiharness.device.MeetingJournalUtteranceSpans.Span
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.test.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingPlaybackMetadataCodecTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `v1 opens without a rewrite and survives a v2 write without acquiring spans`() {
        val file = file()
        val legacy = row("legacy", 1)
        val v1 = fixture(1, listOf(legacy))
        file.writeBytes(v1)
        val store = MeetingPlaybackMetadata({ tmp.root }, {})
        assertEquals(listOf(legacy), store.entries(legacy.sessionId))
        assertContentEquals(v1, file.readBytes())

        val (fresh, text) = withSpans(row("new", 2))
        publish(store, fresh)
        assertEquals(2, file.readBytes()[5].toInt())
        val reopened = MeetingPlaybackMetadata({ tmp.root }, {})
        assertEquals(listOf(legacy), reopened.entries(legacy.sessionId))
        val restored = reopened.entries(fresh.sessionId).single()
        assertEquals(fresh, restored)
        assertNotNull(restored.journalSpans?.verify(fresh.pendingKey, END, text))
        store.revoke(legacy.sessionId)
        assertTrue(reopened.entries(legacy.sessionId).isEmpty())
        assertEquals(listOf(fresh), reopened.entries(fresh.sessionId))
        store.revoke(fresh.sessionId)
        assertTrue(reopened.entries(fresh.sessionId).isEmpty())
    }

    @Test fun `a v1-only store can revoke directly without inventing spans on other rows`() {
        val rows = listOf(row("legacy_a", 1), row("legacy_b", 2))
        file().writeBytes(fixture(1, rows))
        var directorySyncs = 0
        val store = MeetingPlaybackMetadata({ tmp.root }, { directorySyncs++ })
        store.revoke(rows[0].sessionId)
        assertTrue(store.entries(rows[0].sessionId).isEmpty())
        assertEquals(listOf(rows[1]), store.entries(rows[1].sessionId))
        assertEquals(1, directorySyncs)
    }

    @Test fun `unknown version and malformed v2 fail closed rather than becoming an empty store`() {
        val legacy = row("legacy", 1)
        val (fresh, _) = withSpans(row("new", 2))
        val good = assertNotNull(fresh.journalSpans).snapshot()
        val (first, second) = good.spans
        val malformed = listOf(
            fixture(3, listOf(legacy)),
            fixture(2, listOf(legacy, fresh), extension = extension(2, good)),
            fixture(2, listOf(legacy, fresh), extension = byteArrayOf(1) + ByteArray(31)),
            fixture(2, listOf(legacy, fresh), extension = extension(1, good.copy(spans = listOf(first)))),
            fixture(2, listOf(legacy, fresh), extension = extension(1, good.copy(spans = listOf(first, second, second)))),
            fixture(2, listOf(legacy, fresh), extension = extension(1, good.copy(spans = listOf(first, second.copy(ordinal = 0))))),
            fixture(2, listOf(legacy, fresh), extension = extension(1, good.copy(spans = listOf(first.copy(start = -1), second)))),
            fixture(2, listOf(legacy, fresh), extension = extension(1, good.copy(spans = listOf(first, second.copy(start = first.endExclusive))))),
            fixture(2, listOf(legacy, fresh), extension = extension(1, good.copy(spans = listOf(first, second.copy(start = second.start + 1))))),
            fixture(2, listOf(legacy, fresh), extension = extension(1, good.copy(spans = listOf(first, second.copy(endExclusive = second.start))))),
            fixture(2, listOf(legacy, fresh), extension = extension(1, good.copy(spans = listOf(first, second.copy(endExclusive = 65_537))))),
        )
        for (bytes in malformed) {
            file().writeBytes(bytes) // Every fixture has a valid outer SHA-256 checksum.
            val store = MeetingPlaybackMetadata({ tmp.root }, {})
            assertTrue(store.entries(legacy.sessionId).isEmpty()) // Never surface a partially decoded prefix.
            publish(store, fresh)
            assertFailsWith<MeetingPlaybackRevocationFailure> { store.revoke(legacy.sessionId) }
            assertContentEquals(bytes, file().readBytes())
        }
    }

    @Test fun `codec accepts the full UTF-16 limit but requires exact text and separator boundaries`() {
        val sample = row("new", 2)
        val prefix = assertNotNull(MeetingJournalUtteranceSpans.render(sample.pendingKey, 0, END, utterances(""))).text
        val (row, text) = withSpans(sample, "🚀" + "x".repeat(65_536 - prefix.length - 2))
        val store = MeetingPlaybackMetadata({ tmp.root }, {})
        publish(store, row)
        val candidate = assertNotNull(store.entries(row.sessionId).single().journalSpans)
        assertEquals(65_536, assertNotNull(candidate.verify(row.pendingKey, END, text)).last().endExclusive)
        val good = candidate.snapshot()
        assertNull(MeetingJournalUtteranceSpans.restore(good.copy(sha256Hex = "z".repeat(64)), 2))
        assertNull(MeetingJournalUtteranceSpans.restore(good, 1))
        // These ranges obey the encoded shape but break the text separator or a surrogate pair.
        val (first, second) = good.spans
        for (end in listOf(first.endExclusive - 1, text.indexOf("🚀") + 1)) {
            val forged = good.copy(spans = listOf(Span(0, 0, end), second.copy(start = end + 1)))
            file().writeBytes(fixture(2, listOf(row), extension(1, forged)))
            val decoded = assertNotNull(store.entries(row.sessionId).single().journalSpans)
            assertNull(decoded.verify(row.pendingKey, END, text))
        }
    }

    @Test fun `v2 write exceeding the existing byte cap preserves all v1 metadata and revocation`() {
        val rows = List(512) { index ->
            row("s".repeat(100), index + 1).copy(utterances = List(64) { MeetingPlaybackUtterance(it, 7, 19) })
        }
        val freshBase = row("new", 999).copy(utterances = List(64) { MeetingPlaybackUtterance(it, 7, 19) })
        val candidate = assertNotNull(MeetingJournalUtteranceSpans.render(freshBase.pendingKey, 0, END,
            List(64) { MeetingUtterance(7, 19, "Speaker", "Synthetic") })).candidate
        val fresh = freshBase.copy(journalSpans = candidate)
        val fitting = rows.indices.first { fixture(1, rows.take(it + 1)).size > 128 * 1024 }
        val legacy = rows.take(fitting)
        val v1 = fixture(1, legacy)
        assertTrue(fitting < 512)
        assertTrue(fixture(2, legacy + fresh, extension(1, candidate.snapshot())).size > 128 * 1024)
        file().writeBytes(v1)
        val store = MeetingPlaybackMetadata({ tmp.root }, {})
        publish(store, fresh)
        assertContentEquals(v1, file().readBytes())
        assertEquals(legacy, store.entries(legacy.first().sessionId))
        store.revoke(legacy.first().sessionId)
        assertTrue(store.entries(legacy.first().sessionId).isEmpty())
        publish(store, fresh)
        assertEquals(listOf(fresh), store.entries(fresh.sessionId))
    }

    private fun file() = File(tmp.root, MeetingPlaybackMetadata.FILE_NAME)

    private fun publish(store: MeetingPlaybackMetadata, row: MeetingPlaybackChunk) {
        val run = MeetingPendingChunks().begin(row.sessionId)
        store.begin(run)
        store.publish(run) { row }
        store.end(run)
    }

    private fun row(id: String, segment: Int) = MeetingPlaybackChunk(id, "pending-00000000000000-$segment.wav", END,
        "ab".repeat(32), listOf(MeetingPlaybackUtterance(0, 7, 19), MeetingPlaybackUtterance(1, 31, 63)))

    private fun withSpans(row: MeetingPlaybackChunk, firstText: String = "Synthetic speech"): Pair<MeetingPlaybackChunk, String> {
        val rendered = assertNotNull(MeetingJournalUtteranceSpans.render(row.pendingKey, 0, END, utterances(firstText)))
        return row.copy(journalSpans = rendered.candidate) to rendered.text
    }

    private fun utterances(firstText: String) = listOf(MeetingUtterance(7, 19, "Speaker", firstText),
        MeetingUtterance(31, 63, "Speaker B", "Synthetic second"))

    private fun fixture(version: Int, rows: List<MeetingPlaybackChunk>, extension: ByteArray = byteArrayOf()): ByteArray {
        val payload = packet {
            writeInt(0x4d543949); writeShort(version); writeShort(rows.size)
            for ((index, row) in rows.withIndex()) {
                writeUTF(row.sessionId); writeUTF(row.pendingKey); writeLong(row.committedEndOffsetMs)
                write(row.wavSha256Hex.hexToByteArray()); writeByte(row.utterances.size)
                for (u in row.utterances) { writeShort(u.startMs.toInt()); writeShort(u.endMs.toInt()) }
                if (version == 2) write(if (index == rows.lastIndex) extension else byteArrayOf(0))
            }
        }
        return payload + MessageDigest.getInstance("SHA-256").digest(payload)
    }

    private fun extension(flag: Int, encoded: MeetingJournalUtteranceSpans.Encoded): ByteArray = packet {
        writeByte(flag); write(encoded.sha256Hex.hexToByteArray())
        for (span in encoded.spans) { writeByte(span.ordinal); writeInt(span.start); writeInt(span.endExclusive) }
    }

    private fun packet(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().let { bytes -> DataOutputStream(bytes).use(block); bytes.toByteArray() }

    private companion object { const val END = 100L }
}
