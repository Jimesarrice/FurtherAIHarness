package dev.aiharness.device.speech

import dev.aiharness.core.data.settings.RealtimeDictationLimits
import dev.aiharness.core.data.settings.RealtimeDictationSettings
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.engine.RealtimeDictationLiveProtocol
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.device.LiveDictationSocket
import dev.aiharness.device.RealtimeDictationRecipient
import dev.aiharness.feature.chat.ChatRealtimeDictationSource
import dev.aiharness.feature.chat.ChatRealtimeDictationSource.Preparation
import dev.aiharness.feature.chat.ChatRealtimeDictationSource.Update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/** Main-confined owner: revocation and PCM sends are serialized, including lifecycle callbacks. */
internal class ForegroundRealtimeDictation(
    private val settings: SettingsStore,
    private val key: suspend (String) -> String?,
    private val pcm: Qwen3AsrPcmPlatform,
    private val withMic: suspend (suspend () -> Unit) -> Boolean,
    private val connect: (RealtimeDictationRecipient, String) -> LiveDictationSocket?,
    private val nowMs: () -> Long,
    private val interrupted: () -> Boolean,
    private val limits: RealtimeDictationLimits = RealtimeDictationLimits(),
) : ChatRealtimeDictationSource {
    private var active: Capture? = null
    private var observed: RealtimeDictationSettings? = null

    fun settingsChanged(value: RealtimeDictationSettings) {
        observed = value
        active?.let { if (it.hasChanged(value)) it.revoke("realtime_recipient_changed") }
    }

    override fun begin(isCurrent: () -> Boolean): ChatRealtimeDictationSource.Attempt {
        active?.revoke()
        return Capture(isCurrent).also { active = it }
    }

    private inner class Capture(private val isCurrent: () -> Boolean) : ChatRealtimeDictationSource.Attempt {
        private var revoked = false
        private var revocationReason = "realtime_recipient_changed"
        private var consumed = false
        private var confirmed = false
        private var config: RealtimeDictationSettings? = null
        private var consent: Preparation.Consent? = null
        private var socket: LiveDictationSocket? = null
        private var recorder: Qwen3AsrPcmPlatform.Recorder? = null
        private var started: Long? = null
        private var ended: Long? = null

        fun hasChanged(value: RealtimeDictationSettings) = config?.sameRecipient(value) == false
        private fun valid() = !revoked && active === this && isCurrent() && observed?.let(::hasChanged) != true

        override suspend fun prepare(): Preparation {
            val value = settings.readRealtimeDictation()
            if (!value.billingAccepted) return Preparation.Unavailable("realtime_billing_required")
            if (value.usedMs >= limits.totalMs) return Preparation.Unavailable("realtime_total_limit")
            val ref = value.keyRef ?: return Preparation.Unavailable("realtime_key_missing")
            val target = RealtimeDictationRecipient.fromWorkspaceLabel(value.workspace)
                ?: return Preparation.Unavailable("realtime_workspace_missing")
            if (key(ref).isNullOrBlank()) return Preparation.Unavailable("realtime_key_missing")
            config = value
            if (!valid()) return Preparation.Unavailable("realtime_recipient_changed")
            return Preparation.Consent(target.origin, target.model).also { consent = it }
        }

        override fun confirm(consent: Preparation.Consent): Flow<Update>? {
            if (this.consent !== consent || confirmed || !valid()) return null
            confirmed = true
            return flow {
                if (consumed) return@flow
                consumed = true
                val code = try {
                    runConfirmed()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: SecurityException) {
                    "record_audio_permission_denied"
                } catch (_: Exception) {
                    "realtime_capture_failed"
                } finally {
                    revoke()
                }
                emit(Update.Speech(SpeechInputEvent.Failed(code)))
            }
        }

        override fun revoke() = revoke(revocationReason)

        fun revoke(reason: String) {
            if (revoked) return
            revocationReason = reason
            revoked = true
            consent = null
            config = null
            if (active === this) active = null
            closeIo()
        }

        private fun closeIo() {
            ended = ended ?: nowMs()
            val link = socket.also { socket = null }
            val mic = recorder.also { recorder = null }
            try { link?.cancel() } finally {
                try { mic?.close() } catch (_: Exception) { }
            }
        }

        private fun blocked(): String? = when {
            !valid() -> revocationReason
            !pcm.hasRecordAudioPermission() -> "record_audio_permission_denied"
            interrupted() -> "realtime_interrupted"
            else -> null
        }

        private suspend fun FlowCollector<Update>.runConfirmed(): String {
            blocked()?.let { return it }
            val expected = config ?: return revocationReason
            val target = RealtimeDictationRecipient.fromWorkspaceLabel(expected.workspace) ?: return revocationReason
            val bearer = expected.keyRef?.let { key(it) }?.takeIf { it.isNotBlank() } ?: return "realtime_key_missing"
            // Protect against cancellation arriving after DataStore committed but before it returned the lease.
            val reservation = withContext(NonCancellable) { settings.reserveRealtime(expected, limits) }
                ?: return if (settings.readRealtimeDictation().usedMs >= limits.totalMs) "realtime_total_limit" else revocationReason
            try {
                currentCoroutineContext().ensureActive()
                if (!expected.sameRecipient(settings.readRealtimeDictation())) return revocationReason
                var outcome = "microphone_busy"
                withMic {
                    outcome = blocked() ?: live(target, bearer, reservation.ms)
                }
                return outcome
            } finally {
                closeIo()
                val elapsed = started?.let { start -> (checkNotNull(ended) - start).coerceAtLeast(0) } ?: 0
                withContext(NonCancellable) { settings.settleRealtime(reservation, elapsed) }
            }
        }

        private suspend fun FlowCollector<Update>.live(target: RealtimeDictationRecipient, bearer: String, budget: Long): String {
            val start = nowMs().also { started = it }
            val link = connect(target, bearer)?.also { socket = it } ?: return "realtime_network_error"
            val protocol = RealtimeDictationLiveProtocol()
            val samples = ShortArray(320)
            val bytes = ByteArray(samples.size * 2)
            var lastShown = -1L
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    blocked()?.let { return it }
                    val elapsed = (nowMs() - start).coerceIn(0, budget)
                    if (lastShown < 0 || elapsed - lastShown >= 250 || elapsed == budget) {
                        emit(Update.Elapsed(elapsed))
                        lastShown = elapsed
                    }
                    if (elapsed == budget) return "realtime_time_limit"
                    for (index in 0 until 32) {
                        val text = link.takeText() ?: break
                        val (update, event) = protocol.receive(text)
                        if (update != null && !link.sendUpdate(update)) return "realtime_network_error"
                        if (event is SpeechInputEvent.Failed || event == SpeechInputEvent.Completed) return "realtime_service_error"
                        if (event != null) emit(Update.Speech(event))
                    }
                    when (link.failure) {
                        LiveDictationSocket.Failure.CONNECTION -> return "realtime_network_error"
                        LiveDictationSocket.Failure.SERVICE -> return "realtime_service_error"
                        null -> if (!protocol.ready && elapsed >= 10_000) return "realtime_network_error"
                    }
                    if (protocol.ready) {
                        blocked()?.let { return it }
                        val mic = recorder ?: pcm.open().also { recorder = it; it.start() }
                        if (mic.isSilenced) return "realtime_interrupted"
                        val count = mic.read(samples, 0, samples.size)
                        if (count !in 0..samples.size) return blocked() ?: "realtime_capture_failed"
                        if (count > 0) {
                            for (i in 0 until count) {
                                bytes[2 * i] = samples[i].toByte()
                                bytes[2 * i + 1] = (samples[i].toInt() shr 8).toByte()
                            }
                            val frameBytes = if (count == samples.size) bytes else bytes.copyOf(count * 2)
                            val frame = try { protocol.audio(frameBytes) } finally { frameBytes.fill(0); bytes.fill(0); samples.fill(0) }
                            blocked()?.let { return it }
                            if (nowMs() - start >= budget) { emit(Update.Elapsed(budget)); return "realtime_time_limit" }
                            if (frame == null || !link.sendAudio(frame)) return "realtime_network_error"
                        }
                    }
                    delay((budget - (nowMs() - start)).coerceIn(1, 15))
                }
            } finally {
                closeIo() // Release before the microphone lease and before settling usage.
                samples.fill(0)
                bytes.fill(0)
                protocol.cancel()
            }
        }
    }
}
