package dev.aiharness.device

import dev.aiharness.device.RealtimeDictationConnectionGate.Activation
import dev.aiharness.device.RealtimeDictationConnectionGate.CaptureIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.DisplayedRecipient
import dev.aiharness.device.RealtimeDictationConnectionGate.Proposal
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import kotlinx.coroutines.CancellationException

/**
 * Offline, synchronous handoff to a fixed memory-only port. Construct and call on one owner
 * thread, except that a [ReadinessSink] may be signalled from any thread. The trusted host reports
 * its independently observed capture and effective target, not the consent snapshot or the port's
 * binding. Neither acceptance nor readiness grants connection, recording or sending authority.
 * Revoke on rejection, Stop or Cancel, and leave on page exit; none can retract a callback already
 * invoked or a readiness result already claimed. This does not establish safety for asynchronous I/O.
 */
internal class RealtimeDictationConnectionHandoff {
    enum class Result { AcceptedByPort, Rejected, Failed }

    /** A memory-only cleanup callback. Close synchronously without blocking or reentering. */
    fun interface MemoryLease {
        fun close()
    }

    /** Memory-only observation, not permission to connect, record, send, or complete dictation. */
    enum class Readiness { Ready, Failed }

    /** Reports only a sanitized outcome for this invocation; holds no owner or target authority. */
    fun interface ReadinessSink {
        fun signal(outcome: Readiness)
    }

    // Only this bounded slot is shared with the port. Never call out while holding its monitor.
    private class ReadinessSlot {
        private enum class State { Waiting, ReadyPending, ReadyClaimed, FailedPending, Retired }

        private val lock = Any()
        private var state = State.Waiting
        val sink = ReadinessSink { outcome ->
            synchronized(lock) {
                state = when (state) {
                    State.Waiting -> if (outcome == Readiness.Ready) State.ReadyPending else State.FailedPending
                    State.ReadyPending, State.ReadyClaimed ->
                        if (outcome == Readiness.Failed) State.FailedPending else state
                    State.FailedPending, State.Retired -> state
                }
            }
        }

        fun claim(): Readiness? = synchronized(lock) {
            when (state) {
                State.ReadyPending -> Readiness.Ready.also { state = State.ReadyClaimed }
                State.FailedPending -> Readiness.Failed.also { state = State.Retired }
                else -> null
            }
        }

        fun retire() = synchronized(lock) { state = State.Retired }
    }

    private class Acceptance(val lease: MemoryLease?, val readiness: ReadinessSlot? = null)

    private class BoundPort(
        val capture: CaptureIdentity,
        val target: Target,
        val accept: (Target) -> Acceptance?,
    )

    // The exact Proposal retains the original capture identity even after admission is consumed.
    private class OwnedLease(
        val activation: Activation,
        val proposal: Proposal,
        val target: Target,
        val lease: MemoryLease,
        val readiness: ReadinessSlot?,
    )

    private class Attempt(val activation: Activation, val proposal: Proposal, val target: Target) {
        var port: BoundPort? = null
    }

    private val owner = Thread.currentThread()
    private val gate = RealtimeDictationConnectionGate()
    private val unmanagedAcceptance = Acceptance(null)
    private var attempt: Attempt? = null
    private var ownedLease: OwnedLease? = null
    private var inCallback = false

    fun activate(): Activation {
        checkLifecycleCall()
        ownedLease?.let(::release)
        attempt = null
        return gate.activate()
    }

    fun propose(activation: Activation, target: Target): Proposal? {
        checkLifecycleCall()
        // An owned lease belongs to the still-active activation: activate and leave clear it.
        // Close before publishing a new identity, so cancellation cannot strand a proposal.
        ownedLease?.takeIf { it.activation === activation }?.let(::release)
        val proposal = gate.propose(activation, target) ?: return null
        attempt = Attempt(activation, proposal, target)
        return proposal
    }

    fun confirm(activation: Activation, proposal: Proposal, displayed: DisplayedRecipient): Boolean {
        checkLifecycleCall()
        return gate.confirm(activation, proposal, displayed)
    }

    /** Installs a fixed port for this attempt without granting admission or exposing its callback. */
    fun bind(
        activation: Activation,
        proposal: Proposal,
        capture: CaptureIdentity,
        target: Target,
        accept: (Target) -> Boolean,
    ): Boolean = bindPort(activation, proposal, BoundPort(capture, target) {
        if (accept(it)) unmanagedAcceptance else null
    })

    /**
     * Like [bind], but only a normally returned non-null lease transfers ownership. The port is
     * responsible for cleanup before that return, including when it returns null or throws.
     */
    fun bindLease(
        activation: Activation,
        proposal: Proposal,
        capture: CaptureIdentity,
        target: Target,
        accept: (Target) -> MemoryLease?,
    ): Boolean = bindPort(activation, proposal, BoundPort(capture, target) {
        accept(it)?.let { lease -> Acceptance(lease) }
    })

