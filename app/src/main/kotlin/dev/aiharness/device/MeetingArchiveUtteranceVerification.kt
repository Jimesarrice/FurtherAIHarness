package dev.aiharness.device

import java.security.MessageDigest

/**
 * Must come from a trusted recorder source independent of both the journal and archive. The
 * endpoints are copied from one structured MeetingUtterance for this chunk, not parsed from text.
 * wavSha256Hex is the lowercase hex SHA-256 of the complete original encoded WAV, header included.
 * Constructing this value does not establish trust; the caller is responsible for its provenance.
 */
internal data class TrustedMeetingArchiveUtteranceBinding(
    val recordingSessionId: String,
    val committedPendingChunkKey: String,
    val committedEndOffsetMs: Long,
    val wavSha256Hex: String,
    val chunkLocalStartMs: Long,
    val chunkLocalEndMs: Long,
)

/** An exact, chunk-local interval, distinct from [ApproximateMeetingChunkLocation]. */
internal class VerifiedMeetingArchiveUtterance private constructor(
    val chunkLocalStartMs: Long,
    val chunkLocalEndMs: Long,
    private val verifiedWav: ByteArray,
) {
    fun copyWavBytes(): ByteArray = verifiedWav.copyOf()

    /** Copies the verified half-open interval as PCM data; this is not playback authorization. */
    fun copyPcmSamples(): ShortArray {
        // verify() binds these endpoints and the strict PCM16 mono layout to this private snapshot.
        // Endpoints are bounded by the floored duration (at most 10 s), so offsets fit in Int.
        val startSample = chunkLocalStartMs.toInt() * SAMPLES_PER_MS
        val endSample = chunkLocalEndMs.toInt() * SAMPLES_PER_MS
        return ShortArray(endSample - startSample) { index ->
            val offset = WAV_HEADER_BYTES + (startSample + index) * PCM_BYTES_PER_SAMPLE
            val low = verifiedWav[offset].toInt() and 0xff
            val high = verifiedWav[offset + 1].toInt()
            (low or (high shl 8)).toShort()
        }
    }

    companion object {
        /** Checks only the supplied bytes against the independent binding; never resolves a file. */
        fun verify(
            binding: TrustedMeetingArchiveUtteranceBinding,
            selectedRecordingSessionId: String,
            archiveBasename: String,
            archiveBytes: ByteArray,
        ): VerifiedMeetingArchiveUtterance? {
            if (selectedRecordingSessionId != binding.recordingSessionId ||
                !recordingSessionId.matches(selectedRecordingSessionId) ||
                !sha256Hex.matches(binding.wavSha256Hex)
            ) return null

            val startMs = binding.chunkLocalStartMs
            val endMs = binding.chunkLocalEndMs
            if (startMs < 0 || startMs >= endMs) return null
            if (archiveBytes.size !in MIN_VERIFIABLE_WAV_BYTES..MAX_RECORDER_WAV_BYTES) return null

            // Check header and digest against the same private snapshot used in the result.
            val snapshot = archiveBytes.copyOf()
            val timing = checkMeetingArchiveChunkMetadata(
                journalKey = binding.committedPendingChunkKey,
                committedEndOffset = binding.committedEndOffsetMs,
                archiveBasename = archiveBasename,
                header = snapshot.copyOfRange(0, WAV_HEADER_BYTES),
                actualLength = snapshot.size.toLong(),
            ) ?: return null
            if (endMs > timing.chunkDurationMs) return null

            val actualDigest = MessageDigest.getInstance("SHA-256").digest(snapshot)
            if (!MessageDigest.isEqual(binding.wavSha256Hex.hexToByteArray(), actualDigest)) return null
            return VerifiedMeetingArchiveUtterance(startMs, endMs, snapshot)
        }
    }
}

// Same ID grammar as MeetingFiles. Compare IDs verbatim, without normalization.
private val recordingSessionId = Regex("[A-Za-z0-9_-]{1,100}")
private val sha256Hex = Regex("[0-9a-f]{64}")
private const val WAV_HEADER_BYTES = 44
private const val SAMPLES_PER_MS = 16 // 16 kHz recorder PCM.
private const val PCM_BYTES_PER_SAMPLE = 2
// At most 160,000 samples; MT9B requires at least 1 ms.
private const val MIN_VERIFIABLE_WAV_BYTES = WAV_HEADER_BYTES + SAMPLES_PER_MS * PCM_BYTES_PER_SAMPLE
private const val MAX_RECORDER_WAV_BYTES = WAV_HEADER_BYTES + 160_000 * PCM_BYTES_PER_SAMPLE
