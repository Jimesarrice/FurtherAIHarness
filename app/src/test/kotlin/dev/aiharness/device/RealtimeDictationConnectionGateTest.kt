package dev.aiharness.device

import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

class RealtimeDictationConnectionGateTest {
    @Test
    fun `confirmation requires the exact displayed origin model and realtime route and is not repeatable`() {
        val f = Fixture()
        val display = f.proposal.display
        assertEquals(f.target.recipient.origin, display.origin)
        assertEquals(f.target.recipient.model, display.model)
        assertEquals(RealtimeDictationRecipient.Route.REALTIME, display.route)
        assertFalse(f.admit())
        for (wrong in listOf(
            display.copy(origin = recipient("sample-other").origin),
            display.copy(model = "sample-other-model"),
            display.copy(route = null),
        )) {
            assertFalse(f.gate.confirm(f.activation, f.proposal, wrong))
            assertFalse(f.admit())
        }
        assertTrue(f.gate.confirm(f.activation, f.proposal, display.copy()))
        assertFalse(f.gate.confirm(f.activation, f.proposal, display))
        assertTrue(f.admit())
    }

    @Test
    fun `precise connection succeeds only once even when delivery outcome is unknown`() {
        val f = Fixture()
        f.confirm()
        assertTrue(f.admit())
        assertFalse(f.admit())
        assertFalse(f.gate.confirm(f.activation, f.proposal, f.proposal.display))
        assertFalse(f.admit())
    }

    @Test
    fun `an independent equal recipient value with the same token is admissible`() {
        val f = Fixture()
        val actual = Target(recipient(), f.target.configuration)
        assertNotSame(f.target.recipient, actual.recipient)
        assertEquals(f.target.recipient, actual.recipient)
        f.confirm()
        assertTrue(f.admit(actual))
        assertFalse(f.admit(f.target))
    }

