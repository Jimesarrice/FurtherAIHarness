package dev.aiharness.device

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/** Bound once to the exact live pin, never looked up by session ID on a callback. */
internal interface MeetingDeferredWithdrawal {
    val nonce: UUID
    fun stop()
    fun stopIfRunning()
    fun settled(): Boolean
    suspend fun finish(): Boolean
}

/** Ordinary-process owner. The callback cannot recover a confirmation or a source from disk. */
@Singleton
internal class MeetingDeferredDelivery(
    registration: () -> MeetingDeferredRegistration,
    openTickets: (MeetingDeferredRegistration) -> MeetingDeferredTickets,
    private val tryReserveRecorder: () -> AutoCloseable?,
    private val isCharging: () -> Boolean,
    private val execute: suspend (MeetingDeferredTickets.Dispatch, MeetingFiles.DeferredSource) -> Unit,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        assets: Provider<SpeechAssets>,
        admission: Provider<MeetingDeferredHostAdmission>,
        recorder: Provider<MeetingRecorder>,
    ) : this(
        registration = {
            AndroidMeetingDeferredRegistration(
                checkNotNull(context.getSystemService(JobScheduler::class.java)),
                ComponentName(context, MeetingDeferredJobService::class.java),
            )
        },
        openTickets = { MeetingDeferredTickets(context.noBackupFilesDir, it, SystemClock::elapsedRealtime) },
        tryReserveRecorder = { recorder.get().tryReserveIdleRecorder() },
        isCharging = { context.getSystemService(BatteryManager::class.java)?.isCharging == true },
        execute = { dispatch, source ->
            MeetingDeferredExecutor(assets.get()).execute(
                dispatch, source, dispatch.ticket.expiresAtElapsedMs, { admission.get().tryAcquire() },
            )
        },
    )

    /** Exact process-local registration, not an assertion about execution or transcript completion. */
    internal class Registration internal constructor(internal val source: MeetingFiles.DeferredSource, internal val nonce: UUID) {
        val sessionId get() = source.sessionId
        val segmentCount get() = source.offer.chunks.size
    }
    private val registrationState = MutableStateFlow<Registration?>(null)
    internal val registered = registrationState.asStateFlow()

    internal sealed interface Slot
    internal inner class Attempt(
        override val nonce: UUID,
        val source: MeetingFiles.DeferredSource,
    ) : Slot, MeetingDeferredWithdrawal {
        val owner get() = this@MeetingDeferredDelivery
        private val registration = Registration(source, nonce)
        val retirement = MeetingDeferredTickets.Retirement(nonce, source.offer)
        val ready = CompletableDeferred<Boolean>()
        @Volatile var result: MeetingDeferredTickets.ArmResult? = null
        @Volatile var closed = false
            private set
        @Volatile var terminal = false
        private val job = AtomicReference<Job?>(null)

        fun attachJob(callback: Job) {
            check(job.compareAndSet(null, callback))
            if (closed) callback.cancel()
        }

        fun detachJob() { job.set(null) }

        fun closeGate() { closed = true } // Checked inside ticket claim/commit before cancellation.
        fun cancelRunner() { job.get()?.cancel() } // No join; the runner retains leases through unwind.

        override fun stop() {
            closeGate()
            cancelRunner()
        }

        @Synchronized fun recordResult(value: MeetingDeferredTickets.ArmResult) {
            result = value
            if (!terminal && value is MeetingDeferredTickets.ArmResult.Armed) registrationState.value = registration
        }

        @Synchronized fun settle() {
            terminal = true
            registrationState.compareAndSet(registration, null)
            // A Running slot survives until the callback releases it after unwinding.
            when (val current = slot.get()) {
                is Confirmed -> if (current.attempt === this) slot.compareAndSet(current, null) else Unit
                is Retiring -> if (current.attempt === this) slot.compareAndSet(current, null) else Unit
                else -> Unit
            }
        }

        override fun stopIfRunning() {
            if ((slot.get() as? Running)?.attempt === this) stop()
        }

        override fun settled() = terminal || result === MeetingDeferredTickets.ArmResult.NotArmed

        override suspend fun finish(): Boolean {
            if (settled()) return true
            // A provisional registrar observes the closed gate and owns exact rollback. No
            // host caller waits for that rollback under recorder or projection; it must retry.
            if (result !is MeetingDeferredTickets.ArmResult.Armed) return false
            return withContext(Dispatchers.IO) {
                if (settled()) return@withContext true
                if (!tickets.retireOwned(retirement, skip = null, waitForOwner = false)) return@withContext false
                settle()
                true
            }
        }
    }

    private class Denied(val attempt: Attempt) : Slot
    private class Confirmed(val attempt: Attempt) : Slot
    private class Retiring(val attempt: Attempt) : Slot // Callback released; exact cleanup is still owed.
    private val slot = AtomicReference<Slot?>(null)
    private val tickets by lazy {
        checkMeetingDeferredIoThread()
        openTickets(registration())
    }

    /** Call only for an explicit confirmation of the exact object returned by the stop command.
     * Neither a disk record nor a reconstructed offer can arm. */
    internal suspend fun confirmAndArm(
        source: MeetingFiles.DeferredSource, confirmation: MeetingDeferredConfirmation = MeetingDeferredConfirmation(),
    ): MeetingDeferredTickets.ArmResult =
        withContext(Dispatchers.IO) {
            checkMeetingDeferredIoThread()
            val job = currentCoroutineContext().job
            val notArmed = MeetingDeferredTickets.ArmResult.NotArmed
            if (!job.isActive || !confirmation.isOpen() || !source.spendConfirmation()) return@withContext notArmed
            val attempt = Attempt(UUID.randomUUID(), source)
            if (!source.bindWithdrawal(attempt) { slot.compareAndSet(null, attempt) }) return@withContext notArmed
            fun pending() = confirmation.isOpen() && job.isActive && slot.get() === attempt && !attempt.closed && source.isPinned()
            fun authorize(publish: () -> Boolean) =
                tryReserveRecorder()?.use { source.authorizeArm(publish) } == true
            val confirmed = Confirmed(attempt)
            var result: MeetingDeferredTickets.ArmResult = notArmed
            try {
                if (!authorize(::pending)) return@withContext notArmed
                result = MeetingDeferredTickets.ArmResult.CleanupFailed(true, true) // Unknown on unexpected failure.
                result = tickets.armConfirmed(source.offer, attempt.nonce, ::pending) { timely ->
                    authorize {
                        confirmation.publish {
                            timely() && slot.compareAndSet(attempt, confirmed) && job.isActive && !attempt.closed && source.isPinned()
                        }
                    }
                }
                result
            } finally {
                val armed = result is MeetingDeferredTickets.ArmResult.Armed
                if (!armed) slot.compareAndSet(confirmed, null)
                slot.compareAndSet(attempt, null)
                val denied = slot.get() as? Denied
                if (denied?.attempt === attempt) slot.compareAndSet(denied, null)
                attempt.recordResult(result)
                // Only release callbacks after the arm owner and host locks are free.
                attempt.ready.complete(armed)
                if (result is MeetingDeferredTickets.ArmResult.CleanupFailed) {
                    android.util.Log.w("MeetingDeferredDelivery", "Deferred arm rollback incomplete: " +
                        "durable revoke failed=${result.durableRevokeFailed}, cancellation failed=${result.cancellationFailed}")
                }
            }
        }

    /** Explicit foreground interaction only, called without recorder/projection locks.
     * Does not open a source or replay a confirmation, even when a durable record is present. */
    internal suspend fun reconcile(mayContinue: () -> Boolean = { true }): MeetingDeferredTickets.Reconciliation = withContext(Dispatchers.IO) {
        var closed: Attempt? = null
        try {
            if (!mayContinue()) return@withContext MeetingDeferredTickets.Reconciliation.Active
            tickets.reconcile {
                if (!mayContinue()) return@reconcile MeetingDeferredTickets.Reconciliation.Active
                val attempt = when (val current = slot.get()) {
                    null -> return@reconcile null
                    // The registrar owns this rollback even if its confirmation has expired.
                    is Attempt, is Denied -> return@reconcile MeetingDeferredTickets.Reconciliation.Active
                    is Confirmed -> current.attempt
                    is Running -> current.attempt
                    is Retiring -> current.attempt
                }
                tickets.reconcileOwned(attempt.retirement) {
                    attempt.closeGate()
                    closed = attempt
                }.also { if (it == MeetingDeferredTickets.Reconciliation.Retired) attempt.settle() }
            }
        } finally {
            closed?.cancelRunner()
        }
    }

    /** Exact cancellation only. The nonce must belong to this exact live pin on this owner. */
    internal suspend fun withdraw(source: MeetingFiles.DeferredSource, nonce: UUID): Boolean {
        val attempt = source.ownedWithdrawal() as? Attempt ?: return false
        if (attempt.owner !== this || attempt.nonce != nonce) return false
        return source.withdrawOwned(attempt)
    }

    /** Main-thread callback: no ticket, source, or platform I/O. */
    fun take(delivery: AndroidMeetingDeferredRegistration.Delivery): Running? {
        while (true) when (val current = slot.get()) {
            is Attempt -> {
                if (current.nonce != delivery.nonce || slot.compareAndSet(current, Denied(current))) return null
            }
            is Confirmed -> {
                if (current.attempt.nonce != delivery.nonce || current.attempt.closed) return null
                val running = Running(current.attempt, delivery)
                if (slot.compareAndSet(current, running)) return running
            }
            else -> return null
        }
    }

    internal inner class Running(
        internal val attempt: Attempt,
        val delivery: AndroidMeetingDeferredRegistration.Delivery,
    ) : Slot {
        private var cleaned = false

        suspend fun run(job: Job, worker: CoroutineDispatcher) {
            attempt.attachJob(job)
            val source = attempt.source
            fun mayRun() = !attempt.closed && source.isPinned() && job.isActive
            try {
                withContext(worker) {
                    checkMeetingDeferredIoThread()
                    if (!attempt.ready.await() || !mayRun()) return@withContext
                    // Idle is attested by the scheduler. Charging needs a positive observation.
                    if (delivery.trigger == MeetingDeferredTrigger.Charging && !isCharging()) return@withContext
                    val ticket = tickets.claim(delivery.trigger, delivery.nonce, ::mayRun) ?: return@withContext
                    val dispatch = tickets.bindDispatch(ticket, job, ::mayRun) ?: return@withContext
                    dispatch.use {
                        if (dispatch.confirmedOffer !== source.offer || !source.isCurrent(dispatch)) return@withContext
                        job.ensureActive()
                        execute(dispatch, source)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Failure is manual-only. Do not retry, rearm, or log sensitive payloads.
            } finally {
                withContext(NonCancellable + worker) {
                    checkMeetingDeferredIoThread()
                    if (attempt.ready.await()) {
                        // Ordinary callback completion still owns its selected leg. Explicit
                        // withdrawal independently requires cancellation of both exact legs.
                        cleaned = tickets.retireOwned(attempt.retirement, delivery.trigger, waitForOwner = true)
                        if (!cleaned) android.util.Log.w("MeetingDeferredDelivery", "Deferred terminal cleanup incomplete")
                    }
                }
            }
        }

        // Keep callback ownership through unwind and until Android is told about completion.
        fun release() {
            attempt.detachJob()
            // If an explicit stop raced natural cleanup, it still has to affirm both legs.
            if (cleaned && !attempt.closed) attempt.settle()
            if (attempt.result is MeetingDeferredTickets.ArmResult.Armed && !attempt.settled()) {
                val retiring = Retiring(attempt)
                if (slot.compareAndSet(this, retiring) && attempt.settled()) slot.compareAndSet(retiring, null)
            } else slot.compareAndSet(this, null)
        }
    }
}
