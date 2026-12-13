package dev.aiharness.device

import dev.aiharness.device.MeetingTranscriptRowProjection.Block
import dev.aiharness.device.MeetingTranscriptRowProjection.Journal
import dev.aiharness.device.MeetingTranscriptRowProjection.Page
import dev.aiharness.device.MeetingTranscriptRowProjection.Record
import dev.aiharness.device.MeetingTranscriptRowProjection.RowId
import dev.aiharness.device.MeetingTranscriptRowProjection.Snapshot
import dev.aiharness.device.MeetingTranscriptRowProjection.VerificationRequest
import dev.aiharness.device.MeetingTranscriptRowProjection.VerificationResult.MatchedSnapshot
import dev.aiharness.device.MeetingTranscriptRowProjection.VerificationResult.Unavailable
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingPlaybackRequestVerificationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `duplicate multiline rows bind different original subsecond intervals`() {
        val observed = mutableListOf<MeetingPlaybackUtterance>()
        val f = fixture { observed += it }
        val snapshot = f.publish()
        val rows = snapshot.blocks.filterIsInstance<Block.Utterance>()
        assertEquals(2, rows.size)
        assertEquals(rows[0].text, rows[1].text)
        assertTrue(rows[0].text.contains('\n'))
        assertEquals(MatchedSnapshot, f.complete(f.begin(snapshot, 1)))
        assertEquals(MatchedSnapshot, f.complete(f.begin(snapshot, 0)))
        assertEquals(f.chunk.utterances.reversed(), observed)
    }

    @Test fun `synthetic PCM distinguishes equal length windows behind identical rows`() {
        val f = fixture(secondEndMs = 55)
        val snapshot = f.publish()
        val rows = snapshot.blocks.filterIsInstance<Block.Utterance>()
        assertEquals(2, rows.size)
        assertEquals(rows[0].text, rows[1].text) // Includes both formatted timestamps.
        val expected = listOf(firstWindow(), fixedSamples(688, 880)) // [43,55) ms at 16 kHz.
        assertEquals(expected[0].size, expected[1].size)
        assertTrue(!expected[0].contentEquals(expected[1]))

        for (index in rows.indices) {
            val match = f.begin(snapshot, index)
            assertEquals(MatchedSnapshot, f.completePcm(match, expected[index]))
            assertEquals(Unavailable, f.complete(match))
            assertEquals(Unavailable, f.completePcm(match, expected[index]))
            val swap = f.begin(snapshot, index)
            assertEquals(Unavailable, f.completePcm(swap, expected[1 - index]))
            assertEquals(Unavailable, f.completePcm(swap, expected[index]))
            assertEquals(Unavailable, f.complete(swap))
        }
        val digestOnly = f.begin(snapshot)
        assertEquals(MatchedSnapshot, f.complete(digestOnly))
        assertEquals(Unavailable, f.completePcm(digestOnly, expected[0]))
    }

    @Test fun `synthetic PCM rejects one changed sample and invalid expected lengths`() {
        val f = fixture()
        val snapshot = f.publish()
        val expected = firstWindow()
        val changed = expected.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toShort() }
        for (invalid in listOf(changed, ShortArray(0), expected.copyOf(expected.size - 1), ShortArray(160_001))) {
            val request = f.begin(snapshot)
            assertEquals(Unavailable, f.completePcm(request, invalid))
            assertEquals(Unavailable, f.completePcm(request, expected))
            assertEquals(Unavailable, f.complete(request))
        }
    }

    @Test fun `synthetic PCM still requires an exact archive binding and strict WAV`() {
        val f = fixture()
        val snapshot = f.publish()
        val expected = firstWindow()
        assertEquals(Unavailable, f.completePcm(f.begin(snapshot), expected, session = OTHER))
        assertEquals(Unavailable, f.completePcm(f.begin(snapshot), expected, basename = "audio-00000000000000-2.wav"))
        // A different sample outside the requested window must still fail the whole-WAV digest.
        val substituted = f.wav.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        val request = f.begin(snapshot)
        assertEquals(Unavailable, f.completePcm(request, expected, bytes = substituted))
        assertEquals(Unavailable, f.completePcm(request, expected))

        val malformed = f.wav.copyOf().also { it[0] = 0 }
        val truncated = f.wav.copyOf(f.wav.size - 2)
        for (invalid in listOf(malformed, truncated)) {
            // Even a matching digest and enough bytes for the target interval cannot bypass the layout check.
            f.store.revoke(SESSION)
            seed(f.store, f.chunk.copy(wavSha256Hex = digest(invalid)))
            assertEquals(Unavailable, f.completePcm(f.begin(f.publish()), expected, bytes = invalid))
        }
    }

    @Test fun `synthetic PCM cannot publish against an identical replacement snapshot`() =
        race(comparePcm = true) { f, snapshot, old ->
            assertEquals(Unavailable, f.complete(old))
            val replacement = f.publish()
            assertEquals(snapshot.transcript, replacement.transcript)
            f.begin(replacement)
        }

    @Test fun `synthetic PCM cannot publish after revocation with no replacement slot`() =
        race(comparePcm = true) { f, snapshot, _ ->
            // Keep the publication and slot unchanged to exercise the metadata fence alone.
            f.store.revoke(OTHER)
            assertNull(f.projection.beginVerification(f.page, snapshot, f.row(snapshot)))
            null
        }

    @Test fun `ordinary publication with exact rows never issues and still retires the previous request`() {
        val f = fixture()
        val old = f.begin(f.publish())
        val display = assertNotNull(f.projection.publish(f.displayRequest(), f.record.text, f.journal, listOf(f.chunk)))
        val row = f.row(display)
        assertNotNull(f.projection.resolveForTest(f.page, display, row))
        assertNull(f.projection.beginVerification(f.page, display, row))
        assertEquals(Unavailable, f.complete(old))
    }

    @Test fun `missing ambiguous mismatched and spanless records cannot issue`() {
        val f = fixture()
        for (journal in listOf(null, Journal(SESSION, emptyList()), Journal(OTHER, listOf(f.record)),
            Journal(SESSION, listOf(f.record, f.record.copy(text = ""))),
            Journal(SESSION, listOf(f.record.copy(committedEndOffsetMs = END - 1))),
            Journal(SESSION, listOf(f.record.copy(text = f.record.text.reversed()))))) {
            val plain = f.publish(journal = journal)
            assertEquals(listOf(Block.Plain(f.record.text)), plain.blocks)
            assertNull(f.projection.beginVerification(f.page, plain, RowId()))
        }
        f.store.revoke(SESSION)
        seed(f.store, f.chunk.copy(journalSpans = null))
        assertEquals(listOf(Block.Plain(f.record.text)), f.publish().blocks)
    }

    @Test fun `wrong store page snapshot or row cannot displace a valid request`() {
        val f = fixture()
        val other = temp.newFolder()
        val foreign = MeetingPlaybackMetadata({ other }, syncParent = {})
        seed(foreign, f.chunk)
        assertNull(foreign.snapshotForVerification(OTHER))
        val snapshot = f.publish()
        val row = f.row(snapshot)
        val current = f.begin(snapshot)
        assertNull(f.projection.publishForVerification(f.displayRequest(), f.record.text, f.journal,
            assertNotNull(foreign.snapshotForVerification(SESSION))))
        assertNull(f.projection.beginVerification(Page(SESSION), snapshot, row))
        assertNull(f.projection.beginVerification(f.page, Snapshot(snapshot.transcript, snapshot.blocks), row))
        assertNull(f.projection.beginVerification(f.page, snapshot, RowId()))
        assertEquals(Unavailable, f.complete(VerificationRequest()))
        assertEquals(MatchedSnapshot, f.complete(current))
    }

    @Test fun `success and failed verification each consume the request`() {
        val f = fixture()
        val snapshot = f.publish()
        val successful = f.begin(snapshot)
        assertEquals(MatchedSnapshot, f.complete(successful))
        assertEquals(Unavailable, f.complete(successful))
        val failed = f.begin(snapshot)
        assertEquals(Unavailable, f.complete(failed, session = OTHER))
        assertEquals(Unavailable, f.complete(failed))
    }

    @Test fun `rejects wrong name bad bounds invalid layout and same size substitution`() {
        val f = fixture()
        val snapshot = f.publish()
        assertEquals(Unavailable, f.complete(f.begin(snapshot), basename = "audio-00000000000000-2.wav"))
        for (invalid in listOf(ByteArray(43), ByteArray(320_045), f.wav.copyOf().also { it[100] = (it[100].toInt() xor 1).toByte() })) {
            assertEquals(Unavailable, f.complete(f.begin(snapshot), bytes = invalid))
        }
        f.store.revoke(SESSION)
        val malformed = f.wav.copyOf().also { it[0] = 0 }
        seed(f.store, f.chunk.copy(wavSha256Hex = digest(malformed)))
        assertEquals(Unavailable, f.complete(f.begin(f.publish()), bytes = malformed))
        f.store.revoke(SESSION)
        val shorter = PcmWav.encode(ShortArray(16 * 100))
        seed(f.store, f.chunk.copy(wavSha256Hex = digest(shorter)))
        assertEquals(Unavailable, f.complete(f.begin(f.publish()), bytes = shorter))
    }

    @Test fun `in flight duplicate cannot claim and an old completion cannot consume its successor`() = race { f, snapshot, old ->
        assertEquals(Unavailable, f.complete(old))
        f.begin(snapshot, 1)
    }

    @Test fun `identical new snapshot retires an in flight request`() = race { f, snapshot, _ ->
        val replacement = f.publish()
        assertEquals(snapshot.transcript, replacement.transcript)
        assertNull(f.projection.beginVerification(f.page, replacement, f.row(snapshot)))
        assertNull(f.projection.beginVerification(f.page, snapshot, f.row(snapshot)))
        f.begin(replacement)
    }

    @Test fun `leave and reopen the same meeting cannot publish the in flight result`() = race { f, snapshot, _ ->
        val originalPage = f.page
        f.projection.leave(originalPage)
        assertNull(f.projection.beginVerification(originalPage, snapshot, f.row(snapshot)))
        f.page = f.projection.open(SESSION)
        val replacement = f.publish()
        f.projection.leave(originalPage)
        f.begin(replacement)
    }

    @Test fun `revocation then identical reissuance leaves in flight request stale`() = race { f, snapshot, _ ->
        val staleMetadata = assertNotNull(f.store.snapshotForVerification(SESSION))
        f.store.revoke(SESSION)
        assertNull(f.store.snapshotForVerification(SESSION))
        seed(f.store, f.chunk)
        assertNull(f.projection.beginVerification(f.page, snapshot, f.row(snapshot)))
        assertNull(f.projection.publishForVerification(f.displayRequest(), f.record.text, f.journal, staleMetadata))
        f.begin(f.publish())
    }

    @Test fun `revoke without matching records still retires in flight verification`() = race { f, snapshot, _ ->
        f.store.revoke(OTHER)
        assertNull(f.projection.beginVerification(f.page, snapshot, f.row(snapshot)))
        f.begin(f.publish())
    }

    @Test fun `sync failure retires in flight verification and remains sticky after recovery`() = race { f, snapshot, _ ->
        f.failSync = true
        assertFailsWith<MeetingPlaybackRevocationFailure> { f.store.revoke(OTHER) }
        f.failSync = false
        f.store.revoke(OTHER)
        assertNull(f.store.snapshotForVerification(SESSION))
        assertNull(f.projection.beginVerification(f.page, snapshot, f.row(snapshot)))
        null
    }

    private fun race(
        comparePcm: Boolean = false,
        replace: (Fixture, Snapshot, VerificationRequest) -> VerificationRequest?,
    ) {
        val claimed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val claims = AtomicInteger()
        val f = fixture {
            if (claims.incrementAndGet() == 1) {
                claimed.countDown()
                assertTrue(release.await(10, SECONDS), "fixture barrier must run outside both locks")
            }
        }
        val snapshot = f.publish()
        val old = f.begin(snapshot)
        val worker = FutureTask {
            if (comparePcm) f.completePcm(old, firstWindow()) else f.complete(old)
        }
        Thread(worker, "synthetic-meeting-verification").apply { isDaemon = true; start() }
        val next = try {
            assertTrue(claimed.await(10, SECONDS))
            replace(f, snapshot, old)
        } finally { release.countDown() }
        assertEquals(Unavailable, worker.get(10, SECONDS))
        assertEquals(Unavailable, f.complete(old))
        if (comparePcm) assertEquals(Unavailable, f.completePcm(old, firstWindow()))
        assertEquals(1, claims.get(), "the old request was claimed exactly once")
        if (next != null) {
            val result = if (comparePcm) f.completePcm(next, firstWindow()) else f.complete(next)
            assertEquals(MatchedSnapshot, result, "old completion cannot consume its replacement")
            assertEquals(2, claims.get())
        }
    }

    private fun fixture(secondEndMs: Long = 68, onClaim: ((MeetingPlaybackUtterance) -> Unit)? = null) =
        Fixture(secondEndMs, onClaim)

    private inner class Fixture(secondEndMs: Long, onClaim: ((MeetingPlaybackUtterance) -> Unit)?) {
        val wav = PcmWav.encode(ShortArray((16 * END).toInt()) { (it * 31).toShort() })
        private val directory = temp.newFolder()
        var failSync = false
        val store = MeetingPlaybackMetadata({ directory }, syncParent = { if (failSync) throw IOException("fixture sync failure") })
        val projection = MeetingTranscriptRowProjection(store, onClaim)
        var page = projection.open(SESSION)
        private val speech = listOf(MeetingUtterance(7, 19, "Speaker", "same\nutterance"),
            MeetingUtterance(43, secondEndMs, "Speaker", "same\nutterance"))
        private val spans = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, 0, END, speech))
        val record = Record(KEY, END, spans.text)
        val journal = Journal(SESSION, listOf(record))
        val chunk = MeetingPlaybackChunk(SESSION, KEY, END, digest(wav),
            speech.mapIndexed { index, u -> MeetingPlaybackUtterance(index, u.startMs, u.endMs) }, spans.candidate)
        init { seed(store, chunk) }

        fun displayRequest() = assertNotNull(projection.begin(page))
        fun publish(journal: Journal? = this.journal) = assertNotNull(projection.publishForVerification(displayRequest(),
            record.text, journal, assertNotNull(store.snapshotForVerification(SESSION))))
        fun row(snapshot: Snapshot, index: Int = 0) = snapshot.blocks.filterIsInstance<Block.Utterance>()[index].id
        fun begin(snapshot: Snapshot, index: Int = 0) = assertNotNull(projection.beginVerification(page, snapshot, row(snapshot, index)))
        fun complete(request: VerificationRequest, session: String = SESSION, basename: String = ARCHIVE, bytes: ByteArray = wav) =
            projection.completeVerification(request, session, basename, bytes)

        fun completePcm(
            request: VerificationRequest,
            expected: ShortArray,
            session: String = SESSION,
            basename: String = ARCHIVE,
            bytes: ByteArray = wav,
        ) = projection.completeVerificationForSyntheticPcmFixture(request, session, basename, bytes, expected)
    }

    // Independent oracle: fixed half-open sample indexes, no WAV decoding or production offsets.
    private fun firstWindow() = fixedSamples(112, 304) // [7,19) ms at 16 kHz.

    private fun fixedSamples(start: Int, endExclusive: Int) =
        ShortArray(endExclusive - start) { (31 * start + 31 * it).toShort() }

    private fun seed(store: MeetingPlaybackMetadata, row: MeetingPlaybackChunk) {
        val run = MeetingPendingChunks().begin(row.sessionId)
        store.begin(run)
        store.publish(run) { row }
        store.end(run)
        assertEquals(listOf(row), store.entries(row.sessionId))
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private companion object {
        const val SESSION = "synthetic-meeting"
        const val OTHER = "other-meeting"
        const val KEY = "pending-00000000000000-1.wav"
        const val ARCHIVE = "audio-00000000000000-1.wav"
        const val END = 1_000L
    }
}
