package dev.aiharness.core.engine

import kotlinx.coroutines.flow.Flow

/** Shared recognition contract for dictation and live interpretation. */
interface SpeechInputEngine {
    /**
     * Prepare a single-use capture. Recognition begins only when [Capture.events] is collected.
     * The caller must authorize the data route before collection. Reporting a route does not
     * authorize it, and an implementation must not silently fall back to an unauthorized route.
     */
    fun start(): Capture

    interface Capture {
        /**
         * Collect once. Unless cancelled, emits exactly one terminal [SpeechInputEvent.Completed]
         * or [SpeechInputEvent.Failed] as its last event, then closes. Expected backend failures
         * are events. Cancelling collection aborts this capture and releases its resources.
         */
        val events: Flow<SpeechInputEvent>

        /**
         * Request the end of input, without discarding recognition already in flight. Keep
         * collecting until a terminal event; return from this call does not imply completion.
         * Idempotent. If called before collection, complete without starting recognition.
         */
        suspend fun stop()

        /**
         * Abort this capture, drop pending results and release its resources. Do not finalize
         * on cancellation. Idempotent; cancelling before collection prevents recognition.
         * Callers should invalidate their session state first to ignore already queued events.
         */
        suspend fun cancel()
    }
}

/** Actual route for a result, not a preference, authorization or availability claim. */
enum class SpeechInputRoute {
    SYSTEM_ON_DEVICE,
    LOCAL_STREAMING,
    LOCAL_QWEN,
    CLOUD,
    CLOUD_REALTIME,
    LOCAL_SENSEVOICE,
}

/** Sentence indices are zero-based in spoken order and scoped to one capture. */
sealed interface SpeechInputEvent {
    /** Replaces the entire hypothesis for this sentence, not a delta. Empty text clears it. */
    data class Partial(val sentenceIndex: Int, val text: String, val route: SpeechInputRoute,
        val decoding: Boolean = false) : SpeechInputEvent

    /** Irrevocably replaces this sentence's draft. The actual route can differ from the draft's. */
    data class Final(val sentenceIndex: Int, val text: String, val route: SpeechInputRoute,
        val languageTag: String? = null) : SpeechInputEvent

    /** Input has ended and all available finals have been delivered. */
    data object Completed : SpeechInputEvent

    /** Terminal failure; [code] is non-sensitive and contains no recognition content. */
    data class Failed(val code: String) : SpeechInputEvent
}
