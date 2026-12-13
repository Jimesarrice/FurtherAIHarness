package dev.aiharness.device

import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Only identities from the exact live capture offer; never construct these from a later disk scan. */
internal data class MeetingDeferredChunk(val key: String, val wavBytes: Int, val captureSha256: String)

internal enum class MeetingDeferredTrigger { Charging, DeviceIdle }

internal interface MeetingDeferredRegistration {
    fun register(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean
    fun isRegistered(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean
    fun cancel(trigger: MeetingDeferredTrigger, nonce: UUID)
    /** Read-only occupancy check. Does not establish ownership of an unknown registration. */
    fun isSlotOccupied(trigger: MeetingDeferredTrigger): Boolean
}

/**
 * A single app-internal slot, shared by callers in the app's ordinary process. Neither storage
 * nor this monitor isolates same-UID code. Claiming is only ticket admission: the host still owns
 * route/source/asset checks, exclusive recorder/inference admission and the pre-commit fence.
 */
internal class MeetingDeferredTickets(
    noBackupFilesDir: File,
    private val scheduler: MeetingDeferredRegistration,
    private val nowElapsedMs: () -> Long,
    private val syncDirectory: (File) -> Unit = ::syncDeferredDirectory,
    private val createMarker: (Path) -> Unit = { Files.createFile(it) },
) {
    class Offer private constructor(
        internal val source: MeetingDeferredDrainPolicy.Source,
        internal val expiresAtElapsedMs: Long,
        internal val chunks: List<MeetingDeferredChunk>,
    ) {
        @Volatile internal var used = false // Written under ownerLock; the stop host may read.

        companion object {
            /**
             * Caller attests this is a stopped, newly offered run and supplies capture identities.
             * Expiry uses elapsed realtime; non-persisted Android jobs cannot survive a reboot.
             */
            fun fromStoppedRun(
                source: MeetingDeferredDrainPolicy.Source,
                route: MeetingDeferredDrainPolicy.Route,
                retainAudio: Boolean,
                expiresAtElapsedMs: Long,
                chunks: List<MeetingDeferredChunk>,
            ): Offer? {
                if (route != MeetingDeferredDrainPolicy.Route.LocalOnly || retainAudio ||
                    chunks.size !in 1..MAX_CHUNKS) return null
                val snapshot = java.util.Collections.unmodifiableList(chunks.toList())
                if (!valid(source, expiresAtElapsedMs, snapshot)) return null
                return Offer(source, expiresAtElapsedMs, snapshot)
            }
        }
    }

    data class Ticket internal constructor(
        val nonce: UUID,
        val source: MeetingDeferredDrainPolicy.Source,
        val expiresAtElapsedMs: Long,
        val chunks: List<MeetingDeferredChunk>,
    )

    // These are process-local identities, not persisted admission. A diagnostic read or a
    // copied/recovered Ticket cannot open a dispatch. One successful claim binds at most once.
    private var confirmedInProcess: Pair<UUID, Offer>? = null // recordLock
    private var liveClaim: Ticket? = null // recordLock
    private var liveDispatch: Dispatch? = null // recordLock

    internal inner class Dispatch internal constructor(
        internal val ticket: Ticket,
        internal val confirmedOffer: Offer,
        job: kotlinx.coroutines.Job,
        private val mayRun: () -> Boolean,
    ) : AutoCloseable {
        private var job: kotlinx.coroutines.Job? = job // recordLock
        private var executionJob: kotlinx.coroutines.Job? = null // recordLock

        override fun close() {
            checkMeetingDeferredIoThread()
            synchronized(recordLock) {
                job = null
                executionJob = null
            }
        }

        fun isCurrent(): Boolean = commitWhileClaimed { true }

        /** At most one composed execution, even across executor instances. Its Job is also fenced. */
        internal fun tryBeginExecution(job: kotlinx.coroutines.Job): Boolean = commitWhileClaimed {
            if (executionJob != null || !job.isActive) false
            else { executionJob = job; true }
        }

        private fun liveJobs() = mayRun() && job?.isActive == true && executionJob?.isActive != false

        /** Caller holds the source/journal fences. Only the bounded final append runs here. */
        internal fun commitWhileClaimed(append: () -> Boolean): Boolean = whileClaimed(append)

        /** Only the final atomic replacement, after staging outside the record fence. */
        internal fun replaceProjectedTranscriptWhileClaimed(replace: () -> Boolean): Boolean = whileClaimed(replace)

        /** Same exclusion with revoke as append. Caller holds the source/journal fences and has
         * already confirmed projection and validated the exact WAV. Only the final unlink here. */
        internal fun removeProjectedWavWhileClaimed(remove: () -> Boolean): Boolean = whileClaimed(remove)

        // Never acquire another host lock, read WAVs, or suspend inside the record monitor.
        private fun whileClaimed(mutate: () -> Boolean): Boolean {
            checkMeetingDeferredIoThread()
            return synchronized(recordLock) {
                if (liveDispatch !== this || !liveJobs() || ticket.nonce == blockedNonce ||
                    readSafely() != Record(Phase.Claimed, ticket) ||
                    nowElapsedMs() >= ticket.expiresAtElapsedMs || liveDispatch !== this || !liveJobs()
                ) false else mutate()
            }
        }
    }

    /** Bind the actual delivery's Job. Binding grants no resource admission or permission to run. */
    internal fun bindDispatch(
        ticket: Ticket, job: kotlinx.coroutines.Job, mayRun: () -> Boolean = { true },
    ): Dispatch? {
        checkMeetingDeferredIoThread()
        return synchronized(recordLock) {
            val (nonce, offer) = confirmedInProcess ?: return null
            if (nonce != ticket.nonce || liveClaim !== ticket || liveDispatch != null ||
                !job.isActive || !mayRun() || ticket.nonce == blockedNonce ||
                readSafely() != Record(Phase.Claimed, ticket) || nowElapsedMs() >= ticket.expiresAtElapsedMs
            ) null else Dispatch(ticket, offer, job, mayRun).also { liveDispatch = it }
        }
    }

    private enum class Phase(val code: Int) { Registering(1), Armed(2), Claimed(3), Terminal(4) }
    private data class Record(val phase: Phase, val ticket: Ticket? = null)

    private val file = File(noBackupFilesDir, "meeting-deferred-ticket.v1").toPath()
    private val marker = file.resolveSibling("${file.fileName}.next")
    private val stage = file.resolveSibling("${file.fileName}.swap")

    sealed interface ArmResult {
        data class Armed(val nonce: UUID) : ArmResult
        data object NotArmed : ArmResult
        data class CleanupFailed(val durableRevokeFailed: Boolean, val cancellationFailed: Boolean) : ArmResult
    }

    /** Low-level entry point used by ticket/dispatch fixtures without an Android callback owner. */
    fun armConfirmed(offer: Offer, confirmedOffer: Offer): UUID? =
        if (offer !== confirmedOffer) null else
            (armConfirmed(offer, UUID.randomUUID(), { true }, { timely -> timely() }) as? ArmResult.Armed)?.nonce

    /** The receiver owner reserves [nonce] before calling this. Its non-blocking gate may close
     * while a registration is in flight. Only [publish] can hand authority to that owner, and
     * it runs outside recordLock so it can take the recorder/source fences in their usual order. */
    internal fun armConfirmed(
        offer: Offer,
        nonce: UUID,
        mayContinue: () -> Boolean,
        publish: (timely: () -> Boolean) -> Boolean,
    ): ArmResult = ownerLock.withLock {
        fun timely() = offer.expiresAtElapsedMs > nowElapsedMs() && mayContinue()
        val ticket = synchronized(recordLock) {
            if (offer.used || !timely() || readSafely()?.phase != Phase.Terminal) return ArmResult.NotArmed
            offer.used = true
            val next = Ticket(nonce, offer.source, offer.expiresAtElapsedMs, offer.chunks)
            if (!writeSafely(Record(Phase.Registering, next))) return ArmResult.CleanupFailed(true, false)
            next
        }

        var published = false
        val rollback: ArmResult
        try {
            // No record lock during registration. An early callback can close the owner's
            // provisional gate even while a platform registration is still outstanding.
            val both = MeetingDeferredTrigger.entries.all { trigger ->
                timely() && schedulerResult { scheduler.register(trigger, nonce) }
            }
            val promoted = both && synchronized(recordLock) {
                val expected = Record(Phase.Registering, ticket)
                if (timely() && readSafely() == expected && nonce != blockedNonce && hasPair(nonce) &&
                    timely() && readSafely() == expected && nonce != blockedNonce &&
                    writeSafely(Record(Phase.Armed, ticket))) {
                    confirmedInProcess = nonce to offer
                    true
                } else false
            }
            published = promoted && publish(::timely)
        } finally {
            rollback = if (published) ArmResult.Armed(nonce) else {
                val durable = synchronized(recordLock) {
                    clearLiveAuthority(nonce)
                    val current = readSafely()
                    when {
                        current?.phase == Phase.Terminal -> true // An early ticket claim already denied it.
                        current?.ticket == ticket -> invalidate(nonce)
                        else -> false.also { blockedNonce = nonce }
                    }
                }
                // Even if durable revocation failed, remove any exact jobs exposed by this
                // attempt. Its process-local gate is never reopened by a late callback.
                val cancelled = cancelPair(nonce)
                if (durable && cancelled) ArmResult.NotArmed
                else ArmResult.CleanupFailed(!durable, !cancelled)
            }
        }
        rollback
    }

    /** No rescheduling, audio access, or invocation of work. Android must supply the delivery ID. */
    fun claim(trigger: MeetingDeferredTrigger, nonce: UUID, mayClaim: (() -> Boolean)? = null): Ticket? {
        val cancel = synchronized(recordLock) {
            if (mayClaim?.invoke() == false) return null
            val current = readSafely() ?: return null
            val ticket = current.ticket ?: return null
            if (ticket.nonce != nonce || nonce == blockedNonce) return null
            when (current.phase) {
                Phase.Registering -> {
                    invalidate(nonce) // Registrar owns cancellation of this attempt.
                    return null
                }
                Phase.Armed -> {
                    // A lost registration, reboot, mismatched or no-longer-scheduled callback is
                    // terminal. Both legs must still belong to this ticket at dispatch.
                    if (ticket.expiresAtElapsedMs <= nowElapsedMs() || !hasPair(nonce, first = trigger)) {
                        // The live owner handles exact terminal cleanup, including selected-leg
                        // acknowledgement. Only the low-level ticket path cleans up here.
                        if (mayClaim != null) return null
                        invalidate(nonce)
                    } else if (mayClaim?.invoke() == false) {
                        return null
                    } else if (writeSafely(Record(Phase.Claimed, ticket))) {
                        liveClaim = ticket
                        liveDispatch = null
                        return ticket
                    } else {
                        blockedNonce = nonce
                        false
                    }
                }
                Phase.Claimed, Phase.Terminal -> false
            }
        }
        if (cancel) ownerLock.withLock { cancelPair(nonce) }
        return null
    }

    /** For owner UI/lifecycle reconciliation only; never use this as an admission decision. */
    fun currentTicket(): Ticket? = synchronized(recordLock) { readSafely()?.ticket }

    /** True only after durable invalidation and cancellation of the exact nonce's other jobs. */
    fun revoke(nonce: UUID): Boolean = ownerLock.withLock {
        synchronized(recordLock) {
            val current = readSafely() ?: return false
            if (current.ticket?.nonce != nonce) return false
            clearLiveAuthority(nonce)
            if (!invalidate(nonce)) return false
        }
        cancelPair(nonce)
    }

    enum class Reconciliation {
        Active, NothingToRetire, Retired,
        DurableRetirementUnconfirmed, CancellationUnconfirmed, UnknownRegistration,
    }

    /** Explicit foreground retirement only. The slot snapshot must be taken inside ownerLock:
     * arming holds it through final publication. No recorder/source locks may be taken here. */
    internal fun reconcile(reconcileLive: () -> Reconciliation?): Reconciliation = ownerLock.withLock {
        checkMeetingDeferredIoThread()
        reconcileLive()?.let { return it }
        val nonce = synchronized(recordLock) {
            val current = readSafely() ?: return Reconciliation.DurableRetirementUnconfirmed
            current.ticket?.nonce?.also {
                // There is no live delivery owner. Registering, Armed and Claimed are stale
                // regardless of the old elapsed clock (including after a reboot/reset).
                if (!invalidate(it)) return Reconciliation.DurableRetirementUnconfirmed
                clearLiveAuthority(it)
            }
        }
        if (nonce != null) {
            return if (cancelPair(nonce)) Reconciliation.Retired else Reconciliation.CancellationUnconfirmed
        }
        // No durable nonce remains. An interrupted/failed cancel can leave a reserved ID
        // occupied until Android removes it (e.g. on reboot). Never infer authority to cancel
        // from an ID, or report the slot clear when lookup fails or ownership is unknown.
        if (schedulerResult { MeetingDeferredTrigger.entries.none(scheduler::isSlotOccupied) }) {
            Reconciliation.NothingToRetire
        } else Reconciliation.UnknownRegistration
    }

    /** Uses the same exact live receipt as managed withdrawal. Only closes the nonblocking
     * gate under ownerLock; the delivery owner may cancel its runner after leaving that lock. */
    internal fun reconcileOwned(retirement: Retirement, closeGate: () -> Unit): Reconciliation {
        check(ownerLock.isHeldByCurrentThread)
        if (nowElapsedMs() < retirement.offer.expiresAtElapsedMs) return Reconciliation.Active
        closeGate()
        return when {
            retireOwned(retirement, skip = null, waitForOwner = false) -> Reconciliation.Retired
            retirement.durable -> Reconciliation.CancellationUnconfirmed
            else -> Reconciliation.DurableRetirementUnconfirmed
        }
    }

    /** A receipt for one live registrar attempt. This is never reconstructed from disk.
     * Progress is kept under ownerLock so a failed platform cancel can be retried after Terminal. */
    internal class Retirement(val nonce: UUID, val offer: Offer) {
        internal var durable = false
        internal val cancelled = mutableSetOf<MeetingDeferredTrigger>()
    }

    /** Managed callers may hold recorder/projection. They must not wait for the arm owner.
     * Their process-local gate is already closed even if this non-waiting attempt fails. */
    internal fun retireOwned(
        retirement: Retirement, skip: MeetingDeferredTrigger?, waitForOwner: Boolean,
    ): Boolean {
        checkMeetingDeferredIoThread()
        if (waitForOwner) ownerLock.lock() else if (!ownerLock.tryLock()) return false
        try {
            val (nonce, offer) = retirement.let { it.nonce to it.offer }
            if (!retirement.durable) synchronized(recordLock) {
                val live = confirmedInProcess
                if (live?.first != nonce || live.second !== offer) return false
                val ticket = readSafely()?.ticket
                if (ticket?.nonce != nonce || ticket.source != offer.source) return false
                // Only the exact owner can invalidate. Keep the owner identity on failure so
                // an explicit same-process retry can try again, without reopening dispatch.
                if (!invalidate(nonce)) return false
                clearLiveAuthority(nonce)
                retirement.durable = true
            }
            for (trigger in MeetingDeferredTrigger.entries) {
                if (trigger != skip && trigger !in retirement.cancelled &&
                    schedulerResult { scheduler.cancel(trigger, nonce); true }) retirement.cancelled.add(trigger)
            }
            return MeetingDeferredTrigger.entries.all { it == skip || it in retirement.cancelled }
        } finally {
            ownerLock.unlock()
        }
    }

    // Caller holds recordLock.
    private fun clearLiveAuthority(nonce: UUID) {
        if (confirmedInProcess?.first == nonce) confirmedInProcess = null
        if (liveClaim?.nonce == nonce) {
            liveClaim = null
            liveDispatch = null
        }
    }

    private fun hasPair(nonce: UUID, first: MeetingDeferredTrigger = MeetingDeferredTrigger.Charging): Boolean =
        schedulerResult { scheduler.isRegistered(first, nonce) } &&
            MeetingDeferredTrigger.entries.filterNot { it == first }.all { trigger ->
                schedulerResult { scheduler.isRegistered(trigger, nonce) }
            }

    private fun cancelPair(nonce: UUID): Boolean = MeetingDeferredTrigger.entries.map { trigger ->
        schedulerResult { scheduler.cancel(trigger, nonce); true }
    }.all { it }

    private fun invalidate(nonce: UUID): Boolean = writeSafely(Record(Phase.Terminal)).also { written ->
        if (!written) blockedNonce = nonce
    }

    // Missing is a free slot; unreadable/unknown is not.
    private fun readSafely(): Record? = metadataResult { read() ?: Record(Phase.Terminal) }

    private fun writeSafely(record: Record): Boolean = metadataResult { write(record); true } == true

    private fun write(record: Record) {
        // Sync a separate denial marker before touching the authoritative name. If promoting
        // or syncing the replacement fails, a cold reader denies both the old and new record.
        val directory = file.parent.toFile()
        createMarker(marker)
        syncDirectory(directory)
        Files.createFile(stage)
        val payload = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeInt(MAGIC)
                out.writeByte(VERSION)
                out.writeByte(record.phase.code)
                record.ticket?.let { ticket ->
                    out.writeLong(ticket.nonce.mostSignificantBits)
                    out.writeLong(ticket.nonce.leastSignificantBits)
                    out.writeUTF(ticket.source.sessionId)
                    out.writeUTF(ticket.source.sourceId)
                    out.writeLong(ticket.expiresAtElapsedMs)
                    out.writeByte(ticket.chunks.size)
                    ticket.chunks.forEach { chunk ->
                        out.writeUTF(chunk.key)
                        out.writeInt(chunk.wavBytes)
                        out.writeUTF(chunk.captureSha256)
                    }
                }
            }
        }.toByteArray()
        require(payload.size + DIGEST_BYTES <= MAX_RECORD_BYTES)
        FileOutputStream(stage.toFile()).use { out ->
            out.write(payload)
            out.write(digest(payload))
            out.fd.sync()
        }
        Files.move(stage, file, ATOMIC_MOVE, REPLACE_EXISTING)
        syncDirectory(directory)
        // The replacement is synced before removing the guard. Power loss may bring the guard
        // back (conservative lockout), but must not revive the old record on a filesystem that
        // honors atomic rename and fsync. No authority is returned when a sync fails.
        Files.delete(marker)
    }