    @Test
    fun `two simultaneous admissions consume one attempt exactly once`() {
        val f = Fixture()
        f.confirm()
        val start = CyclicBarrier(3)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val results = List(2) {
                workers.submit(Callable {
                    start.await(5, SECONDS)
                    f.admit()
                })
            }
            start.await(5, SECONDS)
            assertEquals(1, results.count { it.get(5, SECONDS) })
            assertFalse(f.admit())
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `a different workspace revokes even if the original workspace is observed again`() {
        val f = Fixture()
        f.confirm()
        assertFalse(f.admit(Target(recipient("sample-other"), f.target.configuration)))
        assertFalse(f.admit())
        assertFalse(f.gate.confirm(f.activation, f.proposal, f.proposal.display))
    }

    @Test
    fun `a different configuration token revokes the same target even across rollback`() {
        val f = Fixture()
        f.confirm()
        assertFalse(f.admit(Target(f.target.recipient, ConfigurationIdentity())))
        assertFalse(f.admit(Target(recipient(), ConfigurationIdentity())))
        assertFalse(f.admit())
    }

    @Test
    fun `a missing target revokes and later restoration cannot admit`() {
        val f = Fixture()
        f.confirm()
        assertFalse(f.admit(null))
        assertFalse(f.admit())
        assertFalse(f.gate.confirm(f.activation, f.proposal, f.proposal.display))
    }

    @Test
    fun `current observation of change revokes before confirmation too`() {
        val f = Fixture()
        assertFalse(f.admit(Target(f.target.recipient, ConfigurationIdentity())))
        assertFalse(f.gate.confirm(f.activation, f.proposal, f.proposal.display))
        assertFalse(f.admit())
    }

    @Test
    fun `rejecting an unconfirmed proposal and canceling a confirmed one both revoke`() {
        val f = Fixture()
        f.gate.revoke(f.activation, f.proposal)
        assertFalse(f.gate.confirm(f.activation, f.proposal, f.proposal.display))
        assertFalse(f.admit())

        val next = checkNotNull(f.gate.propose(f.activation, f.target))
        assertTrue(f.gate.confirm(f.activation, next, next.display))
        f.gate.revoke(f.activation, next)
        assertFalse(f.gate.admit(f.activation, next, next.capture, f.target))
        assertFalse(f.gate.confirm(f.activation, next, next.display))
    }

    @Test
    fun `reproposal changes identities and stale foreign or wrong capture calls cannot revoke or consume`() {
        val f = Fixture()
        f.confirm()
        val old = f.proposal
        val next = checkNotNull(f.gate.propose(f.activation, f.target))
        assertNotSame(old, next)
        assertNotSame(old.capture, next.capture)
        assertEquals(old.display, next.display)
        assertFalse(f.gate.admit(f.activation, next, next.capture, f.target))
        assertTrue(f.gate.confirm(f.activation, next, next.display))

        val foreign = Fixture()
        val lookalike = RealtimeDictationConnectionGate.Proposal(next.display, next.capture)
        assertFalse(f.gate.confirm(f.activation, lookalike, next.display))
        assertFalse(f.gate.admit(f.activation, lookalike, next.capture, f.target))
        assertFalse(f.gate.admit(f.activation, lookalike, next.capture, null))
        assertFalse(f.gate.admit(f.activation, old, old.capture, f.target))
        assertFalse(f.gate.admit(f.activation, old, next.capture, null))
        assertFalse(f.gate.admit(foreign.activation, next, next.capture, f.target))
        assertFalse(f.gate.admit(foreign.activation, next, next.capture, null))
        assertFalse(f.gate.admit(f.activation, foreign.proposal, next.capture, null))
        assertFalse(f.gate.admit(f.activation, next, old.capture, f.target))
        assertFalse(f.gate.admit(f.activation, next, old.capture, null))
        assertFalse(f.gate.admit(f.activation, next, foreign.proposal.capture, null))
        assertFalse(f.gate.admit(f.activation, next, null, null))
        f.gate.revoke(f.activation, old)
        f.gate.revoke(foreign.activation, next)
        f.gate.revoke(f.activation, lookalike)
        f.gate.leave(foreign.activation)
        assertNull(f.gate.propose(foreign.activation, f.target))
        assertTrue(f.gate.admit(f.activation, next, next.capture, f.target))
    }

    @Test
    fun `leaving and entering the same page requires a fresh activation and proposal`() {
        val f = Fixture()
        f.confirm()
        f.gate.leave(f.activation)
        assertFalse(f.admit())
        assertNull(f.gate.propose(f.activation, f.target))

        val entry = f.gate.activate()
        val next = checkNotNull(f.gate.propose(entry, f.target))
        assertNotSame(f.activation, entry)
        assertNotSame(f.proposal, next)
        assertNotSame(f.proposal.capture, next.capture)
        assertFalse(f.gate.confirm(entry, f.proposal, next.display))
        assertFalse(f.gate.admit(entry, next, next.capture, f.target))
        assertTrue(f.gate.confirm(entry, next, next.display))
        f.gate.leave(f.activation)
        assertFalse(f.gate.admit(f.activation, next, next.capture, null))
        assertTrue(f.gate.admit(entry, next, next.capture, f.target))
    }

    @Test
    fun `foreground replacement without a prior leave also revokes the old activation`() {
        val f = Fixture()
        f.confirm()
        val entry = f.gate.activate()
        assertFalse(f.admit())
        assertFalse(f.gate.confirm(entry, f.proposal, f.proposal.display))
        assertNull(f.gate.propose(f.activation, f.target))
    }

    private class Fixture {
        val gate = RealtimeDictationConnectionGate()
        val activation = gate.activate()
        val target = Target(recipient(), ConfigurationIdentity())
        val proposal = checkNotNull(gate.propose(activation, target))

        fun confirm() = assertTrue(gate.confirm(activation, proposal, proposal.display))

        fun admit(actual: Target? = target): Boolean =
            gate.admit(activation, proposal, proposal.capture, actual)
    }

    private companion object {
        fun recipient(label: String = "sample-workspace"): RealtimeDictationRecipient =
            checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel(label))
    }
}
