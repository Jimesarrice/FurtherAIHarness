package dev.aiharness.device

import android.os.SystemClock
import dev.aiharness.core.engine.LocalInferenceGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/** One in-process attempt against an already pinned stopped source and an already live claim. */
internal class MeetingDeferredExecutor(
    private val assets: SpeechAssets,
    private val recognition: PreparedMeetingRecognition = PreparedMeetingRecognition(),
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    fun interface Admission {
        /**
         * Non-waiting logical lease (close may run on a different thread). The host must exclude
         * recorder starts/legacy retry and unsafe independent resource users, including LAN inference,
         * until close, or return null. A snapshot of idleness is not admission. This executor does
         * not provide that exclusion; the inference guard covers only its own participants.
         */
        fun tryAcquire(): AutoCloseable?
    }

    enum class Outcome {
        Complete, SoftDeadline, AuthorityLost, ManualRecovery, AssetsBusy, AssetsNotReady, InferenceBusy, HostBusy,
    }

    /**
     * Consumes [dispatch] on entry, including busy/soft deadline/failure. The cutoff uses the
     * ticket's elapsed-time clock and only stops starting work. No resume handle is produced;
     * confirmed journal appends remain. Each new append must finish projection and precise
     * cleanup under the same leases before the next chunk; failures leave WAVs for manual handling.
     */
    suspend fun execute(
        dispatch: MeetingDeferredTickets.Dispatch,
        source: MeetingFiles.DeferredSource,
        stopStartingAtElapsedMs: Long,
        admission: Admission,
    ): Outcome = withContext(Dispatchers.IO) {
        ensureActive()
        if (!dispatch.tryBeginExecution(coroutineContext.job)) return@withContext Outcome.AuthorityLost
        try {
            val ticket = dispatch.ticket
            fun authorityLost(): Boolean {
                ensureActive()
                val current = source.isCurrent(dispatch) && nowElapsedMs() < ticket.expiresAtElapsedMs
                ensureActive()
                return !current
            }
            fun stopBeforeStart(): Outcome? = when {
                authorityLost() -> Outcome.AuthorityLost
                nowElapsedMs() >= stopStartingAtElapsedMs -> Outcome.SoftDeadline
                else -> null
            }

            stopBeforeStart()?.let { return@withContext it }
            var outcome: Outcome? = null
            // Hold only the asset borrow during hashing. Neither resource lease is taken yet.
            val unavailable = assets.withPreparedMeetingModels { models ->
                outcome = stopBeforeStart() ?: LocalInferenceGuard.tryWithDeferredExclusive {
                    stopBeforeStart()?.let { return@tryWithDeferredExclusive it }
                    val lease = admission.tryAcquire()
                        ?: return@tryWithDeferredExclusive stopBeforeStart() ?: Outcome.HostBusy
                    lease.use {
                        stopBeforeStart() ?: drain(dispatch, source, models, stopStartingAtElapsedMs) {
                            if (authorityLost()) throw MeetingDeferredDrain.AuthorityLost()
                        }
                    }
                } ?: stopBeforeStart() ?: Outcome.InferenceBusy
            }
            outcome ?: stopBeforeStart() ?: when (unavailable) {
                PreparedMeetingAssetsUnavailable.BUSY -> Outcome.AssetsBusy
                PreparedMeetingAssetsUnavailable.NOT_READY -> Outcome.AssetsNotReady
                null -> error("No deferred execution outcome")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            Outcome.ManualRecovery
        } finally {
            // No retry on this dispatch, even if nothing was appended or the outcome was ambiguous.
            dispatch.close()
        }
    }

    private suspend fun drain(
        dispatch: MeetingDeferredTickets.Dispatch,
        source: MeetingFiles.DeferredSource,
        models: PreparedMeetingModels,
        stopStartingAtElapsedMs: Long,
        checkAuthority: () -> Unit,
    ): Outcome = when (MeetingDeferredDrain(nowElapsedMs).drainClaim(
        dispatch.ticket, stopStartingAtElapsedMs, object : MeetingDeferredDrain.Host {
            override fun isCurrent(ticket: MeetingDeferredTickets.Ticket) =
                ticket === dispatch.ticket && source.isCurrent(dispatch)

            override fun select(ticket: MeetingDeferredTickets.Ticket, chunk: MeetingDeferredChunk) =
                if (ticket === dispatch.ticket) source.select(dispatch, chunk) else null

            override suspend fun transcribeLocal(pcm: ShortArray) =
                recognition.transcribeLocal(pcm, models, checkAuthority)
        },
        afterKnownAppend = { chunk -> source.projectAndCleanIfCurrent(dispatch, chunk) },
    )) {
        MeetingDeferredDrain.Outcome.Complete -> Outcome.Complete
        MeetingDeferredDrain.Outcome.SoftDeadline -> Outcome.SoftDeadline
        MeetingDeferredDrain.Outcome.AuthorityLost -> Outcome.AuthorityLost
        MeetingDeferredDrain.Outcome.ManualRecovery -> Outcome.ManualRecovery
        MeetingDeferredDrain.Outcome.VisitLimit -> error("Unfinished deferred window")
    }
}
