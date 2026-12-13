package dev.aiharness.device

import dev.aiharness.device.RealtimeDictationConnectionGate.CaptureIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.Proposal
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Result
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import org.junit.Test

class RealtimeDictationConnectionHandoffTest {
    @Test
    fun `unconfirmed attempts never call the port and discard its callback`() {
        val f = Fixture()
        assertTrue(f.bind())
        assertFalse(f.owner.confirm(f.activation, f.proposal, f.proposal.display.copy(route = null)))
        assertEquals(Result.Rejected, f.handoff())
        assertEquals(0, f.calls)
        assertTrue(f.bind()) // The proposal is pending, but the rejected callback is not retained.
        f.confirm()
        assertEquals(Result.AcceptedByPort, f.handoff())
        assertEquals(1, f.calls)
    }

    @Test
    fun `same recipient value and same generation deliver only the fixed bound target once`() {
        val f = Fixture()
        val bound = f.observed()
        val observed = f.observed()
        assertNotSame(bound, observed)
        assertNotSame(bound.recipient, observed.recipient)
        assertNotSame(f.target, bound)
        assertEquals(bound.recipient, observed.recipient)
        assertTrue(f.bind(target = bound))
        assertFalse(f.bind(target = observed) { error("cannot replace the fixed port") })
        f.confirm()
        assertEquals(Result.AcceptedByPort, f.handoff(target = observed))
        assertSame(bound, f.received)
        f.assertTerminal()
        assertEquals(1, f.calls)
    }

    @Test
    fun `different observed address invalidates the attempt`() {
        val f = Fixture()
        assertTrue(f.bind())
        f.confirm()
        f.assertInvalidated(Target(recipient("other-workspace"), f.target.configuration))
    }

    @Test
    fun `different observed generation invalidates even before confirmation`() {
        val f = Fixture()
        assertTrue(f.bind())
        f.assertInvalidated(Target(recipient(), ConfigurationIdentity()))
    }

    @Test
    fun `missing observation invalidates and restoring it cannot deliver`() {
        val f = Fixture()
        assertTrue(f.bind())
        f.confirm()
        f.assertInvalidated(null)
    }

    @Test
    fun `port bound to a different capture invalidates the correctly identified attempt`() {
        val f = Fixture()
        assertTrue(f.bind(capture = CaptureIdentity()))
        f.confirm()
        f.assertInvalidated(f.observed())
    }

    @Test
    fun `port bound to a different target or generation cannot receive a correct observation`() {
        for (bindWrongTarget in listOf<(Fixture) -> Target>(
            { Target(recipient("other-workspace"), it.target.configuration) },
            { Target(recipient(), ConfigurationIdentity()) },
        )) {
            val f = Fixture()
            assertTrue(f.bind(target = bindWrongTarget(f)))
            f.confirm()
            f.assertInvalidated(f.observed())
        }
    }

    @Test
    fun `matching port and observation cannot override a different confirmed target`() {
        val f = Fixture()
        val wrong = Target(recipient("other-workspace"), f.target.configuration)
        assertTrue(f.bind(target = wrong))
        f.confirm()
        f.assertInvalidated(wrong)
    }

    @Test
    fun `missing port also invalidates rather than permitting later delivery`() {
        val f = Fixture()
        f.confirm()
        f.assertInvalidated(f.observed())
    }

    @Test
    fun `stale foreign lookalike and wrong capture calls do not affect the real attempt`() {
        val f = Fixture()
        val old = f.proposal
        assertTrue(f.bind())
        f.confirm()
        val foreign = Fixture()
        val current = checkNotNull(f.owner.propose(f.activation, f.target))
        val lookalike = Proposal(current.display, current.capture)
        assertTrue(f.owner.bind(f.activation, current, current.capture, f.target, f::spy))
        assertTrue(f.owner.confirm(f.activation, current, current.display))
        assertFalse(f.owner.bind(f.activation, old, current.capture, f.target, f::spy))
        assertEquals(Result.Rejected, f.owner.handoff(f.activation, old, old.capture, f.observed()))
        assertEquals(Result.Rejected, f.owner.handoff(f.activation, old, current.capture, null))
        assertEquals(Result.Rejected, f.owner.handoff(f.activation, lookalike, current.capture, null))
        assertEquals(Result.Rejected, f.owner.handoff(f.activation, foreign.proposal, current.capture, null))
        assertEquals(Result.Rejected, f.owner.handoff(foreign.activation, current, current.capture, null))
        assertEquals(Result.Rejected, f.owner.handoff(f.activation, current, old.capture, null))
        assertEquals(Result.Rejected, f.owner.handoff(f.activation, current, foreign.proposal.capture, f.observed()))
        assertEquals(Result.Rejected, f.owner.handoff(f.activation, current, null, null))
        f.owner.revoke(f.activation, old)
        f.owner.revoke(f.activation, lookalike)
        f.owner.leave(foreign.activation)
        assertNull(f.owner.propose(foreign.activation, f.target))
        assertEquals(0, f.calls)
        assertEquals(Result.AcceptedByPort, f.owner.handoff(f.activation, current, current.capture, f.observed()))
        assertEquals(1, f.calls)
    }

