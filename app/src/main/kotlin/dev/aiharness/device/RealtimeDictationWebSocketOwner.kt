package dev.aiharness.device

import dev.aiharness.core.engine.RealtimeDictationHandshake
import dev.aiharness.core.engine.RealtimeDictationSocketFixture
import dev.aiharness.core.engine.RealtimeDictationSocketFixture.Progress
import dev.aiharness.device.RealtimeDictationConnectionGate.Activation
import dev.aiharness.device.RealtimeDictationConnectionGate.CaptureIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.DisplayedRecipient
import dev.aiharness.device.RealtimeDictationConnectionGate.Proposal
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationWebSocketTransport.FixtureHandle
import dev.aiharness.device.RealtimeDictationWebSocketTransport.Handle
import dev.aiharness.device.RealtimeDictationWebSocketTransport.HandshakeHandle
import dev.aiharness.device.RealtimeDictationWebSocketTransport.Status
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException

/**
 * Unwired owner. Construct and call on one serialized thread. The listener does not access owner
 * state. Revocation cannot retract a request or a send already in flight.
 */
internal class RealtimeDictationWebSocketOwner(
    private val transport: RealtimeDictationWebSocketTransport,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    enum class StartResult { Started, Rejected, Failed }
    enum class HandshakeResult { Waiting, ProtocolReady, Failed }
    enum class FixtureAction { Receive, AppendSilence, Finish, Stop }

    /**
     * For one call to [start]. The trusted host must observe the actual target and Bearer together
     * immediately before the call, not reconstruct them from consent. Every configuration change,
     * including rollback, needs a new generation; this owner cannot detect a missed update.
     */
    class StartSnapshot(val target: Target, val bearer: String) {
        override fun toString() = "StartSnapshot(redacted)"
    }

    private class Binding(val activation: Activation, val proposal: Proposal, val target: Target) {
        fun matches(activation: Activation, proposal: Proposal, capture: CaptureIdentity?) =
            this.activation === activation && this.proposal === proposal && this.proposal.capture === capture

        fun matchesTarget(observed: Target?) = observed != null &&
            target.recipient == observed.recipient && target.configuration === observed.configuration
    }

    private open class Connection(val binding: Binding, val handle: Handle)

    private class Probe(binding: Binding, val socket: HandshakeHandle, val started: Long) : Connection(binding, socket) {
        var protocol: RealtimeDictationHandshake? = null
    }

    private class Fixture(
        binding: Binding,
        val socket: FixtureHandle,
        val protocol: RealtimeDictationSocketFixture,
    ) : Connection(binding, socket) {
        var upgraded = false
    }

    private val fixtureClock = object : TimeSource {
        override fun markNow(): TimeMark {
            val start = nanoTime()
            return object : TimeMark {
                override fun elapsedNow() = (nanoTime() - start).nanoseconds
            }
        }
    }

    private val ownerThread = Thread.currentThread()
    private val gate = RealtimeDictationConnectionGate()
    private var pending: Binding? = null
    private var connection: Connection? = null
    private var inTransport = false

    fun activate(): Activation {
        checkLifecycleCall()
        cancelConnection()
        pending = null
        return gate.activate()
    }

    fun propose(activation: Activation, target: Target): Proposal? {
        checkLifecycleCall()
        // An active connection always belongs to the gate's current activation. Cancel before
        // asking the gate to publish a proposal, so a throwing cancel cannot strand that identity.
        if (connection?.binding?.activation === activation) cancelConnection()
        val proposal = gate.propose(activation, target) ?: return null
        pending = Binding(activation, proposal, target)
        return proposal
    }

    /** Only after explicit positive user consent for the recipient actually displayed. */
    fun confirm(activation: Activation, proposal: Proposal, displayed: DisplayedRecipient): Boolean {
        checkLifecycleCall()
        return gate.confirm(activation, proposal, displayed)
    }

    fun start(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        snapshot: StartSnapshot?,
    ): StartResult = startBound(activation, proposal, actualCapture, snapshot) { binding, bearer ->
        transport.start(binding.target.recipient, bearer)?.let { Connection(binding, it) }
    }

    /** Uses the same one-time admission as [start]; only an explicit probe enables text handling. */
    fun startHandshake(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        snapshot: StartSnapshot?,
    ): StartResult = startBound(activation, proposal, actualCapture, snapshot) { binding, bearer ->
        val started = nanoTime()
        transport.startHandshake(binding.target.recipient, bearer)?.let { Probe(binding, it, started) }
    }

    /** No production transport can open this fixed synthetic fixture. */
    fun startFixture(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        snapshot: StartSnapshot?,
    ): StartResult = startBound(activation, proposal, actualCapture, snapshot) { binding, bearer ->
        if (!transport.supportsFixture) return@startBound null
        // The original delivery session's deadline includes factory opening and Upgrade wait.
        val protocol = RealtimeDictationSocketFixture(fixtureClock)
        transport.startFixture(binding.target.recipient, bearer)?.let { Fixture(binding, it, protocol) }
    }

    private inline fun startBound(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        snapshot: StartSnapshot?,
        open: (Binding, String) -> Connection?,
    ): StartResult {
        checkOwnerThread()
        if (inTransport) return StartResult.Rejected
        val binding = pending ?: return StartResult.Rejected
        if (!binding.matches(activation, proposal, actualCapture)) return StartResult.Rejected
        val admitted = gate.admit(activation, proposal, actualCapture, snapshot?.target)
        // Mirror only the gate's retirement. A matching but premature start leaves consent open.
        if (admitted || !binding.matchesTarget(snapshot?.target)) pending = null
        if (!admitted) return StartResult.Rejected

        return withTransport(StartResult.Failed) {
            val opened = open(binding, checkNotNull(snapshot).bearer) ?: return@withTransport StartResult.Failed
            connection = opened
            withConnection(opened, StartResult.Failed) {
                val failed = when (opened) {
                    is Probe -> expired(opened)
                    is Fixture -> opened.protocol.tick() == Progress.Failed
                    else -> false
                }
                if (failed) {
                    retire(opened)
                    StartResult.Failed
                } else StartResult.Started
            }
        }
    }

    /**
     * Claim HTTP upgrade or terminal status only, never protocol readiness. Observe the current
     * target independently just before polling; no Bearer is needed. Null also covers reentry.
     */
    fun poll(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        actualTarget: Target?,
    ): Status? {
        checkOwnerThread()
        if (inTransport) return null
        val current = connection ?: return null
        if (current is Probe || current is Fixture || !current.binding.matches(activation, proposal, actualCapture)) {
            return null
        }
        if (!current.binding.matchesTarget(actualTarget)) {
            cancelConnection()
            return null
        }
        // A terminal callback already detached the socket in the transport. Don't cancel again.
        return current.handle.poll().also { if (it == Status.Ended) connection = null }
    }

    /**
     * Drive at most one text on the original binding, with a newly observed target. The single
     * deadline includes opening and waiting for Upgrade; it is checked here, not by a timer.
     * ProtocolReady is a one-shot observation, not a live session or permission to send audio.
     */
    fun driveHandshake(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        actualTarget: Target?,
    ): HandshakeResult? {
        checkOwnerThread()
        if (inTransport) return null
        val probe = connection as? Probe ?: return null
        if (!probe.binding.matches(activation, proposal, actualCapture)) return null
        if (!probe.binding.matchesTarget(actualTarget)) {
            cancelConnection()
            return null
        }
        return withTransport(HandshakeResult.Failed) {
            withConnection(probe, HandshakeResult.Failed) { drive(probe) }
        }
    }

    private fun drive(probe: Probe): HandshakeResult {
        fun finish(result: HandshakeResult): HandshakeResult {
            retire(probe)
            return result
        }

        if (expired(probe)) return finish(HandshakeResult.Failed)
        when (probe.socket.poll()) {
            Status.Ended -> return finish(HandshakeResult.Failed)
            Status.Upgraded -> probe.protocol = RealtimeDictationHandshake()
            null -> Unit
        }
        val text = probe.socket.takeText()
        val result = text?.let {
            checkNotNull(probe.protocol).onText(it) { update -> !expired(probe) && probe.socket.enqueue(update) }
        }
        if (expired(probe) || result == RealtimeDictationHandshake.Result.Failed || probe.socket.poll() == Status.Ended) {
            return finish(HandshakeResult.Failed)
        }
        if (result != RealtimeDictationHandshake.Result.ProtocolReady) return HandshakeResult.Waiting
        // A terminal callback can still win after parsing the ack, up to this atomic claim.
        return finish(if (probe.socket.claimReady()) HandshakeResult.ProtocolReady else HandshakeResult.Failed)
    }

    /** Consume at most one staged frame, or perform one explicit fixed action, on the original binding. */
    fun driveFixture(
        activation: Activation,
        proposal: Proposal,
        actualCapture: CaptureIdentity?,
        actualTarget: Target?,
        action: FixtureAction = FixtureAction.Receive,
    ): Progress? {
        checkOwnerThread()
        if (inTransport) return null
        val fixture = connection as? Fixture ?: return null
        if (!fixture.binding.matches(activation, proposal, actualCapture)) return null
        if (!fixture.binding.matchesTarget(actualTarget)) {
            cancelConnection()
            return null
        }
        return withTransport(Progress.Failed) {
            withConnection(fixture, Progress.Failed) { drive(fixture, action) }
        }
    }

    private fun drive(fixture: Fixture, action: FixtureAction): Progress {
        fun finish(result: Progress): Progress {
            retire(fixture)
            return result
        }

        if (action == FixtureAction.Stop) return finish(Progress.Failed)
        val waiting = fixture.protocol.tick()
        if (waiting == Progress.Failed) return finish(Progress.Failed)
        when (fixture.socket.poll()) {
            Status.Ended -> return finish(Progress.Failed)
            Status.Upgraded -> fixture.upgraded = true
            null -> Unit
        }
        if (!fixture.upgraded) return waiting
        val result = when (action) {
            FixtureAction.Receive -> fixture.socket.takeText()?.let {
                fixture.protocol.onText(it, fixture.socket::enqueue)
            } ?: waiting
            FixtureAction.AppendSilence -> fixture.protocol.append(fixture.socket::enqueue)
            FixtureAction.Finish -> fixture.protocol.finish(fixture.socket::enqueue)
            FixtureAction.Stop -> error("Stop must retire before driving the protocol")
        }
        if (result == Progress.Completed) {
            // A terminal callback can still win after parsing the ack, up to this atomic claim.
            return finish(if (fixture.socket.claimCompleted()) Progress.Completed else Progress.Failed)
        }
        if (result == Progress.Failed || fixture.socket.poll() == Status.Ended) return finish(Progress.Failed)
        return result
    }

    private fun expired(probe: Probe): Boolean = nanoTime() - probe.started !in 0 until HANDSHAKE_TIMEOUT_NANOS

    private inline fun <T> withConnection(current: Connection, failure: T, call: () -> T): T = try {
        call()
    } catch (cancelled: CancellationException) {
        try {
            retire(current)
        } catch (_: CancellationException) {
            // Preserve the original synchronous cancellation if cleanup also cancels.
        }
        throw cancelled
    } catch (_: Exception) {
        retire(current)
        failure
    }

    fun revoke(activation: Activation, proposal: Proposal) {
        checkLifecycleCall()
        gate.revoke(activation, proposal)
        if (pending?.matches(activation, proposal, proposal.capture) == true) pending = null
        val binding = connection?.binding
        if (binding?.matches(activation, proposal, proposal.capture) == true) cancelConnection()
    }

    fun leave(activation: Activation) {
        checkLifecycleCall()
        gate.leave(activation)
        if (pending?.activation === activation) pending = null
        if (connection?.binding?.activation === activation) cancelConnection()
    }

    private fun cancelConnection() {
        val current = connection ?: return
        withTransport(Unit) { retire(current) }
    }

    private fun retire(current: Connection) {
        if (connection !== current) return
        connection = null
        if (current is Probe) current.protocol?.cancel()
        if (current is Fixture) current.protocol.cancel()
        current.handle.cancel()
    }

    private inline fun <T> withTransport(onFailure: T, call: () -> T): T {
        inTransport = true
        return try {
            call()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            onFailure
        } finally {
            inTransport = false
        }
    }

    private fun checkOwnerThread() = check(Thread.currentThread() === ownerThread) { "Expected the dictation owner thread" }

    private fun checkLifecycleCall() {
        checkOwnerThread()
        check(!inTransport) { "Cannot change the dictation lifecycle during a transport call" }
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_NANOS = 10_000_000_000L
    }
}
