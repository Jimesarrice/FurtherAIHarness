package dev.aiharness.device

import dev.aiharness.core.engine.RealtimeDictationSocketFixture.Progress.*
import dev.aiharness.device.RealtimeDictationConnectionGate.Activation
import dev.aiharness.device.RealtimeDictationConnectionGate.CaptureIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.Proposal
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationWebSocketOwner.FixtureAction
import dev.aiharness.device.RealtimeDictationWebSocketOwner.FixtureAction.*
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartResult
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartSnapshot
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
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

class RealtimeDictationWebSocketFixtureTest {
    @Test
    fun sameSocketCarriesExactlyTheThreeFixedFramesAndDetachesBeforeCompletion() = with(Fixture()) {
        val p = open()
        val s = socket
        assertEquals(Waiting, drive(p, Finish))
        assertEquals(Waiting, drive(p, AppendSilence))
        assertTrue(s.sent.isEmpty())
        s.onSend = { frame ->
            when (frame) {
                expected[0] -> s.text(updated)
                expected[1] -> s.text(commit)
                expected[2] -> s.text(ack)
                else -> error("Unexpected local frame")
            }
            assertNull(drive(p)) // Callback cannot deliver the inline text.
            true
        }
        created(p)
        assertEquals(Waiting, drive(p, AppendSilence))
        assertEquals(ReadyForAudio, drive(p))
        assertEquals(Waiting, drive(p, AppendSilence))
        assertEquals(Waiting, drive(p, AppendSilence))
        assertEquals(Waiting, drive(p)) // Only now consume the distinct committed frame.
        assertEquals(Waiting, text(p, preview))
        assertEquals(Waiting, text(p, clear))
        assertEquals(ReadyToFinish, text(p, final))
        assertEquals(ReadyToFinish, drive(p))
        assertEquals(expected.take(2), s.sent)
        assertEquals(Waiting, drive(p, Finish))
        assertEquals(Waiting, drive(p, Finish))
        s.onCancel = { assertNull(drive(p)); s.closed() }
        assertEquals(Completed, drive(p))
        assertEquals(1, s.cancels)
        assertEquals(expected, s.sent)
        s.text(ack)
        assertNull(drive(p))
        assertSame(s, factory.sockets.single())
    }

    @Test
    fun productionHasNoCapabilityAndDisabledAdapterNeverCallsEvenFakeFactory() = with(Fixture(false)) {
        // Inspect the real adapter without ever exercising its real factory.
        assertFalse(RealtimeDictationWebSocketTransport.create().supportsFixture)
        assertNull(RealtimeDictationWebSocketTransport.forTesting(factory, supportsFixture = false)
            .startFixture(target.recipient, bearer))
        val p = confirmed()
        assertEquals(StartResult.Failed, start(p))
        assertTrue(factory.sockets.isEmpty())
        assertNull(drive(p))
        // The disabled spy still accepts the same valid request via the legacy entry.
        val legacy = confirmed()
        assertEquals(StartResult.Started, owner.start(activation, legacy, legacy.capture, snapshot))
        assertEquals(1, factory.sockets.size)
        owner.leave(activation)
    }

    @Test
    fun admissionRequiresConsentAndOriginalCaptureAndObservedGeneration() = with(Fixture()) {
        val p = assertNotNull(owner.propose(activation, target))
        assertEquals(StartResult.Rejected, start(p))
        val old = activation
        activation = owner.activate()
        val current = confirmed()
        assertEquals(StartResult.Rejected, start(p, a = old))
        assertEquals(StartResult.Rejected, start(current, capture = p.capture))
        assertEquals(StartResult.Rejected, start(current, actual = StartSnapshot(changedTarget(), bearer)))
        assertEquals(StartResult.Rejected, start(current))
        assertTrue(factory.sockets.isEmpty())
    }

