package dev.aiharness.feature.chat

import dev.aiharness.core.engine.SpeechInputEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Main-confined host for the optional, explicitly confirmed per-utterance route. No send API. */
interface ChatCloudDictationSource {
    val enabled: StateFlow<Boolean>

    /** Allocate an exact, revocable attempt. This alone must not open the microphone. */
    fun begin(chatId: String, isCurrent: () -> Boolean): Attempt?

    // Identity matters even when two dialogs show identical labels.
    class Proposal(val provider: String, val modelOrOperation: String, val isOperation: Boolean, val origin: String)

    interface Attempt {
        suspend fun propose(): Proposal?
        /** Only a positive action on the exact proposal can create this one-use stream. */
        fun confirm(proposal: Proposal): Flow<SpeechInputEvent>?
        /** Revoke synchronously. Cancelling collection must abort rather than flush capture. */
        fun revoke()
    }
}
