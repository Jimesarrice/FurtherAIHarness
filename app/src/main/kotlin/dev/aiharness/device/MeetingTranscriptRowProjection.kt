package dev.aiharness.device

import java.util.Collections

/**
 * Display rows do not confer playback authority. A host that binds a managed journal and a
 * current metadata fence may consume one verification request and crop that exact archive snapshot.
 * This does not observe arbitrary filesystem mutations or same-byte restores outside the host.
 */
internal class MeetingTranscriptRowProjection(
    private val verificationStore: MeetingPlaybackMetadata? = null,
    private val afterVerificationClaimed: ((MeetingPlaybackUtterance) -> Unit)? = null,
) {
    class Page internal constructor(internal val recordingSessionId: String)
    class Request internal constructor()
    class RowId internal constructor()
    class VerificationRequest internal constructor()
    enum class VerificationResult { MatchedSnapshot, Unavailable }

    /**
     * Complete, ordered exact records from this recording, as seen by the display projection.
     * The caller must establish provenance and handle raw journal ambiguity (e.g. duplicate JSON
     * fields) before supplying records. Pass null if that evidence or the record boundaries are lost.
     */
    data class Journal(val recordingSessionId: String, val records: List<Record>)
    data class Record(val key: String?, val committedEndOffsetMs: Long?, val text: String)

    sealed interface Block {
        val text: String

        data class Plain(override val text: String) : Block
        data class Utterance(override val text: String, val id: RowId) : Block
    }

    class Snapshot internal constructor(val transcript: String, blocks: List<Block>) {
        val blocks: List<Block> = Collections.unmodifiableList(ArrayList(blocks))
    }

    /** Lookup seam for tests; not a path, time range or playback token. */
    data class RowLocation(val recordingSessionId: String, val pendingKey: String, val ordinal: Int)

    private class Publication(
        val snapshot: Snapshot,
        val locations: Map<RowId, RowLocation> = emptyMap(),
        val fence: MeetingPlaybackMetadata.VerificationSnapshot? = null,
        val candidates: Map<RowId, Candidate> = emptyMap(),
    )
    private class Candidate(val binding: TrustedMeetingArchiveUtteranceBinding, val utterance: MeetingPlaybackUtterance)
    private class VerificationSlot(
        val request: VerificationRequest,
        val publication: Publication,
        val candidate: Candidate,
        var claimed: Boolean = false,
    )

    private var page: Page? = null
    private var pending: Request? = null
    private var current: Publication? = null
    private var verification: VerificationSlot? = null

    @Synchronized
    fun open(recordingSessionId: String): Page = Page(recordingSessionId).also {
        page = it
        pending = null
        current = null
        verification = null
    }

    @Synchronized
    fun leave(owner: Page) {
        if (page !== owner) return
        page = null
        pending = null
        current = null
        verification = null
    }

    /** Supersedes earlier requests, but the displayed snapshot stays current until replaced. */
    @Synchronized
    fun begin(owner: Page): Request? = if (page === owner) Request().also { pending = it } else null

    /** Skip host reads unless this request belongs to the selected recording. */
    @Synchronized
    internal fun isCurrentFor(request: Request, recordingSessionId: String): Boolean =
        pending === request && page?.recordingSessionId == recordingSessionId

    /** Inputs must remain stable during this call. A request may publish at most once. */
    fun publish(
        request: Request,
        expectedTranscript: String,
        journal: Journal? = null,
        metadata: List<MeetingPlaybackChunk> = emptyList(),
    ): Snapshot? = publish(request, expectedTranscript, journal, metadata, null)

    /** Publishes a fenced set of candidates, not a playback grant. */
    fun publishForVerification(
        request: Request,
        expectedTranscript: String,
        journal: Journal?,
        metadata: MeetingPlaybackMetadata.VerificationSnapshot,
    ): Snapshot? = publish(request, expectedTranscript, journal, metadata.chunks, metadata)

    private fun publish(
        request: Request,
        expectedTranscript: String,
        journal: Journal?,
        metadata: List<MeetingPlaybackChunk>,
        fence: MeetingPlaybackMetadata.VerificationSnapshot?,
    ): Snapshot? {
        val owner = synchronized(this) { if (pending === request) page else null } ?: return null
        val projected = project(owner.recordingSessionId, expectedTranscript, journal, metadata, fence)
        fun commit(): Snapshot? = synchronized(this) {
            if (page !== owner || pending !== request) return@synchronized null
            pending = null
            current = projected
            verification = null
            projected.snapshot
        }
        if (fence == null) return commit()
        val store = verificationStore ?: return null
        if (fence.sessionId != owner.recordingSessionId) return null
        return fence.withCurrentFence(store, ::commit)
    }

    fun beginVerification(owner: Page, snapshot: Snapshot, id: RowId): VerificationRequest? {
        val store = verificationStore ?: return null
        val publication = synchronized(this) { current?.takeIf { page === owner && it.snapshot === snapshot } }
            ?: return null
        val candidate = publication.candidates[id] ?: return null
        return publication.fence?.withCurrentFence(store) {
            synchronized(this) {
                if (page !== owner || current !== publication) return@synchronized null
                VerificationRequest().also { verification = VerificationSlot(it, publication, candidate) }
            }
        }
    }

    /** Only supplied fixture bytes are checked; a match is not playback authorization. */
    fun completeVerification(
        request: VerificationRequest,
        selectedRecordingSessionId: String,
        archiveBasename: String,
        bytes: ByteArray,
    ): VerificationResult = completeVerification(request, selectedRecordingSessionId, archiveBasename, bytes, null)

    /**
     * Synthetic fixtures only. The independent expected samples must stay stable during the call.
     * Only a match verdict leaves this method; it cannot authorize playback.
     */
    fun completeVerificationForSyntheticPcmFixture(
        request: VerificationRequest,
        selectedRecordingSessionId: String,
        archiveBasename: String,
        bytes: ByteArray,
        expectedSamples: ShortArray,
    ): VerificationResult = completeVerification(request, selectedRecordingSessionId, archiveBasename, bytes, expectedSamples)

    private fun completeVerification(
        request: VerificationRequest,
        selectedRecordingSessionId: String,
        archiveBasename: String,
        bytes: ByteArray,
        expectedSamples: ShortArray?,
    ): VerificationResult = consume(request) { candidate ->
        afterVerificationClaimed?.invoke(candidate.utterance)
        val verified = VerifiedMeetingArchiveUtterance.verify(
            candidate.binding, selectedRecordingSessionId, archiveBasename, bytes,
        )
        if (verified != null && (expectedSamples == null || matchesSyntheticPcm(verified, expectedSamples))) {
            VerificationResult.MatchedSnapshot
        } else VerificationResult.Unavailable
    } ?: VerificationResult.Unavailable

    /** Read and crop only the private snapshot bound to this particular one-shot request. */
    fun verifyForPlayback(request: VerificationRequest, readArchive: (String) -> ByteArray): ShortArray? =
        consume(request) { candidate ->
            val binding = candidate.binding
            val name = meetingArchiveBasename(binding.committedPendingChunkKey) ?: return@consume null
            VerifiedMeetingArchiveUtterance.verify(binding, binding.recordingSessionId, name, readArchive(name))
                ?.copyPcmSamples()
        }

    @Synchronized
    fun archiveCandidate(owner: Page, snapshot: Snapshot, id: RowId): String? = current
        ?.takeIf { page === owner && it.snapshot === snapshot }?.candidates?.get(id)
        ?.binding?.committedPendingChunkKey?.let(::meetingArchiveBasename)

    private fun <T> consume(request: VerificationRequest, checkArchive: (Candidate) -> T?): T? {
        val store = verificationStore ?: return null
        val slot = synchronized(this) { verification?.takeIf { it.request === request && !it.claimed } }
            ?: return null
        val fence = checkNotNull(slot.publication.fence)
        // Always take the metadata monitor first when both are needed. Claim before running any work.
        val claimed = fence.withCurrentFence(store) {
            synchronized(this) {
                if (verification !== slot || current !== slot.publication || slot.claimed) false
                else { slot.claimed = true; true }
            }
        } == true
        if (!claimed) return null
        try {
            val result = checkArchive(slot.candidate)
            return fence.withCurrentFence(store) {
                synchronized(this) {
                    if (verification === slot && current === slot.publication) result else null
                }
            }
        } finally {
            synchronized(this) { if (verification === slot) verification = null }
        }
    }

    private fun matchesSyntheticPcm(verified: VerifiedMeetingArchiveUtterance, expectedSamples: ShortArray): Boolean {
        val sampleCount = (verified.chunkLocalEndMs - verified.chunkLocalStartMs) * FIXTURE_SAMPLES_PER_MS
        // Verify bounds and exact length before allocating the crop, with both monitors released.
        if (sampleCount !in 1..MAX_FIXTURE_SAMPLES || expectedSamples.size.toLong() != sampleCount) return false
        return verified.copyPcmSamples().contentEquals(expectedSamples)
    }

    @Synchronized
    fun resolveForTest(owner: Page, snapshot: Snapshot, id: RowId): RowLocation? =
        current?.takeIf { page === owner && it.snapshot === snapshot }?.locations?.get(id)

    private fun project(
        sessionId: String,
        transcript: String,
        journal: Journal?,
        metadata: List<MeetingPlaybackChunk>,
        fence: MeetingPlaybackMetadata.VerificationSnapshot?,
    ): Publication {
        fun plain() = Publication(Snapshot(
            transcript, if (transcript.isEmpty()) emptyList() else listOf(Block.Plain(transcript)),
        ))

        if (journal == null || journal.recordingSessionId != sessionId || !SESSION_ID.matches(sessionId) ||
            transcript.length > MAX_TEXT_UNITS || journal.records.size > MAX_RECORDS ||
            metadata.size !in 1..MAX_CHUNKS
        ) return plain()

        val recordCounts = mutableMapOf<String, Int>()
        val visible = ArrayList<Record>()
        var remaining = MAX_TEXT_UNITS
        for (record in journal.records) {
            if (record.text.length > remaining || (record.key?.length ?: 0) > MAX_KEY_UNITS) return plain()
            remaining -= record.text.length // Count blank records too, before filtering.
            record.key?.let { recordCounts[it] = (recordCounts[it] ?: 0) + 1 }
            if (record.text.isNotBlank()) visible += record
        }
        // Same ordered join as MeetingFiles.render, without any further normalization or parsing.
        if (visible.joinToString("\n") { it.text } != transcript) return plain()

        val chunks = mutableMapOf<String, MeetingPlaybackChunk>()
        val duplicates = mutableSetOf<String>()
        for (chunk in metadata) {
            if (chunk.sessionId != sessionId || chunk.pendingKey.length > MAX_KEY_UNITS) return plain()
            if (chunks.put(chunk.pendingKey, chunk) != null) duplicates += chunk.pendingKey
        }

        val blocks = ArrayList<Block>()
        val locations = mutableMapOf<RowId, RowLocation>()
        val candidates = mutableMapOf<RowId, Candidate>()
        for ((index, record) in visible.withIndex()) {
            if (index != 0) blocks += Block.Plain("\n")
            val key = record.key
            val chunk = if (key != null && recordCounts[key] == 1 && key !in duplicates) chunks[key] else null
            val spans = chunk?.let { verifiedSpans(record, it) }
            if (spans == null) {
                blocks += Block.Plain(record.text)
                continue
            }
            val verifiedChunk = checkNotNull(chunk)
            for (span in spans) {
                if (span.ordinal != 0) blocks += Block.Plain("\n") // Verified MT9K separator.
                val id = RowId()
                locations[id] = RowLocation(sessionId, verifiedChunk.pendingKey, span.ordinal)
                if (fence != null) {
                    val utterance = verifiedChunk.utterances[span.ordinal]
                    candidates[id] = Candidate(TrustedMeetingArchiveUtteranceBinding(
                        sessionId, verifiedChunk.pendingKey, verifiedChunk.committedEndOffsetMs,
                        verifiedChunk.wavSha256Hex, utterance.startMs, utterance.endMs,
                    ), utterance)
                }
                blocks += Block.Utterance(record.text.substring(span.start, span.endExclusive), id)
            }
        }
        return if (locations.isEmpty()) plain() else Publication(Snapshot(transcript, blocks), locations, fence, candidates)
    }

    private fun verifiedSpans(record: Record, chunk: MeetingPlaybackChunk): List<MeetingJournalUtteranceSpans.Span>? {
        if (record.committedEndOffsetMs != chunk.committedEndOffsetMs) return null
        val spans = chunk.journalSpans ?: return null // No backfill for v1 or spanless v2 rows.
        val audioOrdinals = chunk.utterances
        if (!spans.hasCount(audioOrdinals.size) || audioOrdinals.withIndex().any { (i, row) -> row.ordinal != i }) {
            return null
        }
        return spans.verify(chunk.pendingKey, chunk.committedEndOffsetMs, record.text)
    }

    private companion object {
        val SESSION_ID = Regex("[A-Za-z0-9_-]{1,100}")
        const val MAX_TEXT_UNITS = 1024 * 1024 // UTF-16 code units; no file reads here.
        const val MAX_RECORDS = 4096
        const val MAX_CHUNKS = 512 // MT9L codec limit.
        const val MAX_KEY_UNITS = 128 // MT9K fingerprint limit.
        const val FIXTURE_SAMPLES_PER_MS = 16L // Strict 16 kHz mono layout verified before use.
        const val MAX_FIXTURE_SAMPLES = 10_000L * FIXTURE_SAMPLES_PER_MS
    }
}
