package dev.aiharness.core.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

/**
 * Observable draft state for a UI's single speech input. The caller owns the engine capture and
 * its collection scope, and feeds events back with the ID returned by [begin], not the current
 * state's ID. Snapshots contain all accepted finals (keyed by sentence index for rendering in
 * spoken order), so a slow collector need not see every update. Nothing is applied to a composer,
 * persisted or sent by this class.
 */
class SpeechInputSession {
    class Id internal constructor()

    enum class Phase {
        IDLE, LISTENING, STOPPING, COMPLETED, FAILED, CANCELLED;

        internal val active: Boolean get() = this == LISTENING || this == STOPPING
    }

    @ConsistentCopyVisibility
    data class Snapshot internal constructor(
        val id: Id? = null,
        val phase: Phase = Phase.IDLE,
        val partials: Map<Int, SpeechInputEvent.Partial> = emptyMap(),
        val finals: Map<Int, SpeechInputEvent.Final> = emptyMap(),
        val failure: SpeechInputEvent.Failed? = null,
    )

    private val mutableState = MutableStateFlow(Snapshot())
    val state = mutableState.asStateFlow()

    /** Open a new session, or reject reentry while listening or draining an existing one. */
    fun begin(): Id? {
        val id = Id()
        val snapshot = mutableState.updateAndGet {
            if (it.phase.active) it else Snapshot(id, Phase.LISTENING)
        }
        return id.takeIf { snapshot.id === id }
    }

    /** Call before stopping the matching capture. Finals are still accepted while stopping. */
    fun requestStop(id: Id): Boolean = change(id) { current ->
        if (current.phase == Phase.LISTENING) current.copy(phase = Phase.STOPPING) else null
    }

    /** Invalidate and discard this session before cancelling its capture or collector. */
    fun cancel(id: Id): Boolean = change(id) { Snapshot(id, Phase.CANCELLED) }

    /** Apply one event from the matching capture. Terminal sessions reject further events. */
    fun onEvent(id: Id, event: SpeechInputEvent) {
        change(id) { current ->
            when (event) {
                is SpeechInputEvent.Partial -> when {
                    event.sentenceIndex in current.finals -> null
                    event.text.isEmpty() -> current.copy(partials = current.partials - event.sentenceIndex)
                    else -> current.copy(partials = current.partials + (event.sentenceIndex to event))
                }
                is SpeechInputEvent.Final -> if (event.sentenceIndex in current.finals) {
                    null
                } else {
                    current.copy(
                        partials = current.partials - event.sentenceIndex,
                        finals = current.finals + (event.sentenceIndex to event),
                    )
                }
                SpeechInputEvent.Completed -> current.copy(phase = Phase.COMPLETED, partials = emptyMap())
                is SpeechInputEvent.Failed -> current.copy(
                    phase = Phase.FAILED,
                    partials = emptyMap(),
                    failure = event,
                )
            }
        }
    }

    private inline fun change(id: Id, transform: (Snapshot) -> Snapshot?): Boolean {
        while (true) {
            val current = mutableState.value
            if (current.id !== id || !current.phase.active) return false
            val next = transform(current) ?: return false
            if (mutableState.compareAndSet(current, next)) return true
        }
    }
}
