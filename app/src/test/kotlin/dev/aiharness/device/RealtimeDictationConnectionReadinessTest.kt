package dev.aiharness.device

import dev.aiharness.device.RealtimeDictationConnectionGate.Activation
import dev.aiharness.device.RealtimeDictationConnectionGate.CaptureIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.Proposal
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationConnectionHandoff.MemoryLease
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Readiness.Failed
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Readiness.Ready
import dev.aiharness.device.RealtimeDictationConnectionHandoff.ReadinessSink
import dev.aiharness.device.RealtimeDictationConnectionHandoff.Result
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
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

class RealtimeDictationConnectionReadinessTest {
    @Test
    fun `binding is not consent and acceptance is not readiness`() {
        val f = Fixture()
        val lease = CloseSpy()
        lateinit var sink: ReadinessSink
        var starts = 0
        val start: (Target, ReadinessSink) -> MemoryLease? = { target, signal ->
            assertSame(f.target, target)
            starts++
            sink = signal
            lease
        }
        assertTrue(f.bind(start = start))
        assertNull(f.claim())
        assertEquals(Result.Rejected, f.handoff())
        assertEquals(0, starts)
        // The historical handoff detaches the port on an exact unconfirmed handoff.
        assertTrue(f.bind(start = start))
        f.confirm()
        assertEquals(Result.AcceptedByPort, f.handoff())
        assertEquals(1, starts)
        assertNull(f.claim())
        f.assertConsumed()
        sink.signal(Ready)
        assertEquals(Ready, f.claim())
        assertEquals(0, lease.closes)
        f.revoke()
        assertEquals(1, lease.closes)
    }

    @Test
    fun `inline ready cannot be observed during start and is claimed once after transfer`() {
        val f = Fixture()
        val lease = CloseSpy()
        lateinit var sink: ReadinessSink
        assertTrue(f.bind { _, signal ->
            sink = signal
            sink.signal(Ready)
            sink.signal(Ready)
            assertNull(f.claim())
            assertEquals(Result.Rejected, f.handoff())
            assertFailsWith<IllegalStateException> { f.revoke() }
            lease
        })
        f.confirm()
        assertEquals(Result.AcceptedByPort, f.handoff())
        assertEquals(Ready, f.claim())
        sink.signal(Ready)
        assertNull(f.claim())
        assertEquals(0, lease.closes)
        f.revoke()
        assertEquals(1, lease.closes)
    }

    @Test
    fun `inline signals are discarded on null exception and cancellation without accepting port resources`() {
        val cancelled = CancellationException("fixture start cancelled")
        for (error in listOf(null, IllegalStateException("synthetic start failure"), cancelled)) {
            val f = Fixture()
            val portOwned = CloseSpy()
            lateinit var old: ReadinessSink
            assertTrue(f.bind { _, signal ->
                old = signal
                old.signal(Ready)
                try {
                    if (error != null) throw error
                    null
                } finally {
                    portOwned.close()
                }
            })
            f.confirm()
            if (error === cancelled) {
                assertSame(cancelled, assertFailsWith<CancellationException> { f.handoff() })
            } else {
                assertEquals(Result.Failed, f.handoff())
            }
            old.signal(Failed)
            assertNull(f.claim())
            f.assertConsumed()
            f.revoke()
            val next = f.replace()
            val replacement = CloseSpy()
            val fresh = f.start(replacement, next)
            assertNotSame(old, fresh)
            old.signal(Ready)
            old.signal(Failed)
            assertNull(f.claim(proposal = next))
            fresh.signal(Ready)
            assertEquals(Ready, f.claim(proposal = next))
            f.leave()
            assertEquals(1, portOwned.closes)
            assertEquals(1, replacement.closes)
        }
    }

    @Test
    fun `wrong ticket activation or capture cannot disturb current pending observation`() {
        val f = Fixture()
        val next = f.replace()
        val lease = CloseSpy()
        f.start(lease, next).signal(Ready)
        val lookalike = Proposal(next.display, next.capture)
        assertNull(f.claim(proposal = f.proposal, observed = null))
        assertNull(f.claim(proposal = lookalike, observed = null))
        assertNull(f.claim(activation = Activation(), proposal = next, observed = null))
        assertNull(f.claim(proposal = next, capture = f.proposal.capture, observed = null))
        assertNull(f.claim(proposal = next, capture = null, observed = null))
        val observed = f.observed()
        assertEquals(f.target.recipient, observed.recipient)
        assertNotSame(f.target.recipient, observed.recipient)
        assertEquals(Ready, f.claim(proposal = next, observed = observed))
        assertEquals(0, lease.closes)
        f.revoke(next)
        assertEquals(1, lease.closes)
    }

