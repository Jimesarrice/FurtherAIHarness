package dev.aiharness.device

import dev.aiharness.device.RealtimeDictationConnectionGate.CaptureIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.Proposal
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationConnectionHandoff.MemoryLease
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Result
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import org.junit.Test

class RealtimeDictationConnectionHandoffLifecycleTest {
    @Test
    fun `successful handoff owns only the original binding until exact revocation`() {
        val f = Fixture()
        val lease = CloseSpy()
        var calls = 0
        assertTrue(f.bind {
            assertSame(f.target, it)
            calls++
            lease
        })
        assertFalse(f.owner.bind(f.activation, f.proposal, f.proposal.capture, f.target) { error("rebind") })
        f.confirm()
        assertEquals(Result.Rejected, f.handoff(capture = CaptureIdentity()))
        assertEquals(0, calls)
        assertEquals(Result.AcceptedByPort, f.handoff())
        f.assertConsumed()
        assertEquals(1, calls)
        assertEquals(0, lease.closes)
        f.revoke()
        assertEquals(1, lease.closes)
        f.revoke()
        f.leave()
        f.assertConsumed()
        assertEquals(1, lease.closes)
    }

    @Test
    fun `stale foreign and lookalike identities cannot release the current lease`() {
        val f = Fixture()
        val foreign = Fixture()
        val current = checkNotNull(f.owner.propose(f.activation, f.target))
        val lookalike = Proposal(current.display, current.capture)
        val lease = CloseSpy()
        f.acquire(lease, current)
        f.revoke()
        f.revoke(lookalike)
        f.revoke(foreign.proposal)
        f.owner.revoke(foreign.activation, current)
        f.owner.leave(foreign.activation)
        assertNull(f.owner.propose(foreign.activation, f.target))
        assertEquals(Result.Rejected, f.handoff(proposal = lookalike))
        assertEquals(0, lease.closes)
        f.revoke(current)
        assertEquals(1, lease.closes)
    }

    @Test
    fun `leaving closes once and retires the activation`() {
        val f = Fixture()
        val lease = CloseSpy()
        f.acquire(lease)
        f.leave()
        assertEquals(1, lease.closes)
        f.leave()
        f.revoke()
        assertNull(f.owner.propose(f.activation, f.target))
        f.assertConsumed()
        assertEquals(1, lease.closes)
    }

    @Test
    fun `a valid replacement closes the old lease before returning a new proposal`() {
        val f = Fixture()
        val old = CloseSpy()
        f.acquire(old)
        val next = checkNotNull(f.owner.propose(f.activation, f.target))
        assertEquals(1, old.closes)
        f.assertConsumed()
        val replacement = CloseSpy()
        f.acquire(replacement, next)
        f.revoke()
        assertEquals(0, replacement.closes)
        f.revoke(next)
        assertEquals(1, replacement.closes)
        assertEquals(1, old.closes)
    }

    @Test
    fun `reactivating closes the old lease before a new activation can acquire`() {
        val f = Fixture()
        val old = CloseSpy()
        f.acquire(old)
        val next = f.owner.activate()
        assertEquals(1, old.closes)
        assertNull(f.owner.propose(f.activation, f.target))
        val proposal = checkNotNull(f.owner.propose(next, f.target))
        val replacement = CloseSpy()
        assertTrue(f.owner.bindLease(next, proposal, proposal.capture, f.target) { replacement })
        assertTrue(f.owner.confirm(next, proposal, proposal.display))
        assertEquals(Result.AcceptedByPort, f.owner.handoff(next, proposal, proposal.capture, f.observed()))
        f.leave()
        f.revoke()
        f.owner.revoke(f.activation, proposal)
        assertEquals(0, replacement.closes)
        f.owner.leave(next)
        assertEquals(1, replacement.closes)
        assertEquals(1, old.closes)
    }

    @Test
    fun `an unconfirmed or invalidated managed binding is never entered`() {
        val f = Fixture()
        assertTrue(f.bind { error("before confirmation") })
        assertEquals(Result.Rejected, f.handoff())
        assertTrue(f.bind { error("after generation changed") })
        f.confirm()
        assertEquals(Result.Rejected, f.handoff(observed = Target(f.target.recipient, ConfigurationIdentity())))
        f.assertConsumed()
        f.revoke()
    }

