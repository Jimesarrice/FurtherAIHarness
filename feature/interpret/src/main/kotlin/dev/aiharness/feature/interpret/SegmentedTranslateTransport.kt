package dev.aiharness.feature.interpret

import dev.aiharness.core.engine.OnlineAudioService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Explicit alternate transport for complete utterances, not an automatic fallback. The host must
 * pin and disclose ALL recipients before creating the CloudRoute; don't pass a service that resolves
 * its provider again per request. The microphone supplies one encoded WAV per Silero segment.
 */
class SegmentedTranslateTransport(
    private val asr: OnlineAudioService,
    private val translate: Translator,
    private val pair: InterpretationPair,
) : LiveTranslateTransport {
    override fun open(isCurrent: () -> Boolean): LiveTranslateTransport.Connection = object : LiveTranslateTransport.Connection {
        private val closed = AtomicBoolean()
        private val occupied = AtomicBoolean()
        private val utterance = Channel<ByteArray>(1, onUndeliveredElement = { it.fill(0) })
        private fun allowed() = !closed.get() && isCurrent()

        override fun trySend(audio: ByteArray): Boolean {
            if (!allowed() || audio.size !in 45..960_044 || !occupied.compareAndSet(false, true)) return false
            val copy = audio.copyOf()
            if (utterance.trySend(copy).isSuccess) return true
            copy.fill(0)
            occupied.set(false)
            return false
        }

        override fun abort() { closed.set(true); utterance.cancel() }

        override val events = flow {
            val history = ArrayDeque<Subtitle>()
            var index = 0
            if (!allowed()) return@flow
            emit(CloudEvent.Ready)
            try {
                for (bytes in utterance) {
                    try {
                        currentCoroutineContext().ensureActive()
                        if (!allowed()) break
                        val original = asr.transcribe(bytes, "utterance.wav", "audio/wav").trim()
                        bytes.fill(0)
                        if (!allowed()) break
                        if (original.isEmpty()) continue
                        val direction = pair.direction(original)
                        emit(CloudEvent.Caption(index, original, null, false, direction = direction))
                        if (!allowed()) break
                        val translation = translate.translate(TranslationRequest(original, direction, history.toList()))?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        if (!allowed()) break
                        emit(CloudEvent.Caption(index, original, translation, true, translationFailed = translation == null, direction = direction))
                        history.addLast(Subtitle(index, original, translation, true, 0, InterpretRoute.CLOUD, direction))
                        if (history.size > 3) history.removeFirst()
                        index++
                    } finally {
                        bytes.fill(0)
                        occupied.set(false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (allowed()) emit(CloudEvent.Disconnected)
            } finally { abort() }
        }
    }
}