    @Test
    fun `pre-delivery stop cancel or leave removes its callback`() {
        val stopped = Fixture()
        assertTrue(stopped.bind())
        stopped.confirm()
        stopped.owner.revoke(stopped.activation, stopped.proposal)
        stopped.assertTerminal()
        assertEquals(0, stopped.calls)

        val cancelled = Fixture()
        assertTrue(cancelled.bind())
        cancelled.owner.revoke(cancelled.activation, cancelled.proposal)
        cancelled.assertTerminal()
        assertEquals(0, cancelled.calls)

        val left = Fixture()
        assertTrue(left.bind())
        left.confirm()
        left.owner.leave(left.activation)
        left.assertTerminal()
        assertNull(left.owner.propose(left.activation, left.target))
        assertEquals(0, left.calls)
    }

    @Test
    fun `port false and ordinary exception return only failure without retry`() {
        for (outcome in listOf<() -> Boolean>({ false }, { error("synthetic sensitive details") })) {
            val f = Fixture()
            assertTrue(f.bind { f.spy(it); outcome() })
            f.confirm()
            assertEquals(Result.Failed, f.handoff())
            f.assertTerminal()
            assertEquals(1, f.calls)
        }
    }

    @Test
    fun `cancellation propagates unchanged but never reopens admission`() {
        val f = Fixture()
        val cancelled = CancellationException("synthetic cancellation")
        assertTrue(f.bind { f.spy(it); throw cancelled })
        f.confirm()
        assertSame(cancelled, assertFailsWith<CancellationException> { f.handoff() })
        f.assertTerminal()
        assertEquals(1, f.calls)
        // Even an exceptional delivery releases the reentry guard for a new attempt.
        val next = checkNotNull(f.owner.propose(f.activation, f.target))
        assertTrue(f.owner.confirm(f.activation, next, next.display))
        assertTrue(f.owner.bind(f.activation, next, next.capture, f.target, f::spy))
        assertEquals(Result.AcceptedByPort, f.owner.handoff(f.activation, next, next.capture, f.observed()))
        assertEquals(2, f.calls)
    }

    @Test
    fun `reentrant handoff and lifecycle operations cannot disturb outer delivery`() {
        val f = Fixture()
        assertTrue(f.bind { target ->
            assertSame(f.target, target)
            assertEquals(Result.Rejected, f.handoff())
            assertFailsWith<IllegalStateException> { f.owner.activate() }
            assertFailsWith<IllegalStateException> { f.owner.propose(f.activation, f.target) }
            assertFailsWith<IllegalStateException> { f.owner.confirm(f.activation, f.proposal, f.proposal.display) }
            assertFailsWith<IllegalStateException> { f.bind() }
            assertFailsWith<IllegalStateException> { f.owner.revoke(f.activation, f.proposal) }
            assertFailsWith<IllegalStateException> { f.owner.leave(f.activation) }
            f.spy(target)
        })
        f.confirm()
        assertEquals(Result.AcceptedByPort, f.handoff())
        f.assertTerminal()
        assertEquals(1, f.calls)
        val next = checkNotNull(f.owner.propose(f.activation, f.target))
        assertTrue(f.owner.confirm(f.activation, next, next.display))
    }

    @Test
    fun `calls from outside the owner thread never disturb the confirmed attempt`() {
        val f = Fixture()
        assertTrue(f.bind())
        f.confirm()
        val worker = Executors.newSingleThreadExecutor()
        try {
            worker.submit {
                assertFailsWith<IllegalStateException> { f.handoff() }
                assertFailsWith<IllegalStateException> { f.owner.activate() }
                assertFailsWith<IllegalStateException> { f.owner.propose(f.activation, f.target) }
                assertFailsWith<IllegalStateException> { f.owner.confirm(f.activation, f.proposal, f.proposal.display) }
                assertFailsWith<IllegalStateException> { f.bind() }
                assertFailsWith<IllegalStateException> { f.owner.revoke(f.activation, f.proposal) }
                assertFailsWith<IllegalStateException> { f.owner.leave(f.activation) }
            }.get(5, SECONDS)
        } finally {
            worker.shutdownNow()
        }
        assertEquals(0, f.calls)
        assertEquals(Result.AcceptedByPort, f.handoff())
        assertEquals(1, f.calls)
    }

    private class Fixture {
        val owner = RealtimeDictationConnectionHandoff()
        val activation = owner.activate()
        val target = Target(recipient(), ConfigurationIdentity())
        val proposal = checkNotNull(owner.propose(activation, target))
        var calls = 0
            private set
        var received: Target? = null
            private set

        fun observed() = Target(recipient(), target.configuration)
        fun spy(target: Target): Boolean {
            calls++
            received = target
            return true
        }

        fun bind(capture: CaptureIdentity = proposal.capture, target: Target = this.target, accept: (Target) -> Boolean = ::spy) =
            owner.bind(activation, proposal, capture, target, accept)

        fun confirm() = assertTrue(owner.confirm(activation, proposal, proposal.display.copy()))
        fun handoff(target: Target? = observed()) = owner.handoff(activation, proposal, proposal.capture, target)

        fun assertTerminal() {
            assertFalse(bind())
            assertFalse(owner.confirm(activation, proposal, proposal.display))
            assertEquals(Result.Rejected, handoff())
        }

        fun assertInvalidated(observation: Target?) {
            assertEquals(Result.Rejected, handoff(observation))
            assertTerminal()
            assertEquals(0, calls)
        }
    }

    private companion object {
        fun recipient(label: String = "sample-workspace"): RealtimeDictationRecipient =
            checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel(label))
    }
}
