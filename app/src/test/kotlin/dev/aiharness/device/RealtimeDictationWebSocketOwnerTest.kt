package dev.aiharness.device

import dev.aiharness.device.RealtimeDictationConnectionGate.Activation
import dev.aiharness.device.RealtimeDictationConnectionGate.CaptureIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.Proposal
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartResult.Failed
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartResult.Rejected
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartResult.Started
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartSnapshot
import dev.aiharness.device.RealtimeDictationWebSocketTransport.Status.Ended
import dev.aiharness.device.RealtimeDictationWebSocketTransport.Status.Upgraded
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Test

class RealtimeDictationWebSocketOwnerTest {
    @Test
    fun exactDisplayedConsentAndOriginalCaptureAreRequiredAndConsumeOnce() = with(Fixture()) {
        val stale = owner.activate()
        val activation = owner.activate()
        val old = propose(activation)
        val proposal = propose(activation)
        assertFalse(owner.confirm(stale, proposal, proposal.display))
        assertFalse(owner.confirm(activation, old, old.display))
        assertFalse(owner.confirm(activation, proposal, proposal.display.copy(route = null)))
        assertFalse(owner.confirm(activation, proposal, proposal.display.copy(model = "fixture-other")))
        assertFalse(owner.confirm(activation, proposal, proposal.display.copy(origin = other.origin)))
        assertEquals(Rejected, start(activation, proposal))
        assertTrue(owner.confirm(activation, proposal, proposal.display.copy()))
        assertFalse(owner.confirm(activation, proposal, proposal.display))
        assertEquals(Rejected, start(stale, proposal, snapshot = null))
        assertEquals(Rejected, start(activation, old, snapshot = null))
        assertEquals(Rejected, start(activation, proposal, capture = old.capture, snapshot = null))
        assertEquals(Rejected, start(activation, proposal, capture = null))
        assertTrue(factory.sockets.isEmpty())

        val equivalent = Target(recipient(), target.configuration)
        assertEquals(Started, start(activation, proposal, snapshot = snapshot(equivalent)))
        val request = factory.sockets.single().request()
        assertEquals(target.recipient.endpoint.host, request.url.host)
        assertEquals("Bearer $bearer", request.header("Authorization"))
        assertEquals(Rejected, start(activation, proposal))
        assertFalse(owner.confirm(activation, proposal, proposal.display))
        assertEquals(1, factory.sockets.size)
        owner.leave(activation)
    }

    @Test
    fun missingOrChangedActualTargetRevokesOnlyExactAttempt() = with(Fixture()) {
        val activation = owner.activate()
        for (observed in listOf(null, snapshot(Target(other, target.configuration)), snapshot(Target(recipient(), ConfigurationIdentity())))) {
            val proposal = confirmed(activation)
            assertEquals(Rejected, start(activation, proposal, snapshot = observed))
            assertEquals(Rejected, start(activation, proposal))
            assertFalse(owner.confirm(activation, proposal, proposal.display))
        }
        val unconfirmed = propose(activation)
        assertEquals(Rejected, start(activation, unconfirmed, snapshot = null))
        assertFalse(owner.confirm(activation, unconfirmed, unconfirmed.display))
        assertTrue(factory.sockets.isEmpty())
    }

    @Test
    fun rollbackRequiresFreshGenerationAndConsentEvenWithSameRecipientAndBearer() = with(Fixture()) {
        val activation = owner.activate()
        val first = confirmed(activation)
        val changed = Target(recipient(), ConfigurationIdentity())
        val rolledBack = Target(recipient(), ConfigurationIdentity())
        assertEquals(Rejected, start(activation, first, snapshot = snapshot(changed)))
        val second = confirmed(activation, changed)
        assertEquals(Rejected, start(activation, second, snapshot = snapshot(rolledBack)))
        assertEquals(Rejected, start(activation, first, snapshot = snapshot(rolledBack)))
        assertTrue(factory.sockets.isEmpty())
        val third = confirmed(activation, rolledBack)
        assertEquals(Started, start(activation, third, snapshot = snapshot(rolledBack)))
        assertEquals(1, factory.sockets.size)
        owner.leave(activation)
    }

