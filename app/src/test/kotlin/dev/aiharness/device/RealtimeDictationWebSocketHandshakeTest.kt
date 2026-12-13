package dev.aiharness.device

import dev.aiharness.core.engine.RealtimeDictationHandshake
import dev.aiharness.device.RealtimeDictationConnectionGate.Activation
import dev.aiharness.device.RealtimeDictationConnectionGate.CaptureIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.Proposal
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationWebSocketOwner.HandshakeResult.Failed
import dev.aiharness.device.RealtimeDictationWebSocketOwner.HandshakeResult.ProtocolReady
import dev.aiharness.device.RealtimeDictationWebSocketOwner.HandshakeResult.Waiting
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartResult
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartSnapshot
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

class RealtimeDictationWebSocketHandshakeTest {
    @Test
    fun delayedHandshakeRequiresAdmissionAndClosesAfterOneReady() = with(Fixture()) {
        val proposal = assertNotNull(owner.propose(activation, target))
        assertEquals(StartResult.Rejected, start(proposal))
        assertFalse(owner.confirm(activation, proposal, proposal.display.copy(model = "fixture-other")))
        assertTrue(owner.confirm(activation, proposal, proposal.display))
        assertEquals(StartResult.Rejected, start(proposal, capture = null))
        assertTrue(factory.sockets.isEmpty())
        assertEquals(StartResult.Started, start(proposal))
        val socket = socket()
        assertEquals(Waiting, drive(proposal))
        socket.open()
        assertNull(owner.poll(activation, proposal, proposal.capture, target))
        assertEquals(Waiting, drive(proposal))
        assertTrue(socket.sent.isEmpty())
        socket.text(created)
        assertEquals(Waiting, drive(proposal))
        assertEquals(listOf(expectedUpdate), socket.sent)
        assertEquals(Waiting, drive(proposal))
        socket.text(updated)
        socket.onCancel = { socket.fail(); socket.text(updated) }
        assertEquals(ProtocolReady, drive(proposal))
        assertNull(drive(proposal))
        assertEquals(StartResult.Rejected, start(proposal))
        assertEquals(StartResult.Rejected, owner.start(activation, proposal, proposal.capture, snapshot))
        assertEquals(1, socket.cancels)
        assertEquals(listOf(expectedUpdate), socket.sent)
        assertEquals(1, factory.sockets.size)
    }

    @Test
    fun uniqueEarlyCreatedAndInlineAckStillRequireSeparateOwnerDrives() = with(Fixture()) {
        factory.duringOpen = { socket ->
            socket.open()
            socket.text(created)
        }
        val proposal = open()
        val socket = socket()
        assertTrue(socket.sent.isEmpty())
        socket.onSend = {
            socket.text(updated)
            assertNull(drive(proposal))
            assertEquals(StartResult.Rejected, start(proposal))
            assertFailsWith<IllegalStateException> { owner.leave(activation) }
            true
        }
        assertEquals(Waiting, drive(proposal))
        assertEquals(ProtocolReady, drive(proposal))
        assertEquals(listOf(expectedUpdate), socket.sent)
        assertEquals(1, socket.cancels)
    }

    @Test
    fun foreignEarlySourceOrAmbiguousCallbacksRejectTheReturnedSocketOnly() {
        for (includeActual in listOf(false, true)) with(Fixture()) {
            lateinit var foreign: Socket
            factory.duringOpen = { returned ->
                foreign = returned.foreign()
                if (includeActual) { returned.open(); returned.text(created) }
                foreign.open()
                foreign.text(created)
            }
            val proposal = open()
            assertEquals(Failed, drive(proposal))
            assertEquals(0, foreign.cancels)
            assertTrue(foreign.sent.isEmpty())
            assertEquals(1, socket().cancels)
            assertTrue(socket().sent.isEmpty())
        }
    }

    @Test
    fun wrongLateSourceCannotStageATextPublishUpgradeOrTerminate() = with(Fixture()) {
        val proposal = open()
        val socket = socket()
        val foreign = socket.foreign()
        foreign.open()
        foreign.text(created)
        foreign.binary()
        assertEquals(Waiting, drive(proposal))
        socket.open()
        socket.text(created)
        foreign.text(created)
        foreign.fail()
        assertEquals(Waiting, drive(proposal))
        foreign.text(updated)
        assertEquals(Waiting, drive(proposal))
        socket.text(updated)
        assertEquals(ProtocolReady, drive(proposal))
        assertEquals(0, foreign.cancels)
        assertEquals(listOf(expectedUpdate), socket.sent)
    }

