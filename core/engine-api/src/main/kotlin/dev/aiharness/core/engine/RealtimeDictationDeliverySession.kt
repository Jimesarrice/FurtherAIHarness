package dev.aiharness.core.engine

import dev.aiharness.core.engine.RealtimeDictationCoordinator.CaptureHandle
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Unwired lifecycle fixture for one serialized owner. Callbacks only observe already encoded
 * JSON, once and inline, against its original binding. Nothing is returned for later replay.
 * Reentrant notifications are ignored; reentrant [begin] is rejected before any state changes.
 *
 * [captureTimeout] bounds the whole capture from [begin]. [handshakeTimeout] also runs from
 * [begin] until the matching update acknowledgment is accepted. [finishTimeout] starts only
 * after the port accepts the encoded finish inline. These are offline fixture policies, not
 * provider or recording limits. Only [tick] and incoming frame/audio/finish calls check them,
 * before processing; idle bindings do not expire on their own. Stop, Cancel and EOF retain
 * their own semantics. [timeSource] and its marks must be monotonic and must not reenter.
 */
internal class RealtimeDictationDeliverySession(
    private val captureTimeout: Duration = 30.seconds,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val handshakeTimeout: Duration = 5.seconds,
    private val finishTimeout: Duration = 5.seconds,
) {
    init {
        require(captureTimeout.isFinite() && captureTimeout > Duration.ZERO) { "Capture timeout must be positive and finite" }
        require(handshakeTimeout.isFinite() && handshakeTimeout > Duration.ZERO) { "Handshake timeout must be positive and finite" }
        require(finishTimeout.isFinite() && finishTimeout > Duration.ZERO) { "Finish timeout must be positive and finite" }
    }

    private class Binding(val handle: CaptureHandle, val port: RealtimeDictationDeliveryPort, val startedAt: TimeMark) {
        var finishObservedAt: TimeMark? = null
    }

    private val session = RealtimeDictationOfflineSession()
    val snapshot: SpeechInputSession.Snapshot get() = session.snapshot

    private var current: Binding? = null
    private var inPortCallback = false

    fun begin(port: RealtimeDictationDeliveryPort): CaptureHandle {
        check(!inPortCallback) { "Cannot begin from a realtime dictation port callback" }
        current?.let { cancel(it.handle) }
        val startedAt = timeSource.markNow()
        return session.begin().also { current = Binding(it, port, startedAt) }
    }

    /** Checks the current binding without admitting any input or producing an observation. */
    fun tick(handle: CaptureHandle) {
        bindingFor(handle)?.let { expireIfDue(it) }
    }

    fun onFrame(handle: CaptureHandle, frame: String) = observe(handle) { session.onFrame(handle, frame) }

    fun requestFinish(handle: CaptureHandle) = observe(handle, startsFinishDeadline = true) {
        session.requestFinish(handle)
    }

    /** The caller exclusively owns the synthetic bytes during this call. */
    fun onFixtureAudio(handle: CaptureHandle, pcm16le: ByteArray, eventId: String) = observe(handle) {
        session.encodeFixtureAudio(handle, pcm16le, eventId)
    }

    fun stop(handle: CaptureHandle) = terminate(handle) { session.stop(handle) }

    fun cancel(handle: CaptureHandle) = terminate(handle) { session.cancel(handle) }

    fun onEof(handle: CaptureHandle) = terminate(handle) { session.onEof(handle) }

    private fun bindingFor(handle: CaptureHandle): Binding? =
        current?.takeIf { !inPortCallback && it.handle === handle }

    private fun expireIfDue(binding: Binding): Boolean {
        val elapsed = binding.startedAt.elapsedNow()
        if (elapsed < captureTimeout) {
            val finishAt = binding.finishObservedAt
            // FINISHING no longer admits audio; once a finish is observed, use only its mark.
            val stageDue = if (finishAt != null) {
                finishAt.elapsedNow() >= finishTimeout
            } else {
                elapsed >= handshakeTimeout && !session.admitsFixtureAudio(binding.handle)
            }
            if (!stageDue) return false
        }
        onEof(binding.handle)
        return true
    }

    private inline fun observe(handle: CaptureHandle, startsFinishDeadline: Boolean = false, encode: () -> String?) {
        val binding = bindingFor(handle) ?: return
        if (expireIfDue(binding)) return
        val json = encode()
        if (!snapshot.phase.active) {
            current = null
            notifyPort { binding.port.closed(binding.handle) }
        } else if (json != null) {
            if (notifyPort { binding.port.observe(binding.handle, json) } != true) {
                onEof(binding.handle)
            } else if (startsFinishDeadline) {
                // The protocol encodes finish once. Reentry cannot change the original binding.
                binding.finishObservedAt = timeSource.markNow()
            }
        }
    }

    private inline fun terminate(handle: CaptureHandle, finish: () -> Unit) {
        val binding = bindingFor(handle) ?: return
        current = null
        finish()
        notifyPort { binding.port.closed(binding.handle) }
    }

    // Ordinary callback exceptions are handled without retaining their messages or fixture JSON.
    private inline fun <T : Any> notifyPort(callback: () -> T): T? {
        inPortCallback = true
        return try {
            callback()
        } catch (_: Exception) {
            null
        } finally {
            inPortCallback = false
        }
    }
}