    @Test
    fun `missing changed recipient or changed generation retires the exact lease without publication`() {
        for (changed in listOf<(Fixture) -> Target?>(
            { null },
            { Target(recipient("another-workspace"), it.target.configuration) },
            { Target(it.target.recipient, ConfigurationIdentity()) },
        )) {
            for (claimed in listOf(false, true)) {
                val f = Fixture()
                val lease = CloseSpy()
                val sink = f.start(lease)
                sink.signal(Ready)
                if (claimed) assertEquals(Ready, f.claim())
                assertNull(f.claim(observed = changed(f)))
                assertEquals(1, lease.closes)
                sink.signal(Failed)
                assertNull(f.claim())
                f.revoke()
                assertEquals(1, lease.closes)
            }
        }
    }

    @Test
    fun `failed overwrites unclaimed ready and ignores duplicates and later ready`() {
        val f = Fixture()
        val lease = CloseSpy()
        val sink = f.start(lease, initialReady = true)
        sink.signal(Failed)
        sink.signal(Ready)
        sink.signal(Failed)
        assertEquals(0, lease.closes)
        assertEquals(Failed, f.claim())
        assertEquals(1, lease.closes)
        sink.signal(Ready)
        sink.signal(Failed)
        assertNull(f.claim())
        f.leave()
        assertEquals(1, lease.closes)
    }

    @Test
    fun `claimed ready is followed by a distinct terminal failure despite ordinary close exception`() {
        val f = Fixture()
        val lease = CloseSpy { error("synthetic close failure") }
        val sink = f.start(lease, initialReady = true)
        assertEquals(Ready, f.claim())
        assertNull(f.claim())
        sink.signal(Failed)
        sink.signal(Ready)
        assertEquals(0, lease.closes)
        assertEquals(Failed, f.claim())
        assertEquals(1, lease.closes)
        assertNull(f.claim())
        f.revoke()
        assertEquals(1, lease.closes)
    }

    @Test
    fun `failure close cancellation is unchanged and cannot replay the terminal observation`() {
        val f = Fixture()
        val cancelled = CancellationException("fixture close cancelled")
        val lease = CloseSpy { throw cancelled }
        val sink = f.start(lease)
        sink.signal(Failed)
        assertSame(cancelled, assertFailsWith<CancellationException> { f.claim() })
        assertEquals(1, lease.closes)
        sink.signal(Ready)
        sink.signal(Failed)
        assertNull(f.claim())
        f.revoke()
        f.replace()
        assertEquals(1, lease.closes)
    }

    @Test
    fun `pending and claimed readiness are retired by each lifecycle path before closing`() {
        val retirements = listOf<(Fixture) -> Unit>(
            { it.revoke() }, { it.leave() }, { it.replace() }, { it.owner.activate() },
        )
        for (retire in retirements) {
            for (claimed in listOf(false, true)) {
                val f = Fixture()
                lateinit var sink: ReadinessSink
                val lease = CloseSpy {
                    sink.signal(Failed)
                    assertNull(f.claim())
                    assertEquals(Result.Rejected, f.handoff())
                    assertFailsWith<IllegalStateException> { f.replace() }
                    assertFailsWith<IllegalStateException> { f.revoke() }
                }
                sink = f.start(lease, initialReady = true)
                if (claimed) assertEquals(Ready, f.claim())
                retire(f)
                assertEquals(1, lease.closes)
                sink.signal(Ready)
                sink.signal(Failed)
                assertNull(f.claim())
                f.revoke()
                f.leave()
                assertEquals(1, lease.closes)
            }
        }
    }

    @Test
    fun `replacement and activation cancellation retire the old slot before publishing a new identity`() {
        for (replace in listOf<(Fixture) -> Unit>({ it.replace() }, { it.owner.activate() })) {
            val f = Fixture()
            val cancelled = CancellationException("fixture replacement cancelled")
            val lease = CloseSpy { throw cancelled }
            val old = f.start(lease, initialReady = true)
            assertSame(cancelled, assertFailsWith<CancellationException> { replace(f) })
            old.signal(Failed)
            assertNull(f.claim())
            f.assertConsumed()
            val next = f.replace() // The original activation is still current.
            val replacement = CloseSpy()
            val fresh = f.start(replacement, next)
            old.signal(Ready)
            assertNull(f.claim(proposal = next))
            fresh.signal(Ready)
            assertEquals(Ready, f.claim(proposal = next))
            f.leave()
            assertEquals(1, lease.closes)
            assertEquals(1, replacement.closes)
        }
    }

