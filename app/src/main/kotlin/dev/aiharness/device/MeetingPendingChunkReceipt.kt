package dev.aiharness.device

import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Process-memory integrity receipt for a recorder-to-worker handoff, not proof of provenance by type.
 * The caller must keep the recorder-owned input stable and publish those exact bytes, making the
 * receipt available to the worker only after publication succeeds. The caller owns key uniqueness,
 * duplicate rejection and receipt invalidation, and must fence both sides to the live generation.
 * Never reconstruct a receipt from files or treat restored state as a trusted handoff. Any later
 * playback binding may be used only after successful retain; staging here does not establish that
 * publication, a journal commit, or retain happened.
 */
internal class MeetingPendingChunkReceipt private constructor(
    val recordingSessionId: String,
    val pendingChunkKey: String,
    val checkedEndOffsetMs: Long,
    val wavByteLength: Int,
    private val chunkDurationMs: Long,
    private val wavSha256: ByteArray,
) {
    companion object {
        /** Requires the recorder's encoded WAV before publication, never a later read. */
        fun fromRecorderWavBeforePublication(
            recordingSessionId: String,
            pendingChunkKey: String,
            endOffsetMs: Long,
            recorderOwnedWav: ByteArray,
        ): MeetingPendingChunkReceipt? {
            if (!RECORDING_SESSION_ID.matches(recordingSessionId) ||
                pendingChunkKey.length > MAX_PENDING_KEY_CHARS ||
                !pendingChunkKey.startsWith(PENDING_PREFIX) ||
                recorderOwnedWav.size !in MIN_WAV_BYTES..MAX_WAV_BYTES
            ) return null

            // MT9B checks the key, exact recorder WAV layout and checked end offset. Its archive
            // basename argument here is a derived string only, not a file or a source of trust.
            val timing = checkMeetingArchiveChunkMetadata(
                journalKey = pendingChunkKey,
                committedEndOffset = endOffsetMs,
                archiveBasename = "audio-${pendingChunkKey.removePrefix(PENDING_PREFIX)}",
                header = recorderOwnedWav.copyOfRange(0, WAV_HEADER_BYTES),
                actualLength = recorderOwnedWav.size.toLong(),
            ) ?: return null

            return MeetingPendingChunkReceipt(
                recordingSessionId, pendingChunkKey, endOffsetMs, recorderOwnedWav.size,
                timing.chunkDurationMs, sha256(recorderOwnedWav),
            )
        }
    }

    internal fun deferredIdentity() = MeetingDeferredChunk(pendingChunkKey, wavByteLength, wavSha256.toHexString())

    internal class VerifiedWav private constructor(
        private val receipt: MeetingPendingChunkReceipt,
        private val snapshot: ByteArray,
    ) {
        /** Use this copy as the worker's decode input; do not reread the source. */
        fun copyWavBytes(): ByteArray = snapshot.copyOf()

        /** Only stage an exact, complete mapping to the structured ASR list in its original order. */
        fun stageArchive(result: List<MeetingUtterance>): StagedArchiveChunk? =
            StagedArchiveChunk.capture(this, result)

        internal class StagedArchiveChunk private constructor(
            private val first: StagedArchiveUtterance,
            private val byteLength: Int,
            private val intervals: List<MeetingPlaybackUtterance>,
        ) {
            fun verifyRetained(sessionId: String, archive: File): MeetingPlaybackChunk? {
                val path = archive.toPath()
                val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (!attrs.isRegularFile || attrs.size() != byteLength.toLong()) return null
                val wav = ByteArray(byteLength)
                DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use { input ->
                    input.readFully(wav)
                    if (input.read() != -1) return null
                }
                // MT9H checks header, identity and the original pre-publication digest once;
                // every other interval was already bounded by that exact WAV in capture().
                first.verifyRetainedWav(sessionId, archive.name, wav) ?: return null
                val binding = first.binding
                return MeetingPlaybackChunk(sessionId, binding.committedPendingChunkKey,
                    binding.committedEndOffsetMs, binding.wavSha256Hex, intervals)
            }

            companion object {
                fun capture(verified: VerifiedWav, result: List<MeetingUtterance>): StagedArchiveChunk? {
                    if (result.size !in 1..MAX_PLAYBACK_UTTERANCES) return null
                    val first = StagedArchiveUtterance.capture(verified, result.first()) ?: return null
                    val receipt = verified.receipt
                    val intervals = result.mapIndexed { ordinal, u ->
                        if (u.startMs < 0 || u.startMs >= u.endMs || u.endMs > receipt.chunkDurationMs) return null
                        MeetingPlaybackUtterance(ordinal, u.startMs, u.endMs)
                    }
                    return StagedArchiveChunk(first, receipt.wavByteLength, intervals)
                }
            }
        }

        /** In-memory MT9H bridge; holds only metadata, not the WAV or utterance. */
        internal class StagedArchiveUtterance private constructor(
            internal val binding: TrustedMeetingArchiveUtteranceBinding,
        ) {
            /**
             * Checks only supplied bytes. A host must establish a fresh journal commit, successful
             * retention, current generation, independent identity and delete/restore fences.
             */
            fun verifyRetainedWav(
                selectedRecordingSessionId: String,
                archiveBasename: String,
                retainedWav: ByteArray,
            ): VerifiedMeetingArchiveUtterance? = VerifiedMeetingArchiveUtterance.verify(
                binding, selectedRecordingSessionId, archiveBasename, retainedWav,
            )

            companion object {
                /** Pass one structured result from decoding this verified worker snapshot. */
                fun capture(verifiedWav: VerifiedWav, utterance: MeetingUtterance): StagedArchiveUtterance? {
                    val receipt = verifiedWav.receipt
                    val (startMs, endMs) = utterance
                    if (startMs < 0 || startMs >= endMs || endMs > receipt.chunkDurationMs) return null
                    return StagedArchiveUtterance(TrustedMeetingArchiveUtteranceBinding(
                        recordingSessionId = receipt.recordingSessionId,
                        committedPendingChunkKey = receipt.pendingChunkKey,
                        committedEndOffsetMs = receipt.checkedEndOffsetMs,
                        wavSha256Hex = receipt.wavSha256.toHexString(),
                        chunkLocalStartMs = startMs,
                        chunkLocalEndMs = endMs,
                    ))
                }
            }
        }

        companion object {
            /** The selected identity must come independently from the caller's live handoff. */
            fun verify(
                receipt: MeetingPendingChunkReceipt,
                selectedRecordingSessionId: String,
                selectedPendingChunkKey: String,
                laterWav: ByteArray,
            ): VerifiedWav? {
                if (selectedRecordingSessionId != receipt.recordingSessionId ||
                    selectedPendingChunkKey != receipt.pendingChunkKey ||
                    laterWav.size !in MIN_WAV_BYTES..MAX_WAV_BYTES ||
                    laterWav.size != receipt.wavByteLength
                ) return null

                // Only this snapshot is hashed and returned. Matching the whole WAV also binds
                // the header and timing already checked by MT9B at receipt creation.
                val snapshot = laterWav.copyOf()
                if (!MessageDigest.isEqual(receipt.wavSha256, sha256(snapshot))) return null
                return VerifiedWav(receipt, snapshot)
            }
        }
    }
}

private val RECORDING_SESSION_ID = Regex("[A-Za-z0-9_-]{1,100}")
private const val PENDING_PREFIX = "pending-"
// Max MT9B key: prefix + 19 offset digits + separator + 10 segment digits + extension.
private const val MAX_PENDING_KEY_CHARS = 42
private const val WAV_HEADER_BYTES = 44
private const val MIN_WAV_BYTES = WAV_HEADER_BYTES + 16 * 2 // At least one whole ms.
private const val MAX_WAV_BYTES = WAV_HEADER_BYTES + 160_000 * 2

private fun sha256(wav: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(wav)
