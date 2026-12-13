package dev.aiharness.feature.chat

import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import kotlinx.coroutines.flow.Flow

/** Standalone two-pass input. The host must authorize both local passes before collection. */
fun interface ChatStreamingDictationSource {
    /** Prepare a single-use capture; recognition starts only on collection. Owns its microphone reservation.
     * Check [isCurrentPage] on Main after suspending preflight and before touching the microphone.
     */
    fun start(isCurrentPage: () -> Boolean): Capture

    interface Capture {
        /** Collect once. Unless cancelled, emits one terminal event and then closes. */
        val events: Flow<Event>

        /**
         * Completes once the microphone is actually recording. Null means this capture does not
         * report readiness, and the host treats it as ready immediately.
         */
        val recordingStarted: kotlinx.coroutines.Deferred<Unit>? get() = null

        /** Stop input only. Keep collecting until termination; may be called before collection. */
        suspend fun stop()

        /** Abort and release resources. Cancelling collection also aborts and awaits structured cleanup. */
        suspend fun cancel()
    }

    sealed interface Event {
        /** Replaces the whole provisional text (empty clears); has no sentence index. */
        class SessionDraft(val text: String) : Event {
            val route: SpeechInputRoute get() = SpeechInputRoute.LOCAL_STREAMING
        }

        /** Indivisible Qwen finals, ordered by contiguous zero-based sentence index. Silence is empty. */
        data class Completed(val sentences: List<SpeechInputEvent.Final>) : Event

        /** Stable, non-sensitive code; never exception details or recognition text. */
        data class Failed(val code: String) : Event
    }
}
