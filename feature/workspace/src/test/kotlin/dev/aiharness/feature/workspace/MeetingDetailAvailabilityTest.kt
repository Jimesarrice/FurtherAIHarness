package dev.aiharness.feature.workspace

import dev.aiharness.core.workspace.MeetingActionCandidate
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionEvidence
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MeetingDetailAvailabilityTest {
    private val meeting = MeetingView(id = "fixture", title = "Fixture", transcript = "Meet Tuesday.", summary = "")

    @Test fun `meeting text unlocks summary and extraction but busy actions cannot be repeated`() {
        val empty = MeetingDetailUiState(meeting = meeting.copy(transcript = " ")).availability()
        assertFalse(empty.hasTranscript)
        assertFalse(empty.canSummarize)
        assertFalse(empty.canReadAloud)
        assertFalse(empty.canExtract)

        val ready = MeetingDetailUiState(meeting = meeting)
        assertTrue(ready.availability().canSummarize)
        assertTrue(ready.availability().canExtract)
        assertTrue(ready.availability().canReadAloud)
        val busy = ready.copy(generating = true, ttsAudio = byteArrayOf(1), actions = MeetingActionPreviewState(
            phase = MeetingActionPhase.RUNNING,
        )).availability()
        assertFalse(busy.canSummarize)
        assertFalse(busy.canReadAloud)
        assertFalse(busy.canExtract)
    }

    @Test fun `calendar requires an event matching the loaded transcript`() {
        val snapshot = MeetingTranscriptSnapshot.capture(meeting)
        val candidate = MeetingActionCandidate(MeetingActionKind.SCHEDULE, "Meeting", null, "Tuesday", emptyList(),
            listOf(MeetingActionEvidence(0, meeting.transcript.length, meeting.transcript)))
        val state = MeetingDetailUiState(meeting = meeting, actions = MeetingActionPreviewState(
            phase = MeetingActionPhase.PREVIEW, snapshot = snapshot,
            result = MeetingActionCandidates(snapshot.source, listOf(candidate)),
        ))
        assertTrue(state.availability().canAddToCalendar)
        assertFalse(state.copy(meeting = meeting.copy(transcript = "Changed")).availability().canAddToCalendar)
        assertFalse(state.copy(actions = state.actions.copy(
            result = MeetingActionCandidates(snapshot.source, listOf(candidate.copy(kind = MeetingActionKind.TODO))),
        )).availability().canAddToCalendar)
    }
}
