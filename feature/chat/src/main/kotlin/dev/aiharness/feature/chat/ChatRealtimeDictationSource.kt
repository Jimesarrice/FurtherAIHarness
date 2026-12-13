package dev.aiharness.feature.chat

import dev.aiharness.core.engine.SpeechInputEvent
import kotlinx.coroutines.flow.Flow

/** One explicit, foreground-only attempt, bound to the exact consent shown by the composer. */
interface ChatRealtimeDictationSource {
    fun begin(isCurrent: () -> Boolean): Attempt

    sealed interface Preparation {
        class Consent(val origin: String, val model: String) : Preparation
        data class Unavailable(val code: String) : Preparation
    }

    sealed interface Update {
        data class Elapsed(val ms: Long) : Update
        data class Speech(val event: SpeechInputEvent) : Update
    }

    interface Attempt {
        suspend fun prepare(): Preparation
        fun confirm(consent: Preparation.Consent): Flow<Update>?
        fun revoke()
    }
}
