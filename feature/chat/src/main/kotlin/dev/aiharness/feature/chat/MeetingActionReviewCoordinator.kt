package dev.aiharness.feature.chat

import androidx.annotation.MainThread
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Ephemeral review only. Call lifecycle methods on the single owner thread used by [scope].
 * Activate for every page entry (even the same chat), leave on exit, and cancel on known source
 * replacement. The reader must fetch the exact ID afresh on each call, including the final read;
 * both suspend dependencies are responsible for keeping blocking work off the owner thread.
 */
@MainThread
internal class MeetingActionReviewCoordinator(
    private val scope: CoroutineScope,
    private val readSnapshot: suspend (meetingId: String) -> MeetingTranscriptSnapshot?,
    private val generate: suspend (original: MeetingTranscriptSnapshot) -> String,
) {
    sealed interface State {
        data object Idle : State
        data object Loading : State
        data object Unavailable : State
        data class Ready(val proposals: MeetingActionCandidates) : State
    }

    private class Run {
        var job: Job? = null
        var request: MeetingActionReviewGate.Request? = null
    }

    private val gate = MeetingActionReviewGate()
    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state = mutableState.asStateFlow()
    private var active: MeetingActionReviewGate.Activation? = null
    private var running: Run? = null

    fun activate(sessionId: String): MeetingActionReviewGate.Activation {
        val previous = detachRun()
        val page = gate.activate(sessionId)
        active = page
        mutableState.value = State.Idle
        previous?.cancel()
        return page
    }

    fun leave(page: MeetingActionReviewGate.Activation) {
        if (active !== page) return
        active = null
        gate.deactivate(page)
        clearReview()
    }

    /** Dismiss the current review for this activation, whether loading or already ready. */
    fun cancel(page: MeetingActionReviewGate.Activation) {
        if (active === page) clearReview()
    }

    /** Start or supersede a review using an independently selected meeting ID, never model output. */
    fun start(page: MeetingActionReviewGate.Activation, meetingId: String) {
        if (active !== page) return
        val previous = detachRun()
        val run = Run()
        running = run
        previous?.cancel()
        // Enter the cleanup block before publishing Loading, even if the scope is cancelled.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var outcome: State = State.Idle
            try {
                requireCurrent(run)
                mutableState.value = State.Loading
                requireCurrent(run)
                outcome = review(run, page, meetingId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                outcome = State.Unavailable
            } finally {
                if (running === run) {
                    detachRun()
                    mutableState.value = if (isActive) outcome else State.Idle
                }
            }
        }
        run.job = job
        // A synchronous owner callback may have dismissed or replaced this run during launch.
        if (running !== run) job.cancel()
    }

    private suspend fun review(run: Run, page: MeetingActionReviewGate.Activation, meetingId: String): State {
        val original = readSnapshot(meetingId)?.takeIf { it.source.meetingId == meetingId }
        requireCurrent(run)
        if (original == null) return State.Unavailable
        val request = gate.begin(page, original) ?: return State.Unavailable
        run.request = request
        val raw = generate(original)
        requireCurrent(run)
        val fresh = readSnapshot(meetingId)?.takeIf { it.source.meetingId == meetingId }
        requireCurrent(run)
        return gate.complete(request, active, fresh, raw)?.let(State::Ready) ?: State.Unavailable
    }

    private suspend fun requireCurrent(run: Run) {
        currentCoroutineContext().ensureActive()
        if (running !== run) throw CancellationException("Review no longer current")
    }

    private fun clearReview() {
        val previous = detachRun()
        mutableState.value = State.Idle
        previous?.cancel()
    }

    private fun detachRun(): Job? {
        val run = running
        running = null
        run?.request?.let(gate::cancel)
        return run?.job
    }
}