    @Test
    fun invalidBearerConsumesAndSnapshotStringRedactsBothInputs() = with(Fixture()) {
        val activation = owner.activate()
        val proposal = confirmed(activation)
        assertEquals("StartSnapshot(redacted)", snapshot().toString())
        assertEquals(Failed, start(activation, proposal, snapshot = StartSnapshot(target, "fixture\ninvalid")))
        assertEquals(Rejected, start(activation, proposal))
        assertFalse(owner.confirm(activation, proposal, proposal.display))
        assertTrue(factory.sockets.isEmpty())
    }

    @Test
    fun factoryExceptionAndCancellationConsumeWithoutTakingAnUnreturnedSocket() = with(Fixture()) {
        val activation = owner.activate()
        val cancelled = CancellationException("fixture cancellation")
        for (failure in listOf(IllegalStateException("fixture detail"), cancelled)) {
            val proposal = confirmed(activation)
            factory.duringStart = { it.open(); throw failure }
            if (failure === cancelled) {
                assertSame(cancelled, assertFailsWith<CancellationException> { start(activation, proposal) })
            } else assertEquals(Failed, start(activation, proposal))
            val socket = factory.sockets.last()
            socket.open()
            socket.fail()
            assertNull(poll(activation, proposal))
            assertEquals(Rejected, start(activation, proposal))
            owner.revoke(activation, proposal)
            assertEquals(0, socket.cancels)
        }
        assertEquals(2, factory.sockets.size)
    }

    @Test
    fun earlyUpgradeAndTerminalAreDistinctAndClaimedOnce() = with(Fixture()) {
        val activation = owner.activate()
        val proposal = confirmed(activation)
        factory.duringStart = { it.open() }
        assertEquals(Started, start(activation, proposal))
        val socket = factory.sockets.single()
        assertEquals(Upgraded, poll(activation, proposal, observed = Target(recipient(), target.configuration)))
        socket.open()
        assertNull(poll(activation, proposal))
        socket.fail()
        assertEquals(Ended, poll(activation, proposal))
        assertNull(poll(activation, proposal))
        owner.revoke(activation, proposal)
        owner.leave(activation)
        assertEquals(1, socket.cancels)
    }

    @Test
    fun terminalBeforeFirstPollSupersedesUpgradeAndRetires() = with(Fixture()) {
        val activation = owner.activate()
        val proposal = confirmed(activation)
        factory.duringStart = { it.open(); it.fail() }
        assertEquals(Started, start(activation, proposal))
        val socket = factory.sockets.single()
        assertEquals(Ended, poll(activation, proposal))
        socket.open()
        socket.fail()
        assertNull(poll(activation, proposal))
        owner.activate()
        assertEquals(1, socket.cancels)
    }

    @Test
    fun wrongPollLeavesUpgradeClaimableButExactMismatchDropsIt() = with(Fixture()) {
        val stale = owner.activate()
        val activation = owner.activate()
        val old = propose(activation)
        val proposal = confirmed(activation)
        assertEquals(Started, start(activation, proposal))
        val first = factory.sockets.single()
        first.open()
        assertNull(poll(stale, proposal, observed = null))
        assertNull(poll(activation, old, observed = null))
        assertNull(poll(activation, proposal, capture = old.capture, observed = null))
        assertEquals(0, first.cancels)
        assertEquals(Upgraded, poll(activation, proposal))
        for (observed in listOf(null, Target(recipient(), ConfigurationIdentity()), Target(other, target.configuration))) {
            val next = confirmed(activation)
            assertEquals(Started, start(activation, next))
            val socket = factory.sockets.last()
            socket.open()
            assertNull(poll(activation, next, observed = observed))
            socket.open()
            socket.fail()
            assertNull(poll(activation, next))
            assertEquals(1, socket.cancels)
        }
        assertEquals(1, first.cancels)
    }

