package dev.aiharness.device

import dev.aiharness.device.CloudDictationRecipientBinding.EffectiveRequest
import dev.aiharness.device.CloudDictationUploadGate.Activation
import dev.aiharness.device.CloudDictationUploadGate.CaptureIdentity
import dev.aiharness.device.CloudDictationUploadGate.DisplayedRecipient
import dev.aiharness.device.CloudDictationUploadGate.Proposal
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/**
 * Explicit, one-utterance request handoff. Construct and call on one owner thread, including
 * lifecycle events and coroutine continuations. The resolver and transport must not block it.
 * Activate even on same-chat re-entry; attach the proposal's capture identity to the actual
 * producer. Invalidate on stop, leave, replacement and when configuration changes are reported.
 * A busy handoff rejects immediately, even while a revoked transport is still unwinding.
 *
 * Supply fresh effective snapshots at proposal and each handoff, not the consent snapshot or a
 * route derived from chat. Preserve the opaque credential identity only for an unchanged revision;
 * issue a fresh one on change (including rollback). Never put credentials in these snapshots.
 * The transport must be able to stop in-flight work on coroutine cancellation, and must keep
 * exactly its bound target throughout. This is not an atomic read of external configuration,
 * cannot detect unobserved changes, and cannot retract bytes already handed off.
 */
internal class CloudDictationRequestHandoff(private val resolveFresh: suspend () -> ResolvedRequest?) {
    class ResolvedRequest(val effective: EffectiveRequest, val transport: BoundTransport)

    /** One-shot exact binding: no redirects, lookup, fallback or retry. */
    class BoundTransport(
        val target: EffectiveRequest,
        transmit: suspend (EffectiveRequest, ByteArray) -> String,
    ) {
        // The adapter's closure owns the unused bearer. Clear that reference on either terminal path.
        private val unused = AtomicReference(transmit)

        fun discard() { unused.getAndSet(null) }

        suspend fun send(pcm: ByteArray): String {
            val send = unused.getAndSet(null)
            currentCoroutineContext().ensureActive()
            return (send ?: throw IOException("Cloud dictation request failed"))(target, pcm)
        }
    }

    sealed interface Result {
        data class Delivered(val text: String) : Result
        data object Rejected : Result
        data object Failed : Result
    }

    private class Flight(val activation: Activation, val capture: CaptureIdentity) {
        var job: Job? = null
        var revoked = false

        fun revoke() {
            revoked = true
            job?.cancel()
        }
    }

    private val owner = Thread.currentThread()
    private val gate = CloudDictationUploadGate()
    private val binding = CloudDictationRecipientBinding()
    private var inFlight: Flight? = null

    fun activate(chatId: String): Activation {
        checkOwner()
        val activation = gate.activate(chatId)
        inFlight?.revoke()
        return activation
    }

    fun isCurrentActivation(activation: Activation): Boolean {
        checkOwner()
        return gate.isCurrentActivation(activation)
    }

    fun propose(activation: Activation, fresh: EffectiveRequest?): Proposal? {
        checkOwner()
        if (!gate.isCurrentActivation(activation)) return null
        val proposal = gate.propose(activation, binding.observe(fresh))
        inFlight?.takeIf { it.activation === activation }?.revoke()
        return proposal
    }

    fun confirm(activation: Activation, proposal: Proposal, displayed: DisplayedRecipient): Boolean {
        checkOwner()
        return gate.confirm(activation, proposal, displayed)
    }

    fun stop(activation: Activation, proposal: Proposal) {
        checkOwner()
        gate.stop(activation, proposal)
        inFlight?.takeIf { it.activation === activation && it.capture === proposal.capture }?.revoke()
    }

    fun leave(activation: Activation) {
        checkOwner()
        gate.leave(activation)
        inFlight?.takeIf { it.activation === activation }?.revoke()
    }

    /**
     * Borrows one mono 16 kHz PCM16 utterance until return; neither host nor transport may mutate
     * it during the call or retain it in the seam/transport afterwards. The producer must not
     * resubmit the same utterance with a new ordinal. A transport failure (even ambiguous) leaves
     * its ordinal consumed. Cancellation propagates without returning a result.
     */
    suspend fun handoff(
        activation: Activation,
        capture: CaptureIdentity,
        ordinal: Long,
        pcm: ByteArray,
        mayUpload: () -> Boolean = { true },
        onTargetRevoked: () -> Unit = {},
    ): Result {
        checkOwner()
        val caller = currentCoroutineContext()
        caller.ensureActive()
        if (!mayUpload() || pcm.size !in 2..MAX_PCM_BYTES || pcm.size % 2 != 0 || inFlight != null ||
            !gate.canConsiderAudioUpload(activation, capture, ordinal)
        ) return Result.Rejected

        val flight = Flight(activation, capture)
        inFlight = flight
        try {
            val result = coroutineScope {
                flight.job = coroutineContext.job
                coroutineContext.ensureActive()
                val resolved = try {
                    resolveFresh()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null // Unavailable; no fallback to the proposal snapshot.
                }
                // Own cleanup before checking cancellation: a suspended resolver may return late.
                try {
                    checkOwner()
                    coroutineContext.ensureActive()
                    val bound = resolved?.takeIf { it.effective == it.transport.target }
                    val actual = binding.observe(bound?.effective)
                    if (!mayUpload() || !gate.admitAudioUpload(activation, capture, actual, ordinal) || bound == null) {
                        resolved?.transport?.discard()
                        onTargetRevoked()
                        return@coroutineScope Result.Rejected
                    }
                    // Admission and entry into the bound adapter share one owner-thread turn.
                    val outcome = try {
                        Result.Delivered(bound.transport.send(pcm))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Result.Failed
                    }
                    checkOwner()
                    coroutineContext.ensureActive()
                    outcome
                } finally {
                    resolved?.transport?.discard()
                }
            }
            checkOwner()
            caller.ensureActive()
            if (flight.revoked) throw CancellationException("Dictation handoff revoked")
            return result
        } finally {
            checkOwner()
            inFlight = null
        }
    }

    private fun checkOwner() = check(Thread.currentThread() === owner) { "Expected the dictation owner thread" }

    companion object {
        const val MAX_PCM_BYTES = 16_000 * 2 * 10
    }
}