    @Test
    fun staleIdentityAndForeignCallbacksCannotConsumeOrTerminateOriginal() = with(Fixture()) {
        val oldActivation = activation
        val old = open()
        val retired = socket
        activation = owner.activate()
        val p = open()
        val s = socket
        val foreign = s.foreign()
        s.open()
        s.text(created)
        foreign.text(updated)
        foreign.closed()
        retired.text(ack)
        retired.closed()
        val reads = clock.reads
        assertNull(drive(p, a = oldActivation, observed = null))
        assertNull(drive(old, observed = null))
        assertNull(drive(p, capture = old.capture, observed = null))
        assertEquals(reads, clock.reads)
        assertEquals(Waiting, drive(p))
        assertEquals(ReadyForAudio, text(p, updated))
        assertEquals(1, retired.cancels)
        assertEquals(expected.take(1), s.sent)
        assertEquals(0, s.cancels)
        assertEquals(0, foreign.cancels)
        owner.revoke(activation, p)
    }

    @Test
    fun exactMismatchRevocationStopReplacementAndLeaveNeverSendFinish() {
        for (action in 0..5) with(Fixture()) {
            val p = open()
            val s = socket
            results(p)
            s.text(ack)
            when (action) {
                0 -> assertNull(drive(p, Finish, observed = null))
                1 -> assertNull(drive(p, Finish, observed = changedTarget()))
                2 -> owner.revoke(activation, p)
                3 -> assertEquals(Failed, drive(p, Stop))
                4 -> { open(); assertEquals(2, factory.sockets.size) }
                5 -> owner.leave(activation)
            }
            assertEquals(expected.take(2), s.sent)
            assertEquals(1, s.cancels)
            s.text(ack)
            s.closed()
            assertNull(drive(p, Finish))
        }
    }

    @Test
    fun earlyStagedTextCannotAcknowledgeUpdateAppendOrFinish() {
        for (stage in 0..2) with(Fixture()) {
            val p = open()
            val s = socket
            // These early frames would fit the script; genuine inline replies are different.
            s.onSend = { s.text("""{"type":"error"}"""); true }
            when (stage) {
                0 -> {
                    s.open(); s.text(created)
                    // After taking created, but before the adapter selects Update.
                    clock.afterReads(8) { s.text(updated) }
                    assertEquals(Failed, drive(p))
                }
                1 -> {
                    s.onSend = { true }; ready(p)
                    s.onSend = { s.text("""{"type":"error"}"""); true }
                    s.text(commit)
                    assertEquals(Failed, drive(p, AppendSilence))
                }
                2 -> {
                    s.onSend = { true }; results(p)
                    s.onSend = { s.text("""{"type":"error"}"""); true }
                    s.text(ack)
                    assertEquals(Failed, drive(p, Finish))
                }
            }
            assertEquals(expected.take(stage), s.sent)
            assertEquals(1, s.cancels)
            assertNull(drive(p))
        }
    }

    @Test
    fun refusedOrThrowingEnqueueDiscardsDistinctValidInlineRepliesWithoutRetry() {
        for (stage in 0..2) for (outcome in 0..2) with(Fixture()) {
            val p = open()
            val s = socket
            when (stage) {
                0 -> { s.open(); s.text(created) }
                1 -> ready(p)
                2 -> results(p)
            }
            val cancelled = CancellationException("original fixture cancellation")
            s.onCancel = { if (outcome == 2) throw CancellationException("cleanup cancellation") }
            s.onSend = {
                s.text(listOf(updated, commit, ack)[stage])
                when (outcome) {
                    0 -> false
                    1 -> error("synthetic send failure")
                    else -> throw cancelled
                }
            }
            val action = listOf(Receive, AppendSilence, Finish)[stage]
            if (outcome == 2) assertSame(cancelled, assertFailsWith<CancellationException> { drive(p, action) })
            else assertEquals(Failed, drive(p, action))
            assertEquals(1, s.cancels)
            assertNull(drive(p, action))
            assertNull(drive(p))
            assertEquals(expected.take(stage + 1), s.sent)
        }
    }

