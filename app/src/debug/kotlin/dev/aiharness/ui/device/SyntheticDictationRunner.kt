package dev.aiharness.ui.device

import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputEvent.Completed
import dev.aiharness.core.engine.SpeechInputEvent.Final
import dev.aiharness.core.engine.SpeechInputEvent.Partial
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.createRealtimeDictationFixtureCapture
import dev.aiharness.core.engine.runRealtimeDictationFixtureDiagnostic
import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.DisplayedRecipient
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationConnectionHandoff
import dev.aiharness.device.RealtimeDictationConnectionHandoff.MemoryLease
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Readiness.Ready
import dev.aiharness.device.RealtimeDictationConnectionHandoff.ReadinessSink
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Result
import dev.aiharness.device.RealtimeDictationRecipient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select

/** Debug-only Boolean checks. The caller stays on its single owner thread across suspension. */
internal suspend fun runSyntheticDictationDiagnostic(
    checkAdmission: () -> Boolean = ::checkSyntheticDictationAdmission,
    runFixture: suspend () -> Boolean = ::runRealtimeDictationFixtureDiagnostic,
    runComposition: suspend () -> Boolean = ::checkSyntheticDictationComposition,
    socketScenario: SyntheticDictationSocketScenario = SyntheticDictationSocketScenario.Complete,
    runSocketCheck: suspend () -> Boolean = { checkSyntheticDictationSocket(socketScenario).passed },
): Boolean {
    val context = currentCoroutineContext()
    context.ensureActive()
    val passed = try {
        checkAdmission() && runFixture() && run {
            context.ensureActive()
            runComposition()
        } && run {
            context.ensureActive()
            runSocketCheck()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    context.ensureActive()
    return passed
}

// The label is fixed fixture data. Constructing the recipient only parses a URI.
private fun fixtureRecipient() = RealtimeDictationRecipient.fromWorkspaceLabel("synthetic-dictation-fixture")

private fun checkSyntheticDictationAdmission(): Boolean {
    val recipient = fixtureRecipient() ?: return false
    val handoff = RealtimeDictationConnectionHandoff()
    val activation = handoff.activate()
    val generation = ConfigurationIdentity()
    val target = Target(recipient, generation)
    val observed = Target(fixtureRecipient() ?: return false, generation)
    val displayed = DisplayedRecipient(recipient.origin, recipient.model, recipient.route)

    var calls = 0
    var received: Target? = null
    val spy: (Target) -> Boolean = {
        calls++
        received = it
        true
    }

    val stale = handoff.propose(activation, target) ?: return false
    val original = handoff.propose(activation, target) ?: return false
    if (!handoff.bind(activation, original, original.capture, target, spy)) return false
    if (handoff.handoff(activation, original, original.capture, observed) != Result.Rejected || calls != 0) return false
    // This positive confirmation exists only inside the synthetic scenario.
    if (!handoff.confirm(activation, original, displayed)) return false
    var closes = 0
    val lease = RealtimeDictationConnectionHandoff.MemoryLease { closes++ }
    val acceptLease: (Target) -> RealtimeDictationConnectionHandoff.MemoryLease = {
        spy(it)
        lease
    }
    if (!handoff.bindLease(activation, original, original.capture, target, acceptLease)) return false
    if (handoff.handoff(activation, stale, stale.capture, observed) != Result.Rejected) return false
    if (handoff.handoff(activation, original, stale.capture, observed) != Result.Rejected || calls != 0) return false
    if (handoff.handoff(activation, original, original.capture, observed) != Result.AcceptedByPort) return false
    if (handoff.handoff(activation, original, original.capture, observed) != Result.Rejected) return false
    handoff.revoke(activation, stale)
    if (closes != 0 || calls != 1 || received !== target) return false
    handoff.revoke(activation, original)
    if (closes != 1) return false
    handoff.revoke(activation, original)
    if (closes != 1) return false

    val changed = handoff.propose(activation, target) ?: return false
    if (!handoff.confirm(activation, changed, displayed)) return false
    if (!handoff.bind(activation, changed, changed.capture, target, spy)) return false
    if (handoff.handoff(activation, changed, changed.capture, Target(recipient, ConfigurationIdentity())) != Result.Rejected) return false
    if (handoff.handoff(activation, changed, changed.capture, observed) != Result.Rejected) return false
    return calls == 1 && received === target
}

private suspend fun checkSyntheticDictationComposition(): Boolean =
    checkLeasedCapture(revokeAfterFirst = false) && checkLeasedCapture(revokeAfterFirst = true)

private suspend fun checkLeasedCapture(revokeAfterFirst: Boolean): Boolean = coroutineScope {
    val configuration = ConfigurationIdentity()
    val target = Target(fixtureRecipient() ?: return@coroutineScope false, configuration)
    val observed = Target(fixtureRecipient() ?: return@coroutineScope false, configuration)
    val displayed = DisplayedRecipient(target.recipient.origin, target.recipient.model, target.recipient.route)
    val owner = RealtimeDictationConnectionHandoff()
    val activation = owner.activate()
    var closes = 0
    val passed = try {
        val proposal = owner.propose(activation, target) ?: return@coroutineScope false
        val identity = proposal.capture
        if (!owner.confirm(activation, proposal, displayed)) return@coroutineScope false
        var sink: ReadinessSink? = null
        var starts = 0
        var leasedChild: Job? = null
        if (!owner.bindStartingLease(activation, proposal, identity, target) { bound, readiness ->
                if (bound !== target) return@bindStartingLease null
                starts++
                sink = readiness
                MemoryLease { closes++; leasedChild?.cancel() }
            }
        ) return@coroutineScope false
        if (owner.handoff(activation, proposal, identity, observed) != Result.AcceptedByPort || starts != 1) {
            return@coroutineScope false
        }
        val readiness = sink ?: return@coroutineScope false
        val capture = createRealtimeDictationFixtureCapture()
        val firstEvent = if (revokeAfterFirst) CompletableDeferred<Unit>() else null
        val events = mutableListOf<SpeechInputEvent>()
        var collections = 0
        val collector = async(start = CoroutineStart.LAZY) {
            collections++
            capture.events.collect { event ->
                events += event
                if (firstEvent != null) {
                    firstEvent.complete(Unit)
                    // Do not hand off another event while the owner is about to revoke.
                    awaitCancellation()
                }
            }
        }
        leasedChild = collector

        fun claim() = owner.claimReadiness(activation, proposal, identity, observed)
        if (claim() != null) return@coroutineScope false
        readiness.signal(Ready)
        // An accepted lease with a pending Ready still has not invoked the collector.
        if (collections != 0 || events.isNotEmpty() || collector.isActive || collector.isCompleted || closes != 0) {
            return@coroutineScope false
        }
        if (claim() != Ready || !collector.start()) return@coroutineScope false

        // CLOUD is just a label on the fixed fixture events, not a transport.
        val firstPartial = Partial(0, "synthetic", CLOUD)
        if (firstEvent == null) {
            collector.await()
            readiness.signal(Ready)
            claim() == null && closes == 0 && collections == 1 &&
                events == listOf(firstPartial, Partial(0, "", CLOUD), Final(0, "fixture final", CLOUD), Completed)
        } else {
            if (!select<Boolean> {
                    firstEvent.onAwait { true }
                    collector.onJoin { false }
                }
            ) {
                collector.await() // Propagate cancellation; normal completion without an event fails closed.
                return@coroutineScope false
            }
            val delivered = listOf(firstPartial)
            if (events != delivered || !collector.isActive || closes != 0) return@coroutineScope false
            owner.revoke(activation, proposal)
            owner.revoke(activation, proposal)
            if (closes != 1 || !collector.isCancelled) return@coroutineScope false
            collector.join()
            readiness.signal(Ready)
            claim() == null && collections == 1 && events == delivered
        }
    } finally {
        // Also cancels a child that never started. All owner operations stay on the caller context.
        owner.leave(activation)
    }
    passed && closes == 1
}

