package dev.aiharness.device

import dev.aiharness.device.CloudDictationRequestHandoff.Result
import dev.aiharness.device.CloudDictationUploadGate.Activation
import dev.aiharness.device.CloudDictationUploadGate.CaptureIdentity
import dev.aiharness.device.CloudDictationUploadGate.DisplayedRecipient
import dev.aiharness.device.CloudDictationUploadGate.Proposal
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/**
 * Exact per-capture consent lifecycle. Construct and call on one owner thread, including suspend
 * continuations. Use a new activation on every entry, even into the same chat. The factory must
 * only construct a fresh, exclusively owned resolver per attempt; its suspend reads must not block
 * the owner thread. A producer carries its actual capture identity, never the latest UI identity.
 * Text is returned only to the live caller, not stored, inserted into a draft, or sent to chat.
 * Revocation drops owned references and cancels in-flight work, not bytes already sent; it neither
 * erases immutable JVM strings nor detects external changes that weren't observed.
 */
internal class CloudDictationOwner(private val newResolver: () -> CloudDictationRequestResolver) {
    class Attempt internal constructor(internal val activation: Activation)

    private class Entry(val attempt: Attempt, val resolver: CloudDictationRequestResolver) {
        var started = false
        var proposalJob: Job? = null
        var proposal: Proposal? = null
        var effective: CloudDictationRecipientBinding.EffectiveRequest? = null
    }

    private var current: Entry? = null
    private val owner = Thread.currentThread()
    // A replacement cannot start new audio until the old flight returns or unwinds.
    private val handoff = CloudDictationRequestHandoff { current?.resolver?.resolveFresh() }

    fun activate(chatId: String): Activation {
        checkOwner()
        val old = detach()
        val activation = handoff.activate(chatId)
        old?.proposalJob?.cancel()
        return activation
    }

    /** Allocate the exact cancellation token before the proposal can suspend. */
    fun begin(activation: Activation): Attempt? {
        checkOwner()
        if (!handoff.isCurrentActivation(activation)) return null
        val next = Entry(Attempt(activation), newResolver())
        val old = detach()
        current = next
        handoff.propose(activation, null)
        old?.proposalJob?.cancel()
        return next.attempt
    }

    suspend fun resolveProposal(attempt: Attempt): Proposal? {
        checkOwner()
        val entry = current?.takeIf { it.attempt === attempt && !it.started } ?: return null
        entry.started = true
        try {
            val fresh = coroutineScope {
                entry.proposalJob = coroutineContext.job
                entry.resolver.resolveProposal()
            }
            checkOwner()
            currentCoroutineContext().ensureActive()
            if (current !== entry || fresh == null) return null
            entry.effective = fresh
            return handoff.propose(attempt.activation, fresh).also { entry.proposal = it }
        } finally {
            checkOwner()
            entry.proposalJob = null
            if (current === entry && entry.proposal == null) detach()
        }
    }

    /** Call only on explicit positive consent for the exact displayed proposal. */
    fun confirm(attempt: Attempt, proposal: Proposal, displayed: DisplayedRecipient): Boolean {
        checkOwner()
        return current?.attempt === attempt && handoff.confirm(attempt.activation, proposal, displayed)
    }

    /** After asset preparation, before mic admission: the proposal must still match exactly. */
    suspend fun revalidate(attempt: Attempt, proposal: Proposal, mayCapture: () -> Boolean): Boolean {
        checkOwner()
        val entry = current?.takeIf { it.attempt === attempt && it.proposal === proposal } ?: return false
        if (!mayCapture()) return false
        val fresh = entry.resolver.resolveProposal()
        checkOwner()
        currentCoroutineContext().ensureActive()
        return current === entry && mayCapture() && fresh != null && fresh == entry.effective
    }

    fun stop(attempt: Attempt) {
        checkOwner()
        val entry = current?.takeIf { it.attempt === attempt } ?: return
        detach()
        entry.proposal?.let { handoff.stop(attempt.activation, it) }
        entry.proposalJob?.cancel()
    }

    fun cancel(attempt: Attempt) = stop(attempt)

    fun leave(activation: Activation) {
        checkOwner()
        if (!handoff.isCurrentActivation(activation)) return
        val old = detach()
        handoff.leave(activation)
        old?.proposalJob?.cancel()
    }

    /** Same borrowed PCM, ordinal and cancellation contract as the request handoff. */
    suspend fun handoff(
        activation: Activation,
        capture: CaptureIdentity,
        ordinal: Long,
        pcm: ByteArray,
        mayUpload: () -> Boolean = { true },
    ): Result {
        checkOwner()
        val entry = current?.takeIf { it.attempt.activation === activation && it.proposal?.capture === capture }
            ?: return Result.Rejected
        return handoff.handoff(activation, capture, ordinal, pcm, mayUpload = mayUpload) {
            // The gate already invalidated this fresh attempt. Do not cancel the rejection itself.
            if (current === entry) detach()
        }
    }

    private fun detach(): Entry? {
        val entry = current ?: return null
        current = null
        entry.resolver.close()
        return entry
    }

    private fun checkOwner() = check(Thread.currentThread() === owner) { "Expected the dictation owner thread" }
}