    @Test
    fun invalidCallbackOrderBinaryOversizeAndOverflowFailClosed() {
        val cases: List<(Socket) -> Unit> = listOf(
            { it.text(created); it.open() },
            { it.open(); it.text(created); it.binary() },
            { it.open(); it.text(created + " ".repeat(RealtimeDictationHandshake.MAX_TEXT_UNITS - created.length + 1)) },
            { it.open(); it.text(created); it.text(updated) },
        )
        for (stimulus in cases) for (early in listOf(true, false)) with(Fixture()) {
            if (early) factory.duringOpen = stimulus
            val proposal = open()
            val socket = socket()
            if (!early) stimulus(socket)
            socket.text(updated)
            assertEquals(Failed, drive(proposal))
            assertNull(drive(proposal))
            assertEquals(1, socket.cancels)
            assertTrue(socket.sent.isEmpty())
        }
    }

    @Test
    fun stagingAcceptsExactlyTheParserUtf16Limit() = with(Fixture()) {
        val proposal = open()
        socket().open()
        val supplementary = "😀".repeat(4096)
        val padded = created.dropLast(1) + ",\"extra\":\"$supplementary\"}"
        socket().text(padded.padEnd(RealtimeDictationHandshake.MAX_TEXT_UNITS, ' '))
        assertEquals(Waiting, drive(proposal))
        socket().text(updated)
        assertEquals(ProtocolReady, drive(proposal))
        assertEquals(listOf(expectedUpdate), socket().sent)
    }

    @Test
    fun unsolicitedSameSessionAckCannotBecomeTheAcknowledgement() {
        for (beforeCreated in listOf(true, false)) with(Fixture()) {
            val proposal = open()
            val socket = socket()
            socket.open()
            if (beforeCreated) socket.text(updated) else {
                socket.text(created)
                // Second read occurs after taking/processing created, but before enqueue selection.
                clock.afterReads(2) { socket.text(updated) }
            }
            assertEquals(Failed, drive(proposal))
            assertNull(drive(proposal))
            assertTrue(socket.sent.isEmpty())
            assertEquals(1, socket.cancels)
        }
    }

    @Test
    fun differentSessionCannotBecomeReadyEvenAfterSuccessfulEnqueue() = with(Fixture()) {
        val proposal = open()
        sendCreated(proposal)
        socket().text(updated.replace("fixture-a", "fixture-b"))
        assertEquals(Failed, drive(proposal))
        socket().text(updated)
        assertNull(drive(proposal))
        assertEquals(listOf(expectedUpdate), socket().sent)
        assertEquals(1, socket().cancels)
    }

    @Test
    fun refusedThrowingAndCancelledSendDiscardInlineAckWithoutRetry() {
        val original = CancellationException("fixture send cancellation")
        val problems = listOf(null, IllegalStateException("private fixture"), original)
        for (problem in problems) with(Fixture()) {
            val proposal = open()
            val socket = socket()
            socket.open()
            socket.text(created)
            socket.onSend = {
                socket.text(updated)
                if (problem != null) throw problem
                false
            }
            if (problem === original) {
                socket.onCancel = { throw CancellationException("different fixture cancellation") }
                assertSame(original, assertFailsWith<CancellationException> { drive(proposal) })
            } else assertEquals(Failed, drive(proposal))
            assertNull(drive(proposal))
            assertEquals(StartResult.Rejected, start(proposal))
            assertEquals(listOf(expectedUpdate), socket.sent)
            assertEquals(1, socket.cancels)
        }
    }

    @Test
    fun terminalBeforeSendSelectionPreventsSendAndWinsOverPendingAck() {
        for (stage in 0..3) with(Fixture()) {
            val proposal = open()
            val socket = socket()
            when (stage) {
                0 -> { socket.open(); socket.text(created); socket.fail() }
                1 -> {
                    socket.open()
                    socket.text(created)
                    clock.afterReads(2) { socket.fail() }
                }
                2 -> { sendCreated(proposal); socket.text(updated); socket.closing() }
                3 -> {
                    sendCreated(proposal)
                    socket.text(updated)
                    // Second read now occurs after parsing updated but before readiness claim.
                    clock.afterReads(2) { socket.closed() }
                }
            }
            assertEquals(Failed, drive(proposal))
            assertNull(drive(proposal))
            assertEquals(if (stage < 2) emptyList() else listOf(expectedUpdate), socket.sent)
            assertEquals(1, socket.cancels)
        }
    }

