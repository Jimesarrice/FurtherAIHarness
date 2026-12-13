package dev.aiharness.device.speech

import android.content.Context
import android.os.Build
import android.speech.SpeechRecognizer
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Short, single-utterance recognition via Android's on-device route only. The caller must
 * wait for an explicit user start and authorize that route before collecting events.
 */
internal class OnDeviceSpeechInputEngine(
    private val platform: OnDeviceSpeechPlatform,
    private val main: CoroutineDispatcher,
    private val meter: DictationLevelMeter? = null,
) : SpeechInputEngine {
    constructor(context: Context, meter: DictationLevelMeter? = null) :
        this(AndroidOnDeviceSpeechPlatform(context), Dispatchers.Main.immediate, meter)

    // Main-confined, like the platform operations and callbacks. At most one live recognizer.
    private var active: Capture? = null

    override fun start(): SpeechInputEngine.Capture = Capture()

    private enum class Phase { PENDING, LISTENING, FINALIZING, ENDED }

    private inner class Capture : SpeechInputEngine.Capture, OnDeviceSpeechPlatform.Listener {
        // Partials are whole replacements. A terminal outcome replaces any pending partial;
        // success goes through one slot so a slow collector still gets both Final and Completed.
        private val outcomes = Channel<SpeechInputEvent>(Channel.CONFLATED)
        private var phase = Phase.PENDING
        private var collected = false
        private var recognizer: OnDeviceSpeechPlatform.Recognizer? = null
        private var scope: CoroutineScope? = null
        private var deadline: Job? = null
        @Volatile private var aborted = false

        override val events = flow {
            coroutineScope {
                var ownsCollection = false
                try {
                    withContext(main) {
                        check(!collected) { "Speech capture can only be collected once" }
                        collected = true
                        ownsCollection = true
                        if (phase == Phase.PENDING) begin(this@coroutineScope)
                    }
                    while (!aborted) {
                        val outcome = outcomes.receiveCatching().getOrNull() ?: break
                        if (aborted) break
                        emit(outcome)
                        if (outcome is SpeechInputEvent.Final && !aborted) emit(SpeechInputEvent.Completed)
                        if (outcome !is SpeechInputEvent.Partial) break
                    }
                } finally {
                    if (ownsCollection) cancel()
                }
            }
        }

        override suspend fun stop() = withContext(main) {
            when (phase) {
                Phase.PENDING -> end(SpeechInputEvent.Completed)
                Phase.LISTENING -> awaitFinal(requestStop = true)
                Phase.FINALIZING, Phase.ENDED -> Unit
            }
        }

        override suspend fun cancel() = withContext(NonCancellable + main) {
            aborted = true
            outcomes.cancel()
            if (phase != Phase.ENDED) end(null, abortPlatform = true)
        }

        private fun begin(collection: CoroutineScope) {
            if (active != null) {
                fail("recognizer_busy")
                return
            }
            active = this
            platformOperation {
                when {
                    platform.sdkInt < Build.VERSION_CODES.S -> fail("unsupported_android_version")
                    !platform.hasRecordAudioPermission() -> fail("record_audio_permission_missing")
                    !platform.isOnDeviceRecognitionAvailable() -> fail("on_device_recognition_unavailable")
                    else -> {
                        val handle = platform.create()
                        recognizer = handle
                        phase = Phase.LISTENING
                        scope = collection
                        armDeadline(MAX_CAPTURE_MS) { awaitFinal(requestStop = true) }
                        handle.start(this)
                    }
                }
            }
        }

        override fun onRms(db: Float) { if (phase == Phase.LISTENING) meter?.systemRms(db) }

        override fun onPartial(text: String?) {
            if (isReceiving()) outcomes.trySend(SpeechInputEvent.Partial(0, text.orEmpty().trim(), ROUTE))
        }

        override fun onFinal(text: String?) {
            if (!isReceiving()) return
            val result = text.orEmpty().trim()
            if (result.isEmpty()) fail("empty_recognition_result")
            else end(SpeechInputEvent.Final(0, result, ROUTE))
        }

        override fun onEndOfSpeech() = awaitFinal(requestStop = false)

        override fun onError(error: Int) {
            if (!isReceiving()) return
            fail(when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "record_audio_permission_denied"
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no_speech_recognized"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer_busy"
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                    "recognition_language_unavailable"
                else -> "recognition_failed"
            })
        }

        private fun isReceiving() = phase == Phase.LISTENING || phase == Phase.FINALIZING

        private fun awaitFinal(requestStop: Boolean) {
            if (phase != Phase.LISTENING) return
            meter?.clear()
            phase = Phase.FINALIZING
            armDeadline(MAX_FINALIZATION_MS) { fail("recognition_finalization_timeout", abortPlatform = true) }
            if (requestStop) platformOperation { recognizer?.stop() }
        }

        private fun armDeadline(delayMs: Long, action: () -> Unit) {
            deadline?.cancel()
            deadline = checkNotNull(scope).launch(main, start = CoroutineStart.UNDISPATCHED) {
                delay(delayMs)
                action()
            }
        }

        private inline fun platformOperation(action: () -> Unit) {
            try {
                action()
            } catch (_: SecurityException) {
                fail("record_audio_permission_denied", abortPlatform = true)
            } catch (_: RuntimeException) {
                fail("recognition_failed", abortPlatform = true)
            }
        }

        private fun fail(code: String, abortPlatform: Boolean = false) {
            end(SpeechInputEvent.Failed(code), abortPlatform)
        }

        private fun end(outcome: SpeechInputEvent?, abortPlatform: Boolean = false) {
            if (phase == Phase.ENDED) return
            phase = Phase.ENDED // Invalidate the listener before cancel/destroy, including reentrant callbacks.
            deadline?.cancel()
            deadline = null
            scope = null
            val handle = recognizer
            recognizer = null
            if (handle != null) {
                if (abortPlatform) release { handle.cancel() }
                release { handle.destroy() }
            }
            if (active === this) { meter?.clear(); active = null }
            if (outcome != null) outcomes.trySend(outcome)
            outcomes.close()
        }

        private inline fun release(action: () -> Unit) {
            try {
                action()
            } catch (_: RuntimeException) {
                // Best effort; still attempt destroy after cancel, and don't surface SDK details.
            }
        }
    }

    private companion object {
        const val MAX_CAPTURE_MS = 60_000L
        const val MAX_FINALIZATION_MS = 5_000L
        val ROUTE = SpeechInputRoute.SYSTEM_ON_DEVICE
    }
}
