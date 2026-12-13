package dev.aiharness.device

import java.io.DataInputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * One visit for a host-admitted live claim. The host holds exclusive recorder/inference admission
 * until this call unwinds, even if a cancelled inference cannot return promptly. This helper does
 * not admit, renew or replay a claim, or schedule the remaining chunks. Failures are manual-only.
 */
internal class MeetingDeferredDrain(private val nowElapsedMs: () -> Long) {
    interface Host {
        /** Live job, lease, local-only eligibility, exact source and no stop/cancel/revocation. */
        fun isCurrent(ticket: MeetingDeferredTickets.Ticket): Boolean

        /** Select the exact chunk without opening audio. Null means no safe selection. */
        fun select(ticket: MeetingDeferredTickets.Ticket, chunk: MeetingDeferredChunk): Selection?

        suspend fun transcribeLocal(pcm: ShortArray): List<MeetingUtterance>
    }

    sealed interface Selection {
        data object Committed : Selection

        /** Bound by the host to the selected claim, exact pending chunk and journal checkpoint. */
        interface Pending : Selection {
            /** Supply one stream from the exact host-resolved pending source, not a ticket path. */
            fun openWav(): InputStream

            /**
             * Under the host's owner lock, atomically recheck current authority (including expiry
             * and stop) and the selected chunk/checkpoint with the journal commit. A prior
             * [Host.isCurrent] is not a fence. Return false without writing on rejection. The
             * host alone may clean up the exact source, and only AFTER a known commit. A throw
             * can mean an ambiguous write; no post-commit work or retry is allowed.
             */
            fun commitIfCurrent(endOffsetMs: Long, result: List<MeetingUtterance>): Boolean
        }
    }

    enum class Outcome { Complete, VisitLimit, SoftDeadline, AuthorityLost, ManualRecovery }

    /** A host detected authority loss at a native boundary, not an inference or write failure. */
    class AuthorityLost : Exception()

    /** Append-only visit. The soft deadline stops starting work, not an in-flight commit. */
    suspend fun visit(
        ticket: MeetingDeferredTickets.Ticket,
        stopStartingAtElapsedMs: Long,
        host: Host,
    ): Outcome = when (val result = visitWindow(ticket, stopStartingAtElapsedMs, host, 0, null)) {
        Outcome.SoftDeadline -> Outcome.VisitLimit // Retain the single-visit contract.
        else -> result
    }

    /**
     * Ordered windows of the same validated ticket, under a single uninterrupted host admission.
     * Advance only after a full successful window. [afterKnownAppend] runs only for this drain's
     * own successful append, under the same admission, and must fence its own mutations. No
     * cursor escapes this call; a failed completion leaves the remaining chunks for manual use.
     */
    suspend fun drainClaim(
        ticket: MeetingDeferredTickets.Ticket,
        stopStartingAtElapsedMs: Long,
        host: Host,
        afterKnownAppend: suspend (MeetingDeferredChunk) -> Boolean,
    ): Outcome {
        require(ticket.chunks.size in 1..MAX_MEETING_PENDING_CHUNKS)
        for (start in ticket.chunks.indices step MAX_CHUNKS_PER_VISIT) {
            val result = visitWindow(ticket, stopStartingAtElapsedMs, host, start, afterKnownAppend)
            if (result != Outcome.VisitLimit) return result
        }
        error("Deferred windows did not cover the claim")
    }

    private suspend fun visitWindow(
        ticket: MeetingDeferredTickets.Ticket,
        stopStartingAtElapsedMs: Long,
        host: Host,
        start: Int,
        afterKnownAppend: (suspend (MeetingDeferredChunk) -> Boolean)?,
    ): Outcome {
        val context = currentCoroutineContext()
        fun stop(startingWork: Boolean): Outcome? {
            context.ensureActive()
            val current = host.isCurrent(ticket)
            context.ensureActive()
            val now = nowElapsedMs()
            return when {
                !current || now >= ticket.expiresAtElapsedMs -> Outcome.AuthorityLost
                startingWork && now >= stopStartingAtElapsedMs -> Outcome.SoftDeadline
                else -> null
            }
        }

        try {
            // Claim validation guarantees the ticket's order. Committed keys consume a slot too;
            // in particular, don't scan arbitrarily far ahead to find two uncommitted chunks.
            val end = minOf(start + MAX_CHUNKS_PER_VISIT, ticket.chunks.size)
            for (index in start until end) {
                val chunk = ticket.chunks[index]
                stop(startingWork = true)?.let { return it }
                when (val selection = host.select(ticket, chunk)) {
                    Selection.Committed -> continue
                    null -> return Outcome.ManualRecovery
                    is Selection.Pending -> {
                        stop(startingWork = true)?.let { return it }
                        val wav = readExactWav(selection, chunk.wavBytes) ?: return Outcome.ManualRecovery
                        val end = verifiedEndOffset(chunk, wav) ?: return Outcome.ManualRecovery
                        val pcm = PcmWav.decode(wav)
                        stop(startingWork = true)?.let { return it }
                        val result = host.transcribeLocal(pcm)
                        stop(startingWork = false)?.let { return it }
                        if (!selection.commitIfCurrent(end, result)) return Outcome.ManualRecovery
                        if (afterKnownAppend != null) {
                            // Finish the admitted chunk even at the soft cutoff, but never spend a
                            // confirmed append after hard expiry or authority loss.
                            stop(startingWork = false)?.let { return it }
                            val completed = afterKnownAppend(chunk)
                            context.ensureActive()
                            if (!completed) return stop(startingWork = false) ?: Outcome.ManualRecovery
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: AuthorityLost) {
            context.ensureActive()
            return Outcome.AuthorityLost
        } catch (_: Exception) {
            context.ensureActive()
            return Outcome.ManualRecovery
        }
        return if (ticket.chunks.size - start > MAX_CHUNKS_PER_VISIT) Outcome.VisitLimit else Outcome.Complete
    }

    private companion object {
        const val MAX_CHUNKS_PER_VISIT = 2
        const val WAV_HEADER_BYTES = 44
        const val PCM_BYTES_PER_MS = 32 // 16 kHz mono PCM16
        const val MAX_WAV_BYTES = WAV_HEADER_BYTES + 320_000

        fun readExactWav(selection: Selection.Pending, size: Int): ByteArray? {
            if (size !in (WAV_HEADER_BYTES + PCM_BYTES_PER_MS)..MAX_WAV_BYTES || size % 2 != 0) return null
            val wav = ByteArray(size)
            return selection.openWav().use { stream ->
                DataInputStream(stream).readFully(wav)
                if (stream.read() == -1) wav else null
            }
        }

        fun verifiedEndOffset(chunk: MeetingDeferredChunk, wav: ByteArray): Long? {
            val suffix = chunk.key.removePrefix("pending-")
            val start = suffix.substringBefore('-').toLongOrNull() ?: return null
            val duration = (wav.size - WAV_HEADER_BYTES) / PCM_BYTES_PER_MS.toLong()
            if (start > Long.MAX_VALUE - duration) return null
            val end = start + duration
            checkMeetingArchiveChunkMetadata(
                journalKey = chunk.key,
                committedEndOffset = end,
                archiveBasename = "audio-$suffix", // Derived solely for validation, never for I/O.
                header = wav.copyOfRange(0, WAV_HEADER_BYTES),
                actualLength = wav.size.toLong(),
            ) ?: return null
            val captured = MessageDigest.getInstance("SHA-256").digest(wav).toHexString()
            return end.takeIf { captured == chunk.captureSha256 }
        }
    }
}
