package dev.aiharness.device

import androidx.core.util.AtomicFile
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

internal const val MAX_MEETING_PENDING_CHUNKS = 12

/** Recorder-side publication/selection fence. No file or speech work runs under this monitor. */
internal class MeetingPendingChunks(
    private val handoff: MeetingPendingChunkHandoff = MeetingPendingChunkHandoff(),
    private val write: (File, ByteArray) -> Boolean = ::writePendingWav,
    private val open: (File) -> InputStream = { it.inputStream() },
) {
    class Run(val sessionId: String, val generation: MeetingPendingChunkHandoff.Generation)
    class Selected(val run: Run, val file: File, val receipt: MeetingPendingChunkReceipt?)

    private var current: Run? = null
    private var publishing: String? = null
    // Only unpicked capture publications. Null permanently disqualifies this generation.
    private var deferredTail: MutableMap<String, MeetingPendingChunkReceipt>? = null
    private var selectionFenced = false
    private var lastDeferredEnd: Long? = null

    @Synchronized fun begin(sessionId: String, trackDeferredTail: Boolean = false): Run {
        check(current == null)
        deferredTail = if (trackDeferredTail) mutableMapOf() else null
        selectionFenced = false
        lastDeferredEnd = null
        return Run(sessionId, handoff.beginGeneration(sessionId)).also { current = it }
    }

    @Synchronized fun isLive(run: Run): Boolean = current === run

    @Synchronized fun abandonDeferredTail(run: Run) {
        if (current === run) deferredTail = null
    }

    @Synchronized fun fenceForDeferredStop(run: Run): Boolean {
        if (current !== run || selectionFenced || deferredTail == null) return false
        selectionFenced = true
        return true
    }

    @Synchronized fun isFenced(run: Run): Boolean = current === run && selectionFenced

    @Synchronized fun end(run: Run) {
        if (current !== run) return
        // The recorder joins capture before ending its run.
        check(publishing == null)
        handoff.invalidate(run.generation)
        deferredTail = null
        current = null
    }

    fun publish(run: Run, target: File, endOffsetMs: Long, samples: ShortArray, retain: Boolean) {
        val wav = PcmWav.encode(samples)
        val track = synchronized(this) { current === run && deferredTail != null }
        val receipt = if (retain || track) MeetingPendingChunkReceipt.fromRecorderWavBeforePublication(
            run.sessionId, target.name, endOffsetMs, wav,
        ) else null
        val freshTarget = track && runCatching { Files.notExists(target.toPath(), NOFOLLOW_LINKS) }.getOrDefault(false)
        val reservation = synchronized(this) {
            check(current === run && publishing == null)
            val slot = receipt?.takeIf { retain }?.let { handoff.register(run.generation, it) }
            // If a key is written again without admission, don't lend it an older unclaimed receipt.
            if (slot == null) handoff.acquire(run.generation, run.sessionId, target.name)
            publishing = target.name
            slot
        }
        var succeeded = false
        try {
            // Metadata rejection, full handoff, or non-retain does NOT suppress the normal WAV.
            succeeded = write(target, wav)
        } finally {
            synchronized(this) {
                if (reservation != null) handoff.completePublication(reservation, succeeded)
                deferredTail?.let { tail ->
                    val offset = target.name.removePrefix("pending-").substringBefore('-').toLongOrNull()
                    if (!succeeded || !freshTarget || retain || receipt == null || target.name in tail ||
                        tail.size >= MAX_MEETING_PENDING_CHUNKS || (lastDeferredEnd != null && offset != lastDeferredEnd)
                    ) {
                        deferredTail = null
                    } else {
                        tail[target.name] = receipt
                        lastDeferredEnd = endOffsetMs
                    }
                }
                publishing = null
            }
        }
    }

    /** A null selection defers polling, rather than taking the legacy branch during publication. */
    @Synchronized fun select(run: Run, file: File): Selected? {
        if (current !== run || selectionFenced || publishing == file.name) return null
        // Admission spends the identity even if cleanup never removes the WAV.
        deferredTail?.let { if (it.remove(file.name) == null) deferredTail = null }
        return Selected(run, file, handoff.acquire(run.generation, run.sessionId, file.name))
    }

    /** Validate only the known bounded tail. Disk bytes can reject, never mint provenance. */
    fun verifiedDeferredTail(run: Run, directory: File): List<MeetingDeferredChunk>? {
        val evidence = synchronized(this) {
            if (current !== run || !selectionFenced || publishing != null) return null
            deferredTail?.values?.toList()?.takeIf { it.isNotEmpty() } ?: return null
        }
        val keys = evidence.map { it.pendingChunkKey }
        if (!hasExactTail(directory, keys)) return null
        val confirmed = evidence.map { receipt ->
            val path = directory.resolve(receipt.pendingChunkKey).toPath()
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || attrs.size() != receipt.wavByteLength.toLong()) return null
            val wav = Files.newInputStream(path, NOFOLLOW_LINKS).use { readExact(it, receipt.wavByteLength) }
            if (MeetingPendingChunkReceipt.VerifiedWav.verify(receipt, run.sessionId, receipt.pendingChunkKey, wav) == null) return null
            receipt.deferredIdentity()
        }
        return confirmed.takeIf { hasExactTail(directory, keys) && isLive(run) }
    }

    private fun hasExactTail(directory: File, keys: List<String>): Boolean =
        directory.list { _, name -> name.startsWith("pending-") }?.toSet() == keys.toSet()

    class Decoded(val pcm: ShortArray, val verified: MeetingPendingChunkReceipt.VerifiedWav?)

    fun decode(selected: Selected): ShortArray = decodeWithLineage(selected).pcm

    fun decodeWithLineage(selected: Selected): Decoded {
        check(isLive(selected.run))
        val (file, receipt) = selected.file to selected.receipt
        if (receipt == null) return Decoded(PcmWav.decode(open(file).use { it.readBytes() }), null)
        val wav = open(file).use { readExact(it, receipt.wavByteLength) }
        val verified = MeetingPendingChunkReceipt.VerifiedWav.verify(
            receipt, selected.run.sessionId, file.name, wav,
        ) ?: throw ChangedPendingWav()
        check(isLive(selected.run))
        return Decoded(PcmWav.decode(verified.copyWavBytes()), verified)
    }
}

// A known mismatch fails this attempt without ASR or file cleanup. The one-shot receipt is not
// regenerated: explicit retry after terminal cleanup handles the remaining WAV as unverified legacy.
internal class ChangedPendingWav : IllegalStateException("待处理音频与录音收据不符；重试将按未校验缓存处理")

private fun readExact(input: InputStream, length: Int): ByteArray {
    val snapshot = ByteArray(length)
    try {
        DataInputStream(input).readFully(snapshot)
    } catch (_: EOFException) {
        throw ChangedPendingWav()
    }
    if (input.read() != -1) throw ChangedPendingWav()
    return snapshot
}

private fun writePendingWav(target: File, wav: ByteArray): Boolean {
    val atomic = AtomicFile(target)
    val output = atomic.startWrite()
    try {
        output.write(wav)
        atomic.finishWrite(output)
    } catch (failure: Throwable) {
        atomic.failWrite(output)
        throw failure
    }
    // AndroidX logs promotion errors rather than throwing. Don't publish a receipt if its
    // staging path remains or no base file is visible. The worker still verifies the exact bytes.
    return target.isFile && !File(target.path + ".new").exists()
}
