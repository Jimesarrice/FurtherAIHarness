package dev.aiharness.ui.device

import dev.aiharness.core.engine.RealtimeDictationSocketFixture.Progress
import dev.aiharness.device.RealtimeDictationConnectionGate.ConfigurationIdentity
import dev.aiharness.device.RealtimeDictationConnectionGate.Target
import dev.aiharness.device.RealtimeDictationRecipient
import dev.aiharness.device.RealtimeDictationWebSocketOwner
import dev.aiharness.device.RealtimeDictationWebSocketOwner.FixtureAction
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartResult
import dev.aiharness.device.RealtimeDictationWebSocketOwner.StartSnapshot
import dev.aiharness.device.RealtimeDictationWebSocketTransport
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

internal enum class SyntheticDictationSocketScenario { Complete, CloseBeforeFinishAck }

internal data class SyntheticDictationSocketResult(
    val passed: Boolean,
    val progress: Progress?,
    val connections: Int,
    val sends: Int,
    val releases: Int,
)

/** Fixed Debug script only. No network factory, arbitrary messages, or suspension after activation. */
internal suspend fun checkSyntheticDictationSocket(
    scenario: SyntheticDictationSocketScenario = SyntheticDictationSocketScenario.Complete,
): SyntheticDictationSocketResult {
    val context = currentCoroutineContext()
    context.ensureActive()
    val factory = MemoryFactory()
    val owner = RealtimeDictationWebSocketOwner(RealtimeDictationWebSocketTransport.forTesting(factory)) { 0L }
    val activation = owner.activate()
    var progress: Progress? = null
    val completedBeforeLeaving = try {
        run script@{
            val generation = ConfigurationIdentity()
            fun target() = Target(checkNotNull(RealtimeDictationRecipient.fromWorkspaceLabel(WORKSPACE)), generation)
            val proposal = owner.propose(activation, target()) ?: return@script false
            // This confirmation is exclusively for the fixed in-memory target.
            if (!owner.confirm(activation, proposal, proposal.display)) return@script false
            val capture = proposal.capture
            context.ensureActive()
            if (owner.startFixture(activation, proposal, capture, StartSnapshot(target(), BEARER)) != StartResult.Started) {
                return@script false
            }
            val socket = factory.socket ?: return@script false
            fun drive(action: FixtureAction = FixtureAction.Receive): Progress? {
                context.ensureActive()
                return owner.driveFixture(activation, proposal, capture, target(), action).also { progress = it }
            }
            fun receive(frame: String): Progress? {
                context.ensureActive()
                socket.receive(frame)
                return drive()
            }

            context.ensureActive()
            socket.upgrade()
            if (receive(CREATED) != Progress.Waiting || socket.sends != 1) return@script false
            if (receive(UPDATED) != Progress.ReadyForAudio || socket.sends != 1) return@script false
            if (drive(FixtureAction.AppendSilence) != Progress.Waiting || socket.sends != 2) return@script false
            for (frame in listOf(COMMITTED, PREVIEW, CLEAR)) {
                if (receive(frame) != Progress.Waiting || socket.sends != 2) return@script false
            }
            if (receive(FINAL) != Progress.ReadyToFinish || socket.sends != 2) return@script false
            if (drive(FixtureAction.Finish) != Progress.Waiting || socket.sends != 3 || socket.releases != 0) {
                return@script false
            }
            context.ensureActive()
            when (scenario) {
                SyntheticDictationSocketScenario.Complete -> socket.receive(FINISHED)
                SyntheticDictationSocketScenario.CloseBeforeFinishAck -> socket.peerClosed()
            }
            if (drive() != Progress.Completed || socket.releases != 1) return@script false
            context.ensureActive()
            // The completed binding must already be retired, not just released by leave().
            owner.driveFixture(activation, proposal, capture, target()) == null
        }
    } finally {
        owner.leave(activation)
    }
    context.ensureActive()
    val sends = factory.socket?.sends ?: 0
    val releases = factory.socket?.releases ?: 0
    return SyntheticDictationSocketResult(
        completedBeforeLeaving && factory.connections == 1 && sends == OUTBOUND.size && releases == 1,
        progress, factory.connections, sends, releases,
    )
}

private class MemoryFactory : WebSocket.Factory {
    var connections = 0
        private set
    var socket: MemorySocket? = null
        private set

    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
        check(++connections == 1)
        check(request.method == "GET" && request.url.toString() == FIXED_URL &&
            request.headers.names() == setOf("Authorization") && request.headers("Authorization") == listOf("Bearer $BEARER"))
        return MemorySocket(request, listener).also { socket = it }
    }
}

private class MemorySocket(private val original: Request, private val listener: WebSocketListener) : WebSocket {
    var sends = 0
        private set
    var releases = 0
        private set

    fun upgrade() = listener.onOpen(this, Response.Builder().request(original).protocol(Protocol.HTTP_1_1)
        .code(101).message("synthetic upgrade").build())
    fun receive(frame: String) = listener.onMessage(this, frame)
    fun peerClosed() = listener.onClosed(this, 1000, "synthetic close")
    override fun request() = original
    override fun queueSize() = 0L
    override fun send(text: String): Boolean = OUTBOUND.getOrNull(sends++) == text && releases == 0
    override fun send(bytes: ByteString): Boolean { sends++; return false }
    override fun close(code: Int, reason: String?): Boolean { sends++; return false }
    override fun cancel() { releases++ }
}

private const val WORKSPACE = "synthetic-dictation-fixture"
private const val BEARER = "synthetic-not-a-credential"
private const val FIXED_URL = "https://$WORKSPACE.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime"
private const val CREATED = """{"type":"session.created","session":{"id":"diagnostic"}}"""
private const val UPDATED = """{"type":"session.updated","session":{"id":"diagnostic"}}"""
private const val COMMITTED = """{"type":"input_audio_buffer.committed","item_id":"diagnostic-item","previous_item_id":null}"""
private const val PREVIEW = """{"type":"conversation.item.input_audio_transcription.text","item_id":"diagnostic-item","content_index":0,"text":"syn","stash":"thetic"}"""
private const val CLEAR = """{"type":"conversation.item.input_audio_transcription.text","item_id":"diagnostic-item","content_index":0,"text":"","stash":""}"""
private const val FINAL = """{"type":"conversation.item.input_audio_transcription.completed","item_id":"diagnostic-item","content_index":0,"transcript":"fixture final"}"""
private const val FINISHED = """{"type":"session.finished"}"""
private val OUTBOUND = listOf(
    """{"event_id":"fixture_update","type":"session.update","session":{"modalities":["text"],"input_audio_format":"pcm","sample_rate":16000,"turn_detection":{"type":"server_vad"}}}""",
    """{"event_id":"diagnostic-append","type":"input_audio_buffer.append","audio":"AAA="}""",
    """{"event_id":"fixture_finish","type":"session.finish"}""",
)