    @Test
    fun callbacksCanRunOffThreadDuringSendAndCancelWithoutLockOrOwnerAccess() = with(Fixture()) {
        val proposal = open()
        val socket = socket()
        val worker = Executors.newSingleThreadExecutor()
        var sendCallbackReturned = false
        var cancelCallbackReturned = false
        try {
            worker.submit {
                socket.open()
                socket.text(created)
                assertFailsWith<IllegalStateException> { drive(proposal) }
            }.get(5, SECONDS)
            socket.onSend = {
                worker.submit { socket.text(updated); socket.fail() }.get(5, SECONDS)
                sendCallbackReturned = true
                true // Accepted locally, but the terminal callback won; no send retraction.
            }
            socket.onCancel = {
                assertNull(drive(proposal))
                assertFailsWith<IllegalStateException> { owner.revoke(activation, proposal) }
                worker.submit { socket.text(updated); socket.fail() }.get(5, SECONDS)
                cancelCallbackReturned = true
            }
            assertEquals(Failed, drive(proposal))
            assertTrue(sendCallbackReturned)
            assertTrue(cancelCallbackReturned)
            assertNull(drive(proposal))
            assertEquals(listOf(expectedUpdate), socket.sent)
            assertEquals(1, socket.cancels)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun singleDeadlineIncludesOpeningUpgradeAndAckWait() {
        with(Fixture()) {
            val proposal = confirmed()
            factory.duringOpen = { it.open(); it.text(created); clock.now += timeout }
            assertEquals(StartResult.Failed, start(proposal))
            assertNull(drive(proposal))
            assertEquals(1, socket().cancels)
            assertTrue(socket().sent.isEmpty())
        }
        for (upgraded in listOf(false, true)) with(Fixture()) {
            clock.now = Long.MAX_VALUE - 5
            val proposal = open()
            if (upgraded) {
                clock.now += timeout - 1
                sendCreated(proposal)
                socket().text(updated)
                clock.now++
            } else clock.now += timeout
            assertEquals(Failed, drive(proposal))
            assertNull(drive(proposal))
            assertEquals(if (upgraded) listOf(expectedUpdate) else emptyList(), socket().sent)
            assertEquals(1, socket().cancels)
        }
    }

    @Test
    fun deadlineIsRecheckedBeforeEnqueueAfterEnqueueAndBeforeReadyClaim() {
        for (stage in 0..2) with(Fixture()) {
            val proposal = open()
            val socket = socket()
            if (stage == 2) {
                sendCreated(proposal)
                socket.text(updated)
            } else {
                socket.open()
                socket.text(created)
            }
            if (stage == 1) socket.onSend = { socket.text(updated); clock.now += timeout; true }
            else clock.afterReads(2) { clock.now += timeout }
            assertEquals(Failed, drive(proposal))
            assertNull(drive(proposal))
            assertEquals(if (stage == 0) emptyList() else listOf(expectedUpdate), socket.sent)
            assertEquals(1, socket.cancels)
        }
    }

    @Test
    fun staleDriveDoesNotReadClockAndExactMissingOrChangedTargetRetires() = with(Fixture()) {
        val staleActivation = activation
        activation = owner.activate()
        val differentRecipient = Target(recipient("fixture-other"), target.configuration)
        for (actual in listOf(null, differentRecipient, Target(recipient(), ConfigurationIdentity()))) {
            val stale = confirmed()
            val proposal = open()
            sendCreated(proposal)
            val socket = socket()
            socket.text(updated)
            val reads = clock.reads
            assertNull(drive(proposal, a = staleActivation, observed = null))
            assertNull(drive(stale, observed = null))
            assertNull(drive(proposal, capture = stale.capture, observed = null))
            assertEquals(reads, clock.reads)
            assertEquals(0, socket.cancels)
            assertNull(drive(proposal, observed = actual))
            assertNull(drive(proposal))
            assertEquals(StartResult.Rejected, start(proposal))
            assertEquals(1, socket.cancels)
        }
    }

    @Test
    fun replacementRevocationAndLeavingDiscardPendingText() = with(Fixture()) {
        val old = open()
        sendCreated(old)
        val oldSocket = socket()
        oldSocket.text(updated)
        val replacement = open()
        assertEquals(1, oldSocket.cancels)
        oldSocket.fail()
        oldSocket.text(updated)
        assertNull(drive(old))
        assertEquals(Waiting, drive(replacement))
        sendCreated(replacement)
        val secondSocket = socket()
        secondSocket.text(updated)
        owner.revoke(activation, replacement)
        assertNull(drive(replacement))
        assertEquals(1, secondSocket.cancels)
        val leaving = open()
        val thirdSocket = socket()
        thirdSocket.open()
        thirdSocket.text(created)
        owner.leave(activation)
        assertNull(drive(leaving))
        assertTrue(thirdSocket.sent.isEmpty())
        assertEquals(1, thirdSocket.cancels)
    }

    @Test
    fun synchronousFactoryOrReadyCleanupCancellationPreservesIdentity() = with(Fixture()) {
        val original = CancellationException("fixture cancellation")
        val first = confirmed()
        factory.duringOpen = { it.open(); it.text(created); throw original }
        assertSame(original, assertFailsWith<CancellationException> { start(first) })
        val unreturned = socket()
        assertEquals(0, unreturned.cancels)
        assertNull(drive(first))
        assertEquals(StartResult.Rejected, start(first))
        factory.duringOpen = {}
        val second = open()
        sendCreated(second)
        val returned = socket()
        returned.text(updated)
        returned.onCancel = { throw original }
        assertSame(original, assertFailsWith<CancellationException> { drive(second) })
        assertNull(drive(second))
        assertEquals(1, returned.cancels)
        assertEquals(listOf(expectedUpdate), returned.sent)
    }

    private class Clock {
        var now = 0L
        var reads = 0
            private set
        private var hook: Pair<Int, () -> Unit>? = null

        fun afterReads(count: Int, action: () -> Unit) { hook = (reads + count) to action }

        fun read(): Long {
            reads++
            hook?.takeIf { it.first == reads }?.let { hook = null; it.second() }
            return now
        }
    }

    private class Fixture {
        val clock = Clock()
        val factory = Factory()
        val owner = RealtimeDictationWebSocketOwner(RealtimeDictationWebSocketTransport.forTesting(factory), clock::read)
        var activation = owner.activate()
        val target = Target(recipient(), ConfigurationIdentity())
        val snapshot = StartSnapshot(target, "synthetic-not-a-credential")
        fun confirmed() = assertNotNull(owner.propose(activation, target)).also {
            assertTrue(owner.confirm(activation, it, it.display))
        }
        fun start(p: Proposal, capture: CaptureIdentity? = p.capture) = owner.startHandshake(activation, p, capture, snapshot)
        fun drive(p: Proposal, a: Activation = activation, capture: CaptureIdentity? = p.capture, observed: Target? = target) =
            owner.driveHandshake(a, p, capture, observed)
        fun open() = confirmed().also { assertEquals(StartResult.Started, start(it)) }
        fun socket() = factory.sockets.last()
        fun sendCreated(p: Proposal) {
            socket().open()
            socket().text(created)
            assertEquals(Waiting, drive(p))
            assertEquals(listOf(expectedUpdate), socket().sent)
        }
    }

    private class Factory : WebSocket.Factory {
        val sockets = mutableListOf<Socket>()
        var duringOpen: (Socket) -> Unit = {}
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            Socket(request, listener).also { sockets.add(it); duringOpen(it) }
    }

    private class Socket(private val original: Request, private val listener: WebSocketListener) : WebSocket {
        val sent = mutableListOf<String>()
        var cancels = 0
        var onSend: () -> Boolean = { true }
        var onCancel: () -> Unit = {}
        fun foreign() = Socket(original, listener)
        fun open() = listener.onOpen(this, Response.Builder().request(original).protocol(Protocol.HTTP_1_1)
            .code(101).message("fixture upgrade").build())
        fun text(text: String) = listener.onMessage(this, text)
        fun binary() = listener.onMessage(this, ByteString.EMPTY)
        fun fail() = listener.onFailure(this, IllegalStateException("private fixture"), null)
        fun closing() = listener.onClosing(this, 1000, "fixture")
        fun closed() = listener.onClosed(this, 1000, "fixture")
        override fun request() = original
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { sent.add(text); return onSend() }
        override fun send(bytes: ByteString): Boolean = throw AssertionError("Must not send binary")
        override fun close(code: Int, reason: String?): Boolean = throw AssertionError("Must not enqueue close")
        override fun cancel() { cancels++; onCancel() }
    }

    private companion object {
        const val timeout = 10_000_000_000L
        const val created = """{"type":"session.created","session":{"id":"fixture-a"}}"""
        const val updated = """{"type":"session.updated","session":{"id":"fixture-a"}}"""
        const val expectedUpdate = """{"event_id":"dictation_handshake","type":"session.update","session":{"modalities":["text"],"input_audio_format":"pcm","sample_rate":16000,"turn_detection":{"type":"server_vad"}}}"""
        fun recipient(label: String = "fixture-workspace") = checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel(label))
    }
}