    @Test
    fun `foreign ready before revoke is discarded when not claimed`() = onWorker { worker ->
        val f = Fixture()
        val owner = Thread.currentThread()
        lateinit var sink: ReadinessSink
        var signalledDuringClose = false
        val lease = CloseSpy {
            // A foreign signal during close must not need a monitor held by the owner.
            worker.submit { sink.signal(Failed) }.get(5, SECONDS)
            signalledDuringClose = true
        }
        sink = f.start(lease)
        worker.submit {
            assertNotSame(owner, Thread.currentThread())
            sink.signal(Ready)
            assertFailsWith<IllegalStateException> { f.claim() }
            assertFailsWith<IllegalStateException> { f.revoke() }
        }.get(5, SECONDS)
        assertEquals(0, lease.closes)
        f.revoke()
        assertEquals(1, lease.closes)
        assertTrue(signalledDuringClose)
        assertNull(f.claim())
    }

    @Test
    fun `revoke and replacement before foreign old signal leave new slot untouched`() = onWorker { worker ->
        val f = Fixture()
        val oldLease = CloseSpy()
        val old = f.start(oldLease)
        val entered = CountDownLatch(1)
        val replaced = CountDownLatch(1)
        val late = worker.submit {
            entered.countDown()
            assertTrue(replaced.await(5, SECONDS))
            old.signal(Ready)
            old.signal(Failed)
        }
        assertTrue(entered.await(5, SECONDS))
        f.revoke()
        val next = f.replace()
        val replacement = CloseSpy()
        val fresh = f.start(replacement, next)
        fresh.signal(Ready)
        replaced.countDown()
        late.get(5, SECONDS)
        assertNull(f.claim())
        assertEquals(Ready, f.claim(proposal = next))
        assertNull(f.claim(proposal = next))
        assertEquals(1, oldLease.closes)
        assertEquals(0, replacement.closes)
        f.revoke(next)
        assertEquals(1, replacement.closes)
    }

    private fun onWorker(block: (ExecutorService) -> Unit) {
        val worker = Executors.newSingleThreadExecutor()
        try {
            block(worker)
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
        val proposal = replace()

        fun observed() = Target(recipient(), target.configuration)
        fun replace() = checkNotNull(owner.propose(activation, target))

        fun bind(proposal: Proposal = this.proposal, start: (Target, ReadinessSink) -> MemoryLease?) =
            owner.bindStartingLease(activation, proposal, proposal.capture, target, start)

        fun confirm(proposal: Proposal = this.proposal) =
            assertTrue(owner.confirm(activation, proposal, proposal.display))

        fun handoff(proposal: Proposal = this.proposal, observed: Target? = observed()) =
            owner.handoff(activation, proposal, proposal.capture, observed)

        fun claim(
            activation: Activation = this.activation,
            proposal: Proposal = this.proposal,
            capture: CaptureIdentity? = proposal.capture,
            observed: Target? = observed(),
        ) = owner.claimReadiness(activation, proposal, capture, observed)

        fun revoke(proposal: Proposal = this.proposal) = owner.revoke(activation, proposal)
        fun leave() = owner.leave(activation)

        fun start(lease: MemoryLease, proposal: Proposal = this.proposal, initialReady: Boolean = false): ReadinessSink {
            lateinit var sink: ReadinessSink
            assertTrue(bind(proposal) { target, signal ->
                assertSame(this.target, target)
                sink = signal
                if (initialReady) sink.signal(Ready)
                lease
            })
            confirm(proposal)
            assertEquals(Result.AcceptedByPort, handoff(proposal))
            return sink
        }

        fun assertConsumed() {
            assertFalse(bind { _, _ -> error("cannot start a consumed attempt") })
            assertFalse(owner.confirm(activation, proposal, proposal.display))
            assertEquals(Result.Rejected, handoff())
        }
    }

    private companion object {
        fun recipient(label: String = "sample-workspace") =
            checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel(label))
    }
}