    private fun read(): Record? {
        require(attributes(marker) == null && attributes(stage) == null)
        val attrs = attributes(file) ?: return null
        require(attrs.isRegularFile && attrs.size() in (6L + DIGEST_BYTES)..MAX_RECORD_BYTES.toLong())
        val bytes = ByteArray(attrs.size().toInt())
        DataInputStream(Files.newInputStream(file, NOFOLLOW_LINKS)).use { input ->
            input.readFully(bytes)
            require(input.read() == -1)
        }
        val payload = bytes.copyOfRange(0, bytes.size - DIGEST_BYTES)
        require(MessageDigest.isEqual(digest(payload), bytes.copyOfRange(payload.size, bytes.size)))
        return DataInputStream(ByteArrayInputStream(payload)).use { input ->
            require(input.readInt() == MAGIC && input.readUnsignedByte() == VERSION)
            val code = input.readUnsignedByte()
            val phase = requireNotNull(Phase.entries.firstOrNull { it.code == code })
            val ticket = if (phase == Phase.Terminal) null else {
                val nonce = UUID(input.readLong(), input.readLong())
                val source = MeetingDeferredDrainPolicy.Source(input.readUTF(), input.readUTF())
                val expiresAtElapsedMs = input.readLong()
                val count = input.readUnsignedByte()
                require(count in 1..MAX_CHUNKS)
                val chunks = List(count) { MeetingDeferredChunk(input.readUTF(), input.readInt(), input.readUTF()) }
                require(valid(source, expiresAtElapsedMs, chunks))
                Ticket(nonce, source, expiresAtElapsedMs, java.util.Collections.unmodifiableList(chunks))
            }
            require(input.read() == -1)
            Record(phase, ticket)
        }
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private companion object {
        val ownerLock = ReentrantLock()
        val recordLock = Any()
        // If the filesystem rejects even creation of a staging entry, deny this nonce in this
        // process too. revoke still reports failure, never a durable guarantee it couldn't make.
        var blockedNonce: UUID? = null
        val unreadable = Any()
        const val MAGIC = 0x41484454 // AHDT
        const val VERSION = 1
        const val DIGEST_BYTES = 32
        const val MAX_RECORD_BYTES = 2048
        const val MAX_CHUNKS = 12
        val id = Regex("[A-Za-z0-9_-]{1,100}")
        val key = Regex("pending-([0-9]{14,19})-([1-9][0-9]{0,9})\\.wav")
        val sha256 = Regex("[0-9a-f]{64}")

        fun valid(source: MeetingDeferredDrainPolicy.Source, expiresAtElapsedMs: Long, chunks: List<MeetingDeferredChunk>): Boolean {
            if (expiresAtElapsedMs <= 0 || !id.matches(source.sessionId) || !id.matches(source.sourceId) ||
                chunks.size !in 1..MAX_CHUNKS) return false
            var previousEnd = 0L
            for (chunk in chunks) {
                val (offsetText, segmentText) = key.matchEntire(chunk.key)?.destructured ?: return false
                val offset = offsetText.toLongOrNull() ?: return false
                if (offsetText != offset.toString().padStart(14, '0') || segmentText.toIntOrNull() == null ||
                    chunk.wavBytes !in 76..320_044 || chunk.wavBytes % 2 != 0 ||
                    !sha256.matches(chunk.captureSha256)) return false
                val duration = (chunk.wavBytes - 44) / 32L // Recorder's 16 kHz mono PCM16, in ms.
                if (offset < previousEnd || offset > Long.MAX_VALUE - duration) return false
                previousEnd = offset + duration
            }
            return true
        }

        fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        inline fun <T> metadataResult(block: () -> T): T? = try {
            block()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: ErrnoException) {
            null
        }

        inline fun schedulerResult(block: () -> Boolean): Boolean = try {
            block()
        } catch (_: RuntimeException) {
            false
        }
    }
}

internal fun checkMeetingDeferredIoThread() {
    val main = Looper.getMainLooper()
    check(main == null || Looper.myLooper() !== main) { "Deferred meeting I/O requires a worker thread" }
}

/** Same directory-fsync pattern as playback metadata; Android errors deny ticket authority. */
private fun syncDeferredDirectory(directory: File) {
    val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
    try {
        require(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
        Os.fsync(fd)
    } finally {
        Os.close(fd)
    }
}