package dev.aiharness.feature.workspace

import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.WorkspaceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Ephemeral UI only. There is deliberately no persistence/tool/calendar dependency. */
enum class MeetingActionPhase { IDLE, PREPARING, CONFIRM, RUNNING, PREVIEW, FAILED, CANCELLED }

/** Process-local identity of one displayed extraction request, with no request data. */
class MeetingActionConfirmationIdentity internal constructor()

data class MeetingActionPreviewState(
    val phase: MeetingActionPhase = MeetingActionPhase.IDLE,
    val target: MeetingActionTarget? = null,
    val snapshot: MeetingTranscriptSnapshot? = null,
    val result: MeetingActionCandidates? = null,
    val error: MeetingActionError? = null,
    val batchId: Long = 0L,
    val confirmationIdentity: MeetingActionConfirmationIdentity? = null,
)

internal class MeetingActionPreviewController(
    private val meetingId: String,
    private val readExact: suspend (String) -> MeetingTranscriptSnapshot?,
    private val extractor: MeetingActionExtractor,
    private val scope: CoroutineScope,
    private val manual: ManualSource?,
    private val publish: (MeetingActionPreviewState) -> Unit,
) {
    constructor(
        meetingId: String,
        store: WorkspaceStore,
        extractor: MeetingActionExtractor,
        scope: CoroutineScope,
        publish: (MeetingActionPreviewState) -> Unit,
    ) : this(meetingId, { id -> store.readMeeting(id)?.takeIf { it.id == id }?.let(MeetingTranscriptSnapshot::capture) },
        extractor, scope, null, publish)

    class ManualSource(val isCurrent: () -> Boolean, val changes: Flow<MeetingTranscriptSnapshot?>)

    private var generation = 0L
    private var state = MeetingActionPreviewState()
    private var prepared: PreparedMeetingActionExtraction? = null
    private var operation: Job? = null
    private var sourceWatch: Job? = null

    fun prepare() {
        if (state.phase in setOf(MeetingActionPhase.PREPARING, MeetingActionPhase.CONFIRM, MeetingActionPhase.RUNNING)) return
        val token = reset()
        set(MeetingActionPreviewState(phase = MeetingActionPhase.PREPARING))
        operation = scope.launch {
            try {
                requireCurrent(token)
                val snapshot = readSnapshot()
                requireCurrent(token)
                if (snapshot.transcript.isBlank()) throw MeetingActionExtractionException(MeetingActionError.TRANSCRIPT_EMPTY)
                val request = extractor.prepare()
                requireCurrent(token)
                requireSource(snapshot)
                requireCurrent(token)
                prepared = request
                set(MeetingActionPreviewState(MeetingActionPhase.CONFIRM, request.target, snapshot,
                    confirmationIdentity = MeetingActionConfirmationIdentity()))
                watchSource(token, snapshot)
            } catch (cancelled: CancellationException) {
                if (token == generation) cancel()
                throw cancelled
            } catch (error: Exception) {
                fail(token, error)
            }
        }
    }

    private fun matchesConfirmation(identity: MeetingActionConfirmationIdentity?) =
        state.phase == MeetingActionPhase.CONFIRM && identity != null && state.confirmationIdentity === identity

    fun confirm(identity: MeetingActionConfirmationIdentity?) {
        if (!matchesConfirmation(identity)) return
        val request = prepared ?: return
        val snapshot = state.snapshot ?: return
        val token = generation
        // Consume the displayed consent before any source read or extraction can run.
        set(state.copy(phase = MeetingActionPhase.RUNNING, result = null, confirmationIdentity = null))
        operation = scope.launch {
            try {
                requireSource(snapshot)
                requireCurrent(token)
                val result = if (manual == null) request.extract(snapshot) else {
                    val review = request as? PreparedManualMeetingExtraction
                        ?: throw MeetingActionExtractionException(MeetingActionError.TARGET_UNAVAILABLE)
                    review.extractForReview(snapshot) {
                        requireCurrent(token)
                        requireSource(snapshot)
                        requireCurrent(token)
                    }
                }
                requireCurrent(token)
                requireSource(snapshot)
                requireCurrent(token)
                result.requireMatchingSnapshot(snapshot)
                set(state.copy(phase = MeetingActionPhase.PREVIEW, result = result))
            } catch (cancelled: CancellationException) {
                if (token == generation) cancel()
                throw cancelled
            } catch (error: Exception) {
                fail(token, error)
            }
        }
    }

    fun dismissConfirmation(identity: MeetingActionConfirmationIdentity?) {
        if (matchesConfirmation(identity)) cancel()
    }

    fun cancelBusy() {
        if (state.phase == MeetingActionPhase.PREPARING || state.phase == MeetingActionPhase.RUNNING) cancel()
    }

    private fun cancel() {
        reset()
        set(MeetingActionPreviewState(phase = MeetingActionPhase.CANCELLED))
    }

    /** Called when leaving the composition, even if its navigation ViewModel is retained. */
    fun close() {
        reset()
        set(MeetingActionPreviewState())
    }

    fun sourceLoaded(meeting: dev.aiharness.core.workspace.MeetingView?) {
        val bound = state.snapshot ?: return
        val current = meeting?.let { runCatching { MeetingTranscriptSnapshot.capture(it) }.getOrNull() }
        if (current?.source != bound.source) invalidateSource()
    }

    private fun reset(): Long {
        generation++
        operation?.cancel()
        sourceWatch?.cancel()
        prepared = null
        return generation
    }

    private fun set(next: MeetingActionPreviewState) {
        state = next.copy(batchId = generation)
        publish(state)
    }

    private suspend fun readSnapshot(): MeetingTranscriptSnapshot =
        readExact(meetingId)?.takeIf { it.source.meetingId == meetingId }
            ?: throw MeetingActionExtractionException(MeetingActionError.SOURCE_CHANGED)

    private suspend fun requireCurrent(token: Long) {
        currentCoroutineContext().ensureActive()
        if (token != generation || manual?.isCurrent?.invoke() == false) throw CancellationException()
    }

    private suspend fun requireSource(bound: MeetingTranscriptSnapshot) {
        if (readSnapshot().source != bound.source) throw MeetingActionExtractionException(MeetingActionError.SOURCE_CHANGED)
    }

    private fun watchSource(token: Long, bound: MeetingTranscriptSnapshot) {
        sourceWatch = scope.launch {
            if (manual != null) {
                // An exact-row Room observation, not the reconciling store or polling. The
                // send/completion checks still use fresh reads; invalidation is asynchronous.
                try {
                    manual.changes.collect { current ->
                        requireCurrent(token)
                        if (current?.source != bound.source) invalidateSource()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (token == generation && manual.isCurrent()) invalidateSource()
                }
                return@launch
            }
            while (isActive && token == generation) {
                delay(500)
                try {
                    requireSource(bound)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (token == generation) invalidateSource()
                    return@launch
                }
            }
        }
    }

    private fun invalidateSource() {
        reset()
        set(MeetingActionPreviewState(phase = MeetingActionPhase.FAILED, error = MeetingActionError.SOURCE_CHANGED))
    }

    private fun fail(token: Long, error: Exception) {
        if (token != generation) return
        reset()
        set(MeetingActionPreviewState(phase = MeetingActionPhase.FAILED,
            error = (error as? MeetingActionExtractionException)?.reason ?: MeetingActionError.EXTRACTION_FAILED))
    }
}
