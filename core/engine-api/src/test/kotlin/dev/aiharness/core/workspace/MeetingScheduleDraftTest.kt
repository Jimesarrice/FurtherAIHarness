package dev.aiharness.core.workspace

import dev.aiharness.core.workspace.MeetingScheduleDraft.Endpoint.END
import dev.aiharness.core.workspace.MeetingScheduleDraft.Endpoint.START
import dev.aiharness.core.workspace.MeetingScheduleDraft.Issue
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MeetingScheduleDraftTest {
    private val quote = "下周一上午开会。"
    private val meeting = MeetingView("meeting-s5", "合成会议", "前文\r\n$quote", "")
    private val snapshot = MeetingTranscriptSnapshot.capture(meeting)
    private val candidate = MeetingActionCandidate(
        kind = MeetingActionKind.SCHEDULE,
        title = "安排评审",
        assigneeText = null,
        timeText = " 下周一上午 ",
        uncertainties = listOf("日期未明确"),
        evidence = listOf(MeetingActionEvidence(4, meeting.transcript.length, quote)),
    )
    private val batch = MeetingActionCandidates(snapshot.source, listOf(candidate))
    private val draft = MeetingScheduleDraft.prepare(batch, 0, snapshot)
    private val crossDay = draft.initialInput.copy(
        title = "  跨日评审  ",
        start = LocalDateTime.of(2026, 1, 2, 23, 30),
        end = LocalDateTime.of(2026, 1, 3, 0, 30),
        zoneId = ZoneId.of("Asia/Shanghai"),
    )
    private val newYork = ZoneId.of("America/New_York")
    private val summer = ZoneOffset.ofHours(-4)
    private val winter = ZoneOffset.ofHours(-5)

    @Test
    fun `prepares only the original title and preserves literal references`() {
        val mutableEvidence = candidate.evidence.toMutableList()
        val proposal = batch.copy(candidates = listOf(candidate.copy(evidence = mutableEvidence)))
        val prepared = MeetingScheduleDraft.prepare(proposal, 0, snapshot)
        mutableEvidence.clear()

        assertEquals(snapshot.source, prepared.source)
        assertEquals(MeetingScheduleDraft.Input(title = "安排评审"), prepared.initialInput)
        assertEquals(" 下周一上午 ", prepared.timeText)
        assertEquals(candidate.evidence, prepared.evidence)
    }

    @Test
    fun `validates explicit cross day local times with edited title`() {
        val valid = draft.validate(crossDay, snapshot)
        assertEquals("跨日评审", valid.title)
        assertEquals(crossDay.zoneId, valid.zoneId)
        assertEquals(millis("2026-01-02T15:30:00Z"), valid.startEpochMillis)
        assertEquals(millis("2026-01-02T16:30:00Z"), valid.endEpochMillis)
        assertEquals("安排评审", draft.initialInput.title)
    }

    @Test
    fun `rejects missing time or zone without inferring defaults`() {
        assertEquals(Issue.MISSING_ZONE, reject(draft.initialInput).issue)
        assertEquals(Issue.MISSING_ZONE, reject(crossDay.copy(zoneId = null)).issue)
        val noStart = reject(crossDay.copy(start = null))
        assertEquals(Issue.MISSING_TIME, noStart.issue)
        assertEquals(START, noStart.endpoint)
        val noEnd = reject(crossDay.copy(end = null))
        assertEquals(Issue.MISSING_TIME, noEnd.issue)
        assertEquals(END, noEnd.endpoint)
    }

    @Test
    fun `rejects blank oversized malformed or embedded control in title`() {
        listOf("", " \t ", "a".repeat(MeetingActionLimits.MAX_TITLE_LENGTH + 1), "\uD800", "会\u0000议").forEach { title ->
            assertEquals(Issue.INVALID_TITLE, reject(crossDay.copy(title = title)).issue)
        }
    }

    @Test
    fun `rejects New York DST gap even with a supplied offset`() {
        val local = LocalDateTime.of(2026, 3, 8, 2, 30)
        val input = crossDay.copy(start = local, end = local.plusHours(1), zoneId = newYork)
        val missingStart = reject(input)
        assertEquals(Issue.NONEXISTENT_TIME, missingStart.issue)
        assertEquals(START, missingStart.endpoint)
        val missingEnd = reject(input.copy(start = local.minusHours(1), end = local, endOffset = winter))
        assertEquals(Issue.NONEXISTENT_TIME, missingEnd.issue)
        assertEquals(END, missingEnd.endpoint)
        assertEquals(emptyList(), missingEnd.validOffsets)
    }

    @Test
    fun `requires separate valid offsets for both New York overlap endpoints`() {
        val local = LocalDateTime.of(2026, 11, 1, 1, 30)
        val input = crossDay.copy(start = local, end = local, zoneId = newYork)
        val noStartChoice = reject(input)
        assertEquals(Issue.OFFSET_REQUIRED, noStartChoice.issue)
        assertEquals(START, noStartChoice.endpoint)
        assertEquals(listOf(summer, winter), noStartChoice.validOffsets)
        val noEndChoice = reject(input.copy(startOffset = summer))
        assertEquals(Issue.OFFSET_REQUIRED, noEndChoice.issue)
        assertEquals(END, noEndChoice.endpoint)
        assertEquals(listOf(summer, winter), noEndChoice.validOffsets)
        val invalid = reject(input.copy(startOffset = summer, endOffset = ZoneOffset.UTC))
        assertEquals(Issue.INVALID_OFFSET, invalid.issue)
        assertEquals(END, invalid.endpoint)
        assertEquals(listOf(summer, winter), invalid.validOffsets)

        val valid = draft.validate(input.copy(startOffset = summer, endOffset = winter), snapshot)
        assertEquals(millis("2026-11-01T05:30:00Z"), valid.startEpochMillis)
        assertEquals(millis("2026-11-01T06:30:00Z"), valid.endEpochMillis)
        assertEquals(Issue.END_NOT_AFTER_START, reject(input.copy(startOffset = summer, endOffset = summer)).issue)
    }

    @Test
    fun `ordering follows instants even when wall clock order disagrees`() {
        val local = LocalDateTime.of(2026, 11, 1, 1, 30)
        val input = crossDay.copy(
            start = local.plusMinutes(15), end = local.minusMinutes(15), zoneId = newYork,
            startOffset = summer, endOffset = winter,
        )
        val valid = draft.validate(input, snapshot)
        assertEquals(millis("2026-11-01T05:45:00Z"), valid.startEpochMillis)
        assertEquals(millis("2026-11-01T06:15:00Z"), valid.endEpochMillis)
        val reversed = input.copy(start = input.end, end = input.start, startOffset = winter, endOffset = summer)
        assertEquals(Issue.END_NOT_AFTER_START, reject(reversed).issue)
    }

    @Test
    fun `rejects invalid offset even outside an overlap`() {
        val invalid = reject(crossDay.copy(zoneId = ZoneOffset.UTC, startOffset = summer))
        assertEquals(Issue.INVALID_OFFSET, invalid.issue)
        assertEquals(START, invalid.endpoint)
        assertEquals(listOf(ZoneOffset.UTC), invalid.validOffsets)
    }

    @Test
    fun `rejects precision loss and both directions of millisecond overflow`() {
        val start = requireNotNull(crossDay.start)
        val input = crossDay.copy(zoneId = ZoneOffset.UTC)
        val tooPrecise = reject(input.copy(start = start.plusNanos(1)))
        assertEquals(Issue.SUB_MILLISECOND_TIME, tooPrecise.issue)
        assertEquals(START, tooPrecise.endpoint)
        val exact = draft.validate(input.copy(start = start.plusNanos(1_000_000)), snapshot)
        assertEquals(millis("2026-01-02T23:30:00.001Z"), exact.startEpochMillis)
        val underflow = reject(input.copy(start = LocalDateTime.MIN))
        assertEquals(Issue.TIME_OUT_OF_RANGE, underflow.issue)
        assertEquals(START, underflow.endpoint)
        val overflow = reject(input.copy(end = LocalDateTime.MAX.withNano(0)))
        assertEquals(Issue.TIME_OUT_OF_RANGE, overflow.issue)
        assertEquals(END, overflow.endpoint)
    }

    @Test
    fun `rejects wrong meeting or changed transcript at preparation and validation`() {
        val wrongMeeting = MeetingTranscriptSnapshot.capture(meeting.copy(id = "different"))
        val changedTranscript = MeetingTranscriptSnapshot.capture(meeting.copy(transcript = meeting.transcript + "\n"))
        listOf(wrongMeeting, changedTranscript).forEach { current ->
            val prep = assertFailsWith<MeetingScheduleDraft.Rejected> { MeetingScheduleDraft.prepare(batch, 0, current) }
            val validation = assertFailsWith<MeetingScheduleDraft.Rejected> { draft.validate(crossDay, current) }
            assertEquals(Issue.SOURCE_MISMATCH, prep.issue)
            assertEquals(Issue.SOURCE_MISMATCH, validation.issue)
        }
        val metadataOnly = MeetingTranscriptSnapshot.capture(meeting.copy(title = "改名", summary = "新纪要"))
        assertEquals(draft.validate(crossDay, snapshot), draft.validate(crossDay, metadataOnly))
    }

    @Test
    fun `rejects TODO and missing candidate index`() {
        val todo = batch.copy(candidates = listOf(candidate.copy(kind = MeetingActionKind.TODO)))
        val wrongKind = assertFailsWith<MeetingScheduleDraft.Rejected> { MeetingScheduleDraft.prepare(todo, 0, snapshot) }
        assertEquals(Issue.NOT_SCHEDULE, wrongKind.issue)
        for (index in listOf(-1, batch.candidates.size)) {
            val missing = assertFailsWith<MeetingScheduleDraft.Rejected> { MeetingScheduleDraft.prepare(batch, index, snapshot) }
            assertEquals(Issue.INVALID_CANDIDATE_INDEX, missing.issue)
        }
    }

    private fun reject(input: MeetingScheduleDraft.Input): MeetingScheduleDraft.Rejected =
        assertFailsWith { draft.validate(input, snapshot) }

    private fun millis(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilli()
}
