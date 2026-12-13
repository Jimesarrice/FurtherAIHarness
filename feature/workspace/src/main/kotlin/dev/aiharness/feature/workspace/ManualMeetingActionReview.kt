package dev.aiharness.feature.workspace

import androidx.compose.runtime.Composable
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionSource
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A one-use MT3 host. Neither the transcript nor the prepared request leaves this controller. */
class ManualMeetingActionReview internal constructor(
    meetingId: String,
    readExact: suspend (String) -> MeetingTranscriptSnapshot?,
    changes: Flow<MeetingTranscriptSnapshot?>,
    extractor: MeetingActionExtractor,
    scope: CoroutineScope,
    private val isCurrent: () -> Boolean,
) {
    sealed interface State {
        data object Idle : State
        data object Preparing : State
        class Consent internal constructor(val target: MeetingActionTarget, val source: MeetingActionSource) : State
        data object Running : State
        class Ready internal constructor(val proposals: MeetingActionCandidates) : State
        data class Failed(val error: MeetingActionError?) : State
    }

    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state = mutableState.asStateFlow()
    private var used = false
    private var confirmationIdentity: MeetingActionConfirmationIdentity? = null
    private val controller = MeetingActionPreviewController(
        meetingId, readExact, extractor, scope, MeetingActionPreviewController.ManualSource(isCurrent, changes),
    ) { next ->
        confirmationIdentity = next.confirmationIdentity
        mutableState.value = when (next.phase) {
            MeetingActionPhase.IDLE, MeetingActionPhase.CANCELLED -> State.Idle
            MeetingActionPhase.PREPARING -> State.Preparing
            MeetingActionPhase.CONFIRM -> State.Consent(requireNotNull(next.target), requireNotNull(next.snapshot).source)
            MeetingActionPhase.RUNNING -> State.Running
            MeetingActionPhase.PREVIEW -> State.Ready(requireNotNull(next.result))
            MeetingActionPhase.FAILED -> State.Failed(next.error)
        }
    }

    fun prepare() {
        if (used || !isCurrent()) return
        used = true
        controller.prepare()
    }

    fun confirm(consent: State.Consent) {
        if (isCurrent() && state.value === consent) controller.confirm(confirmationIdentity)
    }

    fun close() {
        used = true
        controller.close()
    }
}

class ManualMeetingActionReviews @Inject constructor(private val extractor: MeetingActionExtractor) {
    fun create(
        meetingId: String,
        readExact: suspend (String) -> MeetingTranscriptSnapshot?,
        changes: Flow<MeetingTranscriptSnapshot?>,
        scope: CoroutineScope,
        isCurrent: () -> Boolean,
    ): ManualMeetingActionReview = ManualMeetingActionReview(meetingId, readExact, changes, extractor, scope, isCurrent)
}

@Composable
fun ManualMeetingActionConsentSheet(
    consent: ManualMeetingActionReview.State.Consent,
    meetingTitle: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) = MeetingActionConsentSheet(consent.target, consent.source, meetingTitle, onConfirm, onCancel)

@Composable
fun manualMeetingActionErrorText(error: MeetingActionError?): String = actionErrorText(error)