    @Test
    fun eofOrAnAckWithoutFinalAndExplicitFinishCannotComplete() {
        for (fault in 0..4) with(Fixture()) {
            val p = open()
            val s = socket
            if (fault == 0) {
                ready(p)
                assertEquals(Waiting, drive(p, AppendSilence))
                for (frame in listOf(commit, preview, clear)) assertEquals(Waiting, text(p, frame))
                assertEquals(Waiting, drive(p, Finish))
                assertEquals(Failed, text(p, ack))
            } else {
                results(p)
                if (fault == 1) assertEquals(Failed, text(p, ack))
                else {
                    assertEquals(Waiting, drive(p, Finish))
                    when (fault) {
                        2 -> s.closed()
                        3 -> { s.text(ack); s.closed() }
                        4 -> s.text("""{"type":"session.finished","session":{"id":"other"}}""")
                    }
                    assertEquals(Failed, drive(p))
                }
            }
            assertEquals(expected.take(if (fault < 2) 2 else 3), s.sent)
            assertEquals(1, s.cancels)
            assertNull(drive(p))
        }
    }

    @Test
    fun endAfterAckIsTakenStillWinsBeforeClaimAndAfterSelectionCannotRetract() {
        with(Fixture()) {
            val p = open()
            results(p)
            assertEquals(Waiting, drive(p, Finish))
            socket.text(ack)
            // The last clock read follows protocol parsing but precedes the terminal claim.
            clock.afterReads(16) { socket.closed() }
            assertEquals(Failed, drive(p))
            assertEquals(expected, socket.sent)
            assertEquals(1, socket.cancels)
        }
        with(Fixture()) {
            val p = open()
            results(p)
            socket.onSend = { socket.text(ack); socket.closed(); true }
            assertEquals(Failed, drive(p, Finish))
            assertEquals(expected, socket.sent)
            assertEquals(1, socket.cancels)
        }
    }

    @Test
    fun openingUpgradeAndMissingAckAreBoundedAndNoExpiredFrameIsSent() {
        with(Fixture()) {
            val p = confirmed()
            factory.duringOpen = { it.open(); it.text(created); clock.now += fiveSeconds }
            assertEquals(StartResult.Failed, start(p))
            assertEquals(1, socket.cancels)
            assertTrue(socket.sent.isEmpty())
        }
        with(Fixture()) {
            val p = open()
            clock.now += fiveSeconds
            assertEquals(Failed, drive(p))
            assertTrue(socket.sent.isEmpty())
            assertEquals(1, socket.cancels)
        }
        with(Fixture()) {
            val p = open()
            results(p)
            assertEquals(Waiting, drive(p, Finish))
            assertEquals(Waiting, drive(p))
            clock.now += fiveSeconds
            assertEquals(Failed, drive(p))
            assertEquals(expected, socket.sent)
            assertEquals(1, socket.cancels)
        }
    }

    @Test
    fun offThreadCallbackStagingIsBoundedAndSendAndCancelDoNotHoldTheLock() = with(Fixture()) {
        val p = open()
        val s = socket
        val worker = Executors.newSingleThreadExecutor()
        try {
            s.onSend = {
                worker.submit {
                    assertFailsWith<IllegalStateException> { drive(p) }
                    s.text(updated)
                    s.text(commit) // Second unconsumed callback fails closed, not a growing queue.
                }.get(5, SECONDS)
                true
            }
            s.onCancel = { worker.submit { s.text(ack); s.closed() }.get(5, SECONDS) }
            s.open(); s.text(created)
            assertEquals(Failed, drive(p))
            assertEquals(expected.take(1), s.sent)
            assertEquals(1, s.cancels)
            assertNull(drive(p))
        } finally {
            worker.shutdownNow()
        }
    }

    private class Clock {
        var now = 0L
        var reads = 0
        private var hook: Pair<Int, () -> Unit>? = null
        fun afterReads(count: Int, action: () -> Unit) { hook = (reads + count) to action }
        fun read(): Long {
            reads++
            hook?.takeIf { it.first == reads }?.let { hook = null; it.second() }
            return now
        }
    }