    @Test
    fun lifecycleActionsAffectOnlyExactBindingAndLateCallbacksCannotAffectReplacement() = with(Fixture()) {
        val stale = owner.activate()
        val activation = owner.activate()
        val revoked = confirmed(activation)
        owner.revoke(stale, revoked)
        owner.revoke(activation, revoked)
        assertEquals(Rejected, start(activation, revoked))
        val first = confirmed(activation)
        assertEquals(Started, start(activation, first))
        val firstSocket = factory.sockets.single()
        firstSocket.open()
        assertNull(owner.propose(stale, target))
        owner.revoke(stale, first)
        owner.revoke(activation, revoked)
        owner.leave(stale)
        assertEquals(0, firstSocket.cancels)

        val replacement = confirmed(activation)
        assertEquals(1, firstSocket.cancels)
        assertEquals(Started, start(activation, replacement))
        val replacementSocket = factory.sockets.last()
        firstSocket.open()
        firstSocket.fail()
        owner.revoke(activation, first)
        assertNull(poll(activation, first))
        assertNull(poll(activation, replacement))
        replacementSocket.open()
        assertEquals(Upgraded, poll(activation, replacement))
        owner.revoke(activation, replacement)
        owner.revoke(activation, replacement)
        assertEquals(1, replacementSocket.cancels)

        val leaving = confirmed(activation)
        assertEquals(Started, start(activation, leaving))
        owner.leave(activation)
        assertEquals(1, factory.sockets.last().cancels)
        assertNull(owner.propose(activation, target))
        val foreground = owner.activate()
        val reactivating = confirmed(foreground)
        assertEquals(Started, start(foreground, reactivating))
        val next = owner.activate()
        assertEquals(1, factory.sockets.last().cancels)
        assertNull(owner.propose(foreground, target))
        val pending = confirmed(next)
        owner.leave(next)
        assertEquals(Rejected, start(next, pending))
        assertEquals(listOf(1, 1, 1, 1), factory.sockets.map { it.cancels })
    }

    @Test
    fun factoryAndOwnerInitiatedCancelRejectSynchronousReentry() = with(Fixture()) {
        val activation = owner.activate()
        val proposal = confirmed(activation)
        fun assertGuarded() {
            assertFailsWith<IllegalStateException> { owner.activate() }
            assertFailsWith<IllegalStateException> { owner.propose(activation, target) }
            assertFailsWith<IllegalStateException> { owner.confirm(activation, proposal, proposal.display) }
            assertFailsWith<IllegalStateException> { owner.revoke(activation, proposal) }
            assertFailsWith<IllegalStateException> { owner.leave(activation) }
            assertEquals(Rejected, start(activation, proposal))
            assertNull(poll(activation, proposal))
        }
        factory.duringStart = {
            it.open()
            assertGuarded()
            it.onCancel = { assertGuarded(); it.fail() }
        }
        assertEquals(Started, start(activation, proposal))
        assertEquals(Upgraded, poll(activation, proposal))
        owner.leave(activation)
        assertEquals(1, factory.sockets.single().cancels)
    }

    @Test
    fun cancellationDuringReplacementOrActivateDoesNotPublishNewIdentity() = with(Fixture()) {
        val activation = owner.activate()
        val cancelled = CancellationException("fixture cancellation")
        val prior = confirmed(activation)
        assertEquals(Started, start(activation, prior))
        factory.sockets.last().onCancel = { throw cancelled }
        assertSame(cancelled, assertFailsWith<CancellationException> { owner.propose(activation, target) })
        assertNull(poll(activation, prior))
        assertEquals(Rejected, start(activation, prior))
        val second = confirmed(activation)
        assertEquals(Started, start(activation, second))
        factory.sockets.last().onCancel = { throw cancelled }
        assertSame(cancelled, assertFailsWith<CancellationException> { owner.activate() })
        assertNull(poll(activation, second))
        val third = confirmed(activation) // A throwing reactivation must leave the old identity usable.
        assertEquals(Started, start(activation, third))
        factory.sockets.last().onCancel = { throw IllegalArgumentException("fixture detail") }
        owner.leave(activation)
        assertEquals(listOf(1, 1, 1), factory.sockets.map { it.cancels })
    }