    @Test
    fun `null and ordinary port failure transfer nothing and cannot replay`() {
        for (outcome in listOf<() -> MemoryLease?>({ null }, { error("synthetic details") })) {
            val f = Fixture()
            val portOwned = CloseSpy()
            assertTrue(f.bind {
                try {
                    outcome()
                } finally {
                    portOwned.close()
                }
            })
            f.confirm()
            assertEquals(Result.Failed, f.handoff())
            f.assertConsumed()
            f.revoke()
            checkNotNull(f.owner.propose(f.activation, f.target))
            f.leave()
            assertEquals(1, portOwned.closes)
        }
    }

    @Test
    fun `port cancellation propagates unchanged without transfer or replay`() {
        val f = Fixture()
        val cancelled = CancellationException("fixture port cancelled")
        val portOwned = CloseSpy()
        assertTrue(f.bind {
            portOwned.close()
            throw cancelled
        })
        f.confirm()
        assertSame(cancelled, assertFailsWith<CancellationException> { f.handoff() })
        f.assertConsumed()
        f.revoke()
        val next = checkNotNull(f.owner.propose(f.activation, f.target))
        val managed = CloseSpy()
        f.acquire(managed, next)
        f.leave()
        assertEquals(1, portOwned.closes)
        assertEquals(1, managed.closes)
    }

    @Test
    fun `ordinary close failures do not escape any lifecycle path or cause a retry`() {
        for (retire in listOf<(Fixture) -> Unit>(
            { it.revoke() }, { it.leave() },
            { checkNotNull(it.owner.propose(it.activation, it.target)) }, { it.owner.activate() },
        )) {
            val f = Fixture()
            val lease = CloseSpy { error("synthetic close details") }
            f.acquire(lease)
            retire(f)
            assertEquals(1, lease.closes)
            f.assertConsumed()
            f.revoke()
            f.leave()
            f.owner.activate()
            assertEquals(1, lease.closes)
        }
    }

    @Test
    fun `close cancellation on replacement propagates before a proposal is consumed or published`() {
        val f = Fixture()
        val cancelled = CancellationException("fixture replacement cancelled")
        val old = CloseSpy { throw cancelled }
        f.acquire(old)
        assertSame(cancelled, assertFailsWith<CancellationException> { f.owner.propose(f.activation, f.target) })
        assertEquals(1, old.closes)
        f.assertConsumed()
        val next = checkNotNull(f.owner.propose(f.activation, f.target))
        val managed = CloseSpy()
        f.acquire(managed, next)
        f.revoke()
        assertEquals(0, managed.closes)
        f.revoke(next)
        assertEquals(1, managed.closes)
        assertEquals(1, old.closes)
    }

    @Test
    fun `close cancellation on activation does not strand an unreachable activation`() {
        val f = Fixture()
        val cancelled = CancellationException("fixture activation cancelled")
        val old = CloseSpy { throw cancelled }
        f.acquire(old)
        assertSame(cancelled, assertFailsWith<CancellationException> { f.owner.activate() })
        assertEquals(1, old.closes)
        f.assertConsumed()
        val next = checkNotNull(f.owner.propose(f.activation, f.target))
        val managed = CloseSpy()
        f.acquire(managed, next)
        val active = f.owner.activate()
        assertEquals(1, managed.closes)
        assertNull(f.owner.propose(f.activation, f.target))
        checkNotNull(f.owner.propose(active, f.target))
        assertEquals(1, old.closes)
    }

    @Test
    fun `close cancellation on exact revoke leaves admission consumed and resource detached`() {
        val f = Fixture()
        val cancelled = CancellationException("fixture revoke cancelled")
        val lease = CloseSpy { throw cancelled }
        f.acquire(lease)
        assertSame(cancelled, assertFailsWith<CancellationException> { f.revoke() })
        assertEquals(1, lease.closes)
        f.assertConsumed()
        f.revoke()
        checkNotNull(f.owner.propose(f.activation, f.target))
        f.leave()
        assertEquals(1, lease.closes)
    }

    @Test
    fun `close cancellation on leave still retires the activation and detaches the lease`() {
        val f = Fixture()
        val cancelled = CancellationException("fixture leave cancelled")
        val lease = CloseSpy { throw cancelled }
        f.acquire(lease)
        assertSame(cancelled, assertFailsWith<CancellationException> { f.leave() })
        assertEquals(1, lease.closes)
        assertNull(f.owner.propose(f.activation, f.target))
        f.assertConsumed()
        f.leave()
        f.revoke()
        f.owner.activate()
        assertEquals(1, lease.closes)
    }