    private class Fixture(supportsFixture: Boolean = true) {
        val clock = Clock()
        val factory = Factory()
        val owner = RealtimeDictationWebSocketOwner(RealtimeDictationWebSocketTransport.forTesting(factory, supportsFixture), clock::read)
        var activation = owner.activate()
        val target = Target(checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel("fixture-workspace")), ConfigurationIdentity())
        val snapshot = StartSnapshot(target, bearer)
        val socket get() = factory.sockets.last()
        fun changedTarget() = Target(target.recipient, ConfigurationIdentity())
        fun confirmed() = assertNotNull(owner.propose(activation, target)).also {
            assertTrue(owner.confirm(activation, it, it.display))
        }
        fun start(p: Proposal, a: Activation = activation, capture: CaptureIdentity? = p.capture, actual: StartSnapshot? = snapshot) =
            owner.startFixture(a, p, capture, actual)
        fun open() = confirmed().also { assertEquals(StartResult.Started, start(it)) }
        fun drive(p: Proposal, action: FixtureAction = Receive, a: Activation = activation,
                  capture: CaptureIdentity? = p.capture, observed: Target? = target) =
            owner.driveFixture(a, p, capture, observed, action)
        fun text(p: Proposal, frame: String) = socket.run { text(frame); drive(p) }
        fun created(p: Proposal) {
            socket.open()
            assertEquals(Waiting, text(p, created))
            assertEquals(expected.take(1), socket.sent)
        }
        fun ready(p: Proposal) {
            created(p)
            assertEquals(ReadyForAudio, text(p, updated))
        }
        fun results(p: Proposal) {
            ready(p)
            assertEquals(Waiting, drive(p, AppendSilence))
            for (frame in listOf(commit, preview, clear)) assertEquals(Waiting, text(p, frame))
            assertEquals(ReadyToFinish, text(p, final))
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
        var onSend: (String) -> Boolean = { true }
        var onCancel: () -> Unit = {}
        fun foreign() = Socket(original, listener)
        fun open() = listener.onOpen(this, Response.Builder().request(original).protocol(Protocol.HTTP_1_1)
            .code(101).message("fixture upgrade").build())
        fun text(frame: String) = listener.onMessage(this, frame)
        fun closed() = listener.onClosed(this, 1000, "fixture")
        override fun request() = original
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { sent.add(text); return onSend(text) }
        override fun send(bytes: ByteString): Boolean = throw AssertionError("Must not send binary")
        override fun close(code: Int, reason: String?): Boolean = throw AssertionError("Must not enqueue close")
        override fun cancel() { cancels++; onCancel() }
    }

    private companion object {
        const val fiveSeconds = 5_000_000_000L
        const val bearer = "synthetic-not-a-credential"
        const val created = """{"type":"session.created","session":{"id":"diagnostic"}}"""
        const val updated = """{"type":"session.updated","session":{"id":"diagnostic"}}"""
        const val commit = """{"type":"input_audio_buffer.committed","item_id":"diagnostic-item","previous_item_id":null}"""
        const val preview = """{"type":"conversation.item.input_audio_transcription.text","item_id":"diagnostic-item","content_index":0,"text":"syn","stash":"thetic"}"""
        const val clear = """{"type":"conversation.item.input_audio_transcription.text","item_id":"diagnostic-item","content_index":0,"text":"","stash":""}"""
        const val final = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"diagnostic-item","content_index":0,"transcript":"fixture final"}"""
        const val ack = """{"type":"session.finished"}"""
        val expected = listOf(
            """{"event_id":"fixture_update","type":"session.update","session":{"modalities":["text"],"input_audio_format":"pcm","sample_rate":16000,"turn_detection":{"type":"server_vad"}}}""",
            """{"event_id":"diagnostic-append","type":"input_audio_buffer.append","audio":"AAA="}""",
            """{"event_id":"fixture_finish","type":"session.finish"}""",
        )
    }
}
