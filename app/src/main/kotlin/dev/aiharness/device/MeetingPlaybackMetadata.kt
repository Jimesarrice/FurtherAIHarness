package dev.aiharness.device

import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal class MeetingPlaybackRevocationFailure(cause: Exception) :
    IllegalStateException("会议回放元数据撤销失败；已阻止当前会议清理或恢复步骤", cause)

internal data class MeetingPlaybackUtterance(val ordinal: Int, val startMs: Long, val endMs: Long)

internal data class MeetingPlaybackChunk(
    val sessionId: String,
    val pendingKey: String,
    val committedEndOffsetMs: Long,
    val wavSha256Hex: String,
    val utterances: List<MeetingPlaybackUtterance>,
    val journalSpans: MeetingJournalUtteranceSpans? = null,
)

/**
 * Optional MT9I metadata, under noBackupFilesDir (outside ordinary file-tool roots, not a
 * same-UID security boundary). One bounded, checksummed file; no eviction, repair or backfill.
 * Readers get metadata only, not playback permission or proof the archive still matches. In
 * particular an unobserved, byte-identical generic file-tool restore is not distinguishable.
 * The application's singleton MeetingFiles owns this monitor and the generation gate.
 */
internal class MeetingPlaybackMetadata(
    private val directory: () -> File,
    private val syncParent: (File) -> Unit = ::syncPlaybackDirectory,
) {
    private var live: MeetingPendingChunks.Run? = null
    private var revocationFailed = false
    private var verificationEpoch = Any()

    /** A bounded metadata observation, tied to this store and its managed revocation epoch. */
    internal class VerificationSnapshot private constructor(
        private val owner: MeetingPlaybackMetadata,
        private val epoch: Any,
        val sessionId: String,
        val chunks: List<MeetingPlaybackChunk>,
    ) {
        /** The action must be a short in-memory state transition; no I/O, verification or waits. */
        fun <T> withCurrentFence(store: MeetingPlaybackMetadata, action: () -> T): T? = synchronized(store) {
            if (owner !== store || epoch !== store.verificationEpoch || store.revocationFailed) null else action()
        }

        companion object {
            fun capture(owner: MeetingPlaybackMetadata, sessionId: String): VerificationSnapshot? = synchronized(owner) {
                val chunks = owner.entries(sessionId)
                if (chunks.isEmpty()) return@synchronized null
                VerificationSnapshot(owner, owner.verificationEpoch, sessionId, java.util.Collections.unmodifiableList(
                    chunks.map { it.copy(utterances = java.util.Collections.unmodifiableList(it.utterances.toList())) },
                ))
            }
        }
    }

    internal fun snapshotForVerification(sessionId: String): VerificationSnapshot? = VerificationSnapshot.capture(this, sessionId)

    @Synchronized fun begin(run: MeetingPendingChunks.Run) { live = run }
    @Synchronized fun end(run: MeetingPendingChunks.Run) { if (live === run) live = null }
    @Synchronized fun isLive(run: MeetingPendingChunks.Run): Boolean = live === run

    // Validation is performed by the caller only after a fresh append and successful retain.
    // Check the generation again under the same monitor as revocation after reading the archive.
    @Synchronized fun publish(run: MeetingPendingChunks.Run, validate: () -> MeetingPlaybackChunk?) {
        if (live !== run || revocationFailed) return
        try {
            val file = storeFile()
            val rows = read(file) ?: emptyList()
            if (rows.size >= MAX_CHUNKS) return
            val chunk = validate() ?: return
            if (chunk.sessionId != run.sessionId || rows.any { it.sessionId == chunk.sessionId && it.pendingKey == chunk.pendingKey }) return
            // Payload is synced before the atomic commit. Loss of this optional addition after
            // power loss is acceptable. Revocation, unlike issuance, also syncs the directory.
            write(file, rows + chunk)
        } catch (_: Exception) {
            // Optional: do not affect the existing recording, transcript or archive.
        }
    }

    // An archive transition retires runtime observations/issuance, not the saved index.
    @Synchronized fun retireRuntime(id: String) {
        verificationEpoch = Any()
        if (live?.sessionId == id) live = null
    }

    @Synchronized fun revoke(id: String) {
        retireRuntime(id) // Even a no-op or failed managed revoke retires prior observations.
        try {
            val file = storeFile()
            val rows = read(file) ?: return  // No authoritative file; a temp file is never read.
            val remaining = rows.filterNot { it.sessionId == id }
            if (remaining.size != rows.size) write(file, remaining)
            // Also sync if no row was found: an earlier operation may have renamed the new
            // contents but failed its directory sync. Never remove the authoritative file.
            syncParent(file.parentFile!!)
        } catch (e: Exception) {
            revocationFailed = true // Keep uncertain eligibility hidden for the rest of this process.
            throw MeetingPlaybackRevocationFailure(e)
        }
    }

    /** Internal test seam. No media or journal reads. */
    @Synchronized fun entries(id: String): List<MeetingPlaybackChunk> = try {
        if (revocationFailed) emptyList() else read(storeFile()).orEmpty().filter { it.sessionId == id }
    } catch (_: Exception) { emptyList() }

    private fun storeFile(): File {
        val dir = directory()
        check(Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).isDirectory)
        return File(dir, FILE_NAME)
    }

    private fun read(file: File): List<MeetingPlaybackChunk>? {
        val path = file.toPath()
        val attrs = try { Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { return null }
        check(attrs.isRegularFile && attrs.size() in (HEADER_SIZE + DIGEST_SIZE).toLong()..MAX_BYTES.toLong())
        val bytes = ByteArray(attrs.size().toInt())
        DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use {
            it.readFully(bytes)
            check(it.read() == -1)
        }
        val payloadSize = bytes.size - DIGEST_SIZE
        val digest = MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, payloadSize) }.digest()
        check(MessageDigest.isEqual(digest, bytes.copyOfRange(payloadSize, bytes.size)))
        return DataInputStream(ByteArrayInputStream(bytes, 0, payloadSize)).use { input ->
            check(input.readInt() == MAGIC)
            val version = input.readUnsignedShort()
            check(version == VERSION_AUDIO_ONLY || version == VERSION_JOURNAL_SPANS)
            val count = input.readUnsignedShort()
            check(count <= MAX_CHUNKS)
            val seen = mutableSetOf<Pair<String, String>>()
            List(count) {
                val id = input.readUTF(); val key = input.readUTF(); val end = input.readLong()
                val hash = ByteArray(DIGEST_SIZE).also { input.readFully(it) }.toHexString()
                val size = input.readUnsignedByte()
                check(size in 1..MAX_PLAYBACK_UTTERANCES && seen.add(id to key))
                val utterances = List(size) { ordinal ->
                    MeetingPlaybackUtterance(ordinal, input.readUnsignedShort().toLong(), input.readUnsignedShort().toLong())
                }
                val spans = if (version == VERSION_JOURNAL_SPANS) readSpans(input, size) else null
                MeetingPlaybackChunk(id, key, end, hash, utterances, spans).also { check(valid(it)) }
            }.also { check(input.read() == -1) }
        }
    }

    // The v2 extension has a strict presence byte. The enclosing utterance count bounds the
    // extension, so no independently sized or partial mapping can be decoded.
    private fun readSpans(input: DataInputStream, utteranceCount: Int): MeetingJournalUtteranceSpans? {
        return when (input.readUnsignedByte()) {
            0 -> null
            1 -> {
                val hash = ByteArray(DIGEST_SIZE).also { input.readFully(it) }.toHexString()
                val spans = List(utteranceCount) {
                    MeetingJournalUtteranceSpans.Span(input.readUnsignedByte(), input.readInt(), input.readInt())
                }
                checkNotNull(MeetingJournalUtteranceSpans.restore(MeetingJournalUtteranceSpans.Encoded(hash, spans), utteranceCount))
            }
            else -> error("Invalid meeting journal span flag")
        }
    }

    private fun writeSpans(output: DataOutputStream, spans: MeetingJournalUtteranceSpans?) {
        val encoded = spans?.snapshot()
        output.writeByte(if (encoded == null) 0 else 1)
        if (encoded == null) return
        output.write(encoded.sha256Hex.hexToByteArray())
        for (span in encoded.spans) {
            output.writeByte(span.ordinal)
            output.writeInt(span.start)
            output.writeInt(span.endExclusive)
        }
    }

    private fun write(file: File, rows: List<MeetingPlaybackChunk>) {
        val buffer = ByteArrayOutputStream()
        // Audio-only writes can keep v1; revoking a full v1 store never needs extra space.
        val version = if (rows.any { it.journalSpans != null }) VERSION_JOURNAL_SPANS else VERSION_AUDIO_ONLY
        DataOutputStream(buffer).use { output ->
            output.writeInt(MAGIC); output.writeShort(version); output.writeShort(rows.size)
            for (row in rows) {
                check(valid(row))
                output.writeUTF(row.sessionId); output.writeUTF(row.pendingKey); output.writeLong(row.committedEndOffsetMs)
                output.write(row.wavSha256Hex.hexToByteArray()); output.writeByte(row.utterances.size)
                // Both versions encode the original zero-based ASR audio ordinal by position.
                for (utterance in row.utterances) {
                    output.writeShort(utterance.startMs.toInt()); output.writeShort(utterance.endMs.toInt())
                }
                if (version == VERSION_JOURNAL_SPANS) writeSpans(output, row.journalSpans)
                if (buffer.size() + DIGEST_SIZE > MAX_BYTES) throw IOException("Meeting metadata size limit")
            }
        }
        val payload = buffer.toByteArray()
        val temp = File(file.path + ".tmp").toPath()
        Files.deleteIfExists(temp)
        try {
            FileChannel.open(temp, CREATE_NEW, WRITE).use { channel ->
                val output = Channels.newOutputStream(channel)
                output.write(payload)
                output.write(MessageDigest.getInstance("SHA-256").digest(payload))
                channel.force(true)
            }
            Files.move(temp, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(temp) }
            throw e
        }
    }

    private fun valid(row: MeetingPlaybackChunk): Boolean {
        val start = KEY.matchEntire(row.pendingKey)?.groupValues?.get(1)?.toLongOrNull() ?: return false
        val duration = row.committedEndOffsetMs - start
        return ID.matches(row.sessionId) && row.committedEndOffsetMs > start && duration in 1L..10_000L &&
            HASH.matches(row.wavSha256Hex) && row.utterances.size in 1..MAX_PLAYBACK_UTTERANCES &&
            row.journalSpans?.hasCount(row.utterances.size) != false &&
            row.utterances.withIndex().all { (index, u) ->
                u.ordinal == index && u.startMs >= 0 && u.startMs < u.endMs && u.endMs <= duration
            }
    }

    companion object {
        internal const val FILE_NAME = "meeting-playback-metadata"
        private const val MAGIC = 0x4d543949 // MT9I
        private const val VERSION_AUDIO_ONLY = 1
        private const val VERSION_JOURNAL_SPANS = 2
        private const val HEADER_SIZE = 8
        private const val DIGEST_SIZE = 32
        private const val MAX_BYTES = 128 * 1024
        private const val MAX_CHUNKS = 512
        private val ID = Regex("[A-Za-z0-9_-]{1,100}")
        private val KEY = Regex("pending-([0-9]{14,19})-[1-9][0-9]{0,9}\\.wav")
        private val HASH = Regex("[a-f0-9]{64}")
    }
}

internal const val MAX_PLAYBACK_UTTERANCES = 64

private fun syncPlaybackDirectory(dir: File) {
    val fd = Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
    try {
        check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
        Os.fsync(fd)
    } finally { Os.close(fd) }
}