    @Test
    fun `managed handoff and close both block lifecycle reentry and release the guard`() {
        val f = Fixture()
        fun assertBlocked() {
            assertEquals(Result.Rejected, f.handoff())
            assertFailsWith<IllegalStateException> { f.owner.activate() }
            assertFailsWith<IllegalStateException> { f.owner.propose(f.activation, f.target) }
            assertFailsWith<IllegalStateException> { f.owner.confirm(f.activation, f.proposal, f.proposal.display) }
            assertFailsWith<IllegalStateException> { f.owner.bind(f.activation, f.proposal, f.proposal.capture, f.target) { true } }
            assertFailsWith<IllegalStateException> { f.bind { error("nested bind") } }
            assertFailsWith<IllegalStateException> { f.revoke() }
            assertFailsWith<IllegalStateException> { f.leave() }
        }
        val lease = CloseSpy { assertBlocked() }
        assertTrue(f.bind { assertBlocked(); lease })
        f.confirm()
        assertEquals(Result.AcceptedByPort, f.handoff())
        assertEquals(0, lease.closes)
        f.revoke()
        assertEquals(1, lease.closes)
        val next = checkNotNull(f.owner.propose(f.activation, f.target))
        val managed = CloseSpy()
        f.acquire(managed, next)
        f.leave()
        assertEquals(1, managed.closes)
    }

    @Test
    fun `a foreign thread cannot acquire or release the lease`() {
        val f = Fixture()
        val lease = CloseSpy()
        val worker = Executors.newSingleThreadExecutor()
        try {
            assertTrue(f.bind { lease })
            f.confirm()
            worker.submit {
                assertFailsWith<IllegalStateException> { f.handoff() }
                assertFailsWith<IllegalStateException> { f.bind { error("foreign bind") } }
            }.get(5, SECONDS)
            assertEquals(Result.AcceptedByPort, f.handoff())
            worker.submit {
                assertFailsWith<IllegalStateException> { f.revoke() }
                assertFailsWith<IllegalStateException> { f.leave() }
                assertFailsWith<IllegalStateException> { f.owner.activate() }
                assertFailsWith<IllegalStateException> { f.owner.propose(f.activation, f.target) }
            }.get(5, SECONDS)
            assertEquals(0, lease.closes)
            f.revoke()
            assertEquals(1, lease.closes)
        } finally {
            worker.shutdownNow()
        }
    }

    private class CloseSpy(private val onClose: () -> Unit = {}) : MemoryLease {
        var closes = 0
            private set

        override fun close() {
            closes++
            onClose()
        }
    }

    private class Fixture {
        val owner = RealtimeDictationConnectionHandoff()
        val activation = owner.activate()
        val target = Target(recipient(), ConfigurationIdentity())
        val proposal = checkNotNull(owner.propose(activation, target))

        fun observed() = Target(recipient(), target.configuration)
        fun bind(proposal: Proposal = this.proposal, accept: (Target) -> MemoryLease?) =
            owner.bindLease(activation, proposal, proposal.capture, target, accept)

        fun confirm(proposal: Proposal = this.proposal) =
            assertTrue(owner.confirm(activation, proposal, proposal.display))

        fun handoff(
            proposal: Proposal = this.proposal,
            capture: CaptureIdentity = proposal.capture,
            observed: Target = observed(),
        ) = owner.handoff(activation, proposal, capture, observed)

        fun revoke(proposal: Proposal = this.proposal) = owner.revoke(activation, proposal)
        fun leave() = owner.leave(activation)

        fun acquire(lease: MemoryLease, proposal: Proposal = this.proposal) {
            assertTrue(bind(proposal) { lease })
            confirm(proposal)
            assertEquals(Result.AcceptedByPort, handoff(proposal))
        }

        fun assertConsumed() {
            assertFalse(bind { error("cannot bind a consumed attempt") })
            assertFalse(owner.confirm(activation, proposal, proposal.display))
            assertEquals(Result.Rejected, handoff())
        }
    }

    private companion object {
        fun recipient() = checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel("sample-workspace"))
    }
}