    @Test
    fun revokeLeaveAndExactPollDetachBeforePropagatingOriginalCancellation() = with(Fixture()) {
        val cancelled = CancellationException("fixture cancellation")
        val stopCalls: List<(Activation, Proposal) -> Unit> = listOf(
            { a, p -> owner.revoke(a, p) },
            { a, _ -> owner.leave(a) },
            { a, p -> poll(a, p, observed = null) },
        )
        for (stop in stopCalls) {
            val activation = owner.activate()
            val proposal = confirmed(activation)
            assertEquals(Started, start(activation, proposal))
            val socket = factory.sockets.last()
            socket.open()
            socket.onCancel = { throw cancelled }
            assertSame(cancelled, assertFailsWith<CancellationException> { stop(activation, proposal) })
            assertNull(poll(activation, proposal))
            assertEquals(Rejected, start(activation, proposal))
            owner.leave(activation)
            assertEquals(1, socket.cancels)
        }
    }

    @Test
    fun workerCanSignalTransportButCannotAccessOwnerOrChangeItsState() = with(Fixture()) {
        val activation = owner.activate()
        val proposal = confirmed(activation)
        val worker = Executors.newSingleThreadExecutor()
        try {
            worker.submit {
                assertFailsWith<IllegalStateException> { owner.activate() }
                assertFailsWith<IllegalStateException> { owner.propose(activation, target) }
                assertFailsWith<IllegalStateException> { owner.confirm(activation, proposal, proposal.display) }
                assertFailsWith<IllegalStateException> { start(activation, proposal) }
                assertFailsWith<IllegalStateException> { owner.revoke(activation, proposal) }
                assertFailsWith<IllegalStateException> { owner.leave(activation) }
            }.get(5, SECONDS)
            assertEquals(Started, start(activation, proposal))
            val socket = factory.sockets.single()
            worker.submit {
                socket.open()
                assertFailsWith<IllegalStateException> { poll(activation, proposal, observed = null) }
                assertFailsWith<IllegalStateException> { owner.revoke(activation, proposal) }
            }.get(5, SECONDS)
            assertEquals(Upgraded, poll(activation, proposal))
            socket.onCancel = { assertFailsWith<IllegalStateException> { owner.leave(activation) } }
            worker.submit { socket.fail() }.get(5, SECONDS)
            assertEquals(Ended, poll(activation, proposal))
            assertEquals(1, socket.cancels)
            assertTrue(owner.propose(activation, target) != null)
        } finally {
            worker.shutdownNow()
        }
    }

    private class Fixture {
        val factory = Factory()
        val owner = RealtimeDictationWebSocketOwner(RealtimeDictationWebSocketTransport.forTesting(factory))
        val target = Target(recipient(), ConfigurationIdentity())
        val other = recipient("fixture-other")
        fun snapshot(observed: Target = target) = StartSnapshot(observed, bearer)
        fun propose(a: Activation, t: Target = target) = assertNotNull(owner.propose(a, t))
        fun confirmed(a: Activation, t: Target = target) = propose(a, t).also {
            assertTrue(owner.confirm(a, it, it.display))
        }
        fun start(a: Activation, p: Proposal, capture: CaptureIdentity? = p.capture, snapshot: StartSnapshot? = this.snapshot()) =
            owner.start(a, p, capture, snapshot)
        fun poll(a: Activation, p: Proposal, capture: CaptureIdentity? = p.capture, observed: Target? = target) =
            owner.poll(a, p, capture, observed)
    }

    private class Factory : WebSocket.Factory {
        val sockets = mutableListOf<Socket>()
        var duringStart: (Socket) -> Unit = {}
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            Socket(request, listener).also { sockets += it; duringStart(it) }
    }

    private class Socket(private val original: Request, private val listener: WebSocketListener) : WebSocket {
        var cancels = 0
        var onCancel: () -> Unit = {}
        fun open() = listener.onOpen(this, Response.Builder().request(original).protocol(Protocol.HTTP_1_1)
            .code(101).message("fixture upgrade").build())
        fun fail() = listener.onFailure(this, IllegalStateException("fixture detail"), null)
        override fun request() = original
        override fun queueSize() = 0L
        override fun send(text: String): Boolean = throw AssertionError("must not send")
        override fun send(bytes: ByteString): Boolean = throw AssertionError("must not send")
        override fun close(code: Int, reason: String?): Boolean = throw AssertionError("must not queue close")
        override fun cancel() { cancels++; onCancel() }
    }

    private companion object {
        const val bearer = "fixture-owner-token"
        fun recipient(label: String = "fixture-workspace") = checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel(label))
    }
}
