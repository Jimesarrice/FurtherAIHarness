package dev.aiharness.core.engine

/** Serialized adapter for a single live connection; fixture defaults remain unchanged. */
class RealtimeDictationLiveProtocol {
    private val connection = RealtimeDictationConnection(RealtimeDictationCoordinator(RealtimeDictationProtocol(
        gate = RealtimeDictationResultGate(512, 16_384, 65_536, SpeechInputRoute.CLOUD_REALTIME),
        maxFrames = 24_576,
        maxItems = 512,
    )))
    private val handle = connection.begin()
    private val id = checkNotNull(connection.snapshot.id)
    private var nextAudio = 0

    val ready: Boolean get() = connection.admitsFixtureAudio(handle)

    data class Received(val update: String?, val event: SpeechInputEvent?)

    fun receive(text: String): Received {
        val before = connection.snapshot
        val update = connection.onFrame(handle, text)?.let {
            RealtimeDictationControlFrameEncoder.encode(it, "dictation_update")
        }
        return Received(update, RealtimeDictationEventProjection.project(id, before, connection.snapshot))
    }

    fun audio(pcm16le: ByteArray): String? =
        connection.encodeFixtureAudio(handle, pcm16le, "dictation_audio_${nextAudio++}")

    fun cancel() = connection.cancel(handle)
}