    /**
     * Like [bindLease], with an invocation-local sink created only after admission. The port gets
     * the original bound target, not the observed equivalent. Early signals are not claimable until
     * a non-null lease returns normally. A failed start retires the sink without taking ownership.
     */
    fun bindStartingLease(
        activation: Activation,
        proposal: Proposal,
        capture: CaptureIdentity,
        target: Target,
        start: (Target, ReadinessSink) -> MemoryLease?,
    ): Boolean = bindPort(activation, proposal, BoundPort(capture, target) {
        val slot = ReadinessSlot()
        var accepted: Acceptance? = null
        try {
            accepted = start(it, slot.sink)?.let { lease -> Acceptance(lease, slot) }
            accepted
        } finally {
            if (accepted == null) slot.retire()
        }
    })

    private fun bindPort(activation: Activation, proposal: Proposal, port: BoundPort): Boolean {
        checkLifecycleCall()
        val current = currentAttempt(activation, proposal) ?: return false
        if (current.port != null) return false
        current.port = port
        return true
    }

    fun revoke(activation: Activation, proposal: Proposal) {
        checkLifecycleCall()
        if (currentAttempt(activation, proposal) != null) {
            gate.revoke(activation, proposal)
            attempt = null
        }
        ownedLease?.takeIf { it.activation === activation && it.proposal === proposal }?.let(::release)
    }

    fun leave(activation: Activation) {
        checkLifecycleCall()
        gate.leave(activation)
        if (attempt?.activation === activation) attempt = null
        ownedLease?.takeIf { it.activation === activation }?.let(::release)
    }

    /** The port must return synchronously, without blocking or reentering the owner. */
    fun handoff(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        actualTarget: Target?,
    ): Result {
        checkOwner()
        if (inCallback) return Result.Rejected
        val current = currentAttempt(activation, proposal) ?: return Result.Rejected
        if (proposal.capture !== actualCapture) return Result.Rejected

        // Detach only once the identity matches, including when this call cannot deliver.
        val port = current.port
        current.port = null
        if (port == null || port.capture !== actualCapture || actualTarget == null ||
            !port.target.matches(actualTarget) || !current.target.matches(actualTarget)
        ) {
            gate.admit(activation, proposal, actualCapture, null)
            attempt = null
            return Result.Rejected
        }
        if (!gate.admit(activation, proposal, actualCapture, actualTarget)) return Result.Rejected
        attempt = null

        // Admission has consumed the attempt and released its monitor before entering this call.
        return guardedCallback(Result.Failed) {
            val accepted = port.accept(port.target) ?: return@guardedCallback Result.Failed
            accepted.lease?.let {
                ownedLease = OwnedLease(activation, proposal, port.target, it, accepted.readiness)
            }
            Result.AcceptedByPort
        }
    }

    /**
     * Claims one observation for the transferred lease, using independently observed capture and
     * target. Wrong identities leave it alone; a missing or changed target for the exact identity
     * retires it. The slot claim orders Ready against Failed: an unclaimed Ready can be overwritten,
     * but a claimed Ready cannot be retracted. A claimed Failed closes before being returned.
     * Null means no observation, including during synchronous callback reentry.
     */
    fun claimReadiness(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        actualTarget: Target?,
    ): Readiness? {
        checkOwner()
        if (inCallback) return null
        val owned = ownedLease ?: return null
        val slot = owned.readiness ?: return null
        if (owned.activation !== activation || owned.proposal !== proposal || proposal.capture !== actualCapture) {
            return null
        }
        if (actualTarget == null || !owned.target.matches(actualTarget)) {
            release(owned)
            return null
        }
        val outcome = slot.claim()
        if (outcome == Readiness.Failed) release(owned)
        return outcome
    }

    private fun release(owned: OwnedLease) {
        owned.readiness?.retire()
        ownedLease = null
        guardedCallback(Unit) { owned.lease.close() }
    }

    private inline fun <T> guardedCallback(onFailure: T, block: () -> T): T {
        inCallback = true
        return try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            onFailure
        } finally {
            inCallback = false
        }
    }

    private fun Target.matches(observed: Target): Boolean =
        recipient == observed.recipient && configuration === observed.configuration

    private fun currentAttempt(activation: Activation, proposal: Proposal): Attempt? =
        attempt?.takeIf { it.activation === activation && it.proposal === proposal }

    private fun checkOwner() = check(Thread.currentThread() === owner) { "Expected the dictation owner thread" }

    private fun checkLifecycleCall() {
        checkOwner()
        check(!inCallback) { "Cannot change the dictation lifecycle during a handoff or close callback" }
    }
}
