package dev.aiharness.core.workspace

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.zone.ZoneRules
import java.time.zone.ZoneRulesException
import java.util.Collections

/**
 * In-memory review draft for a parsed schedule candidate. The source identifies content, not an
 * extraction batch or write authorization. The caller supplies a fresh snapshot at each check.
 */
class MeetingScheduleDraft private constructor(
    val source: MeetingActionSource,
    val initialInput: Input,
    val timeText: String?,
    val evidence: List<MeetingActionEvidence>,
) {
    /** Copy to edit. Only the title is seeded; dates, zone and offset choices are manual input. */
    data class Input(
        val title: String,
        val start: LocalDateTime? = null,
        val end: LocalDateTime? = null,
        val zoneId: ZoneId? = null,
        val startOffset: ZoneOffset? = null,
        val endOffset: ZoneOffset? = null,
    )

    /** Values safe to represent as epoch milliseconds, not consent or a calendar write request. */
    data class Validated(
        val title: String,
        val startEpochMillis: Long,
        val endEpochMillis: Long,
        val zoneId: ZoneId,
    )

    enum class Endpoint { START, END }

    enum class Issue {
        SOURCE_MISMATCH,
        INVALID_CANDIDATE_INDEX,
        NOT_SCHEDULE,
        INVALID_TITLE,
        MISSING_ZONE,
        UNAVAILABLE_ZONE,
        MISSING_TIME,
        NONEXISTENT_TIME,
        OFFSET_REQUIRED,
        INVALID_OFFSET,
        SUB_MILLISECOND_TIME,
        TIME_OUT_OF_RANGE,
        END_NOT_AFTER_START,
    }

    /** No candidate text, evidence, or user input is included in the error message. */
    class Rejected internal constructor(
        val issue: Issue,
        val endpoint: Endpoint? = null,
        val validOffsets: List<ZoneOffset> = emptyList(),
    ) : IllegalArgumentException("Meeting schedule draft rejected: ${issue.name}")

    companion object {
        /** Select only from the caller's parsed batch, checking both meeting ID and exact transcript. */
        fun prepare(
            batch: MeetingActionCandidates,
            candidateIndex: Int,
            current: MeetingTranscriptSnapshot,
        ): MeetingScheduleDraft {
            requireSource(batch.source, current)
            val candidate = batch.candidates.getOrNull(candidateIndex) ?: throw Rejected(Issue.INVALID_CANDIDATE_INDEX)
            if (candidate.kind != MeetingActionKind.SCHEDULE) throw Rejected(Issue.NOT_SCHEDULE)
            return MeetingScheduleDraft(
                source = batch.source,
                initialInput = Input(title = candidate.title),
                timeText = candidate.timeText,
                evidence = Collections.unmodifiableList(candidate.evidence.toList()),
            )
        }

        private fun requireSource(source: MeetingActionSource, current: MeetingTranscriptSnapshot) {
            if (source != current.source) throw Rejected(Issue.SOURCE_MISMATCH)
        }
    }

    /** Checks only the supplied fields and snapshot. Never consults the proposal's time text or evidence. */
    fun validate(input: Input, current: MeetingTranscriptSnapshot): Validated {
        requireSource(source, current)
        try {
            checkMeetingActionText(input.title, MeetingActionLimits.MAX_TITLE_LENGTH)
        } catch (_: MeetingActionParseException) {
            throw Rejected(Issue.INVALID_TITLE)
        }
        val title = input.title.trim()
        if (title.any { it.isISOControl() }) throw Rejected(Issue.INVALID_TITLE)
        val zone = input.zoneId ?: throw Rejected(Issue.MISSING_ZONE)
        val rules = try {
            zone.rules
        } catch (_: ZoneRulesException) {
            throw Rejected(Issue.UNAVAILABLE_ZONE)
        }
        val start = resolveMillis(input.start, input.startOffset, rules, Endpoint.START)
        val end = resolveMillis(input.end, input.endOffset, rules, Endpoint.END)
        // Both instants are exactly representable at millisecond precision, so this compares the
        // actual timeline, not wall-clock order or rounded values.
        if (end <= start) throw Rejected(Issue.END_NOT_AFTER_START)
        return Validated(title, start, end, zone)
    }

    private fun resolveMillis(
        local: LocalDateTime?,
        chosenOffset: ZoneOffset?,
        rules: ZoneRules,
        endpoint: Endpoint,
    ): Long {
        if (local == null) throw Rejected(Issue.MISSING_TIME, endpoint)
        val offsets = rules.getValidOffsets(local)
        if (offsets.isEmpty()) throw Rejected(Issue.NONEXISTENT_TIME, endpoint)
        val offset = if (chosenOffset == null) {
            offsets.singleOrNull() ?: throw Rejected(Issue.OFFSET_REQUIRED, endpoint, offsets)
        } else {
            if (chosenOffset !in offsets) throw Rejected(Issue.INVALID_OFFSET, endpoint, offsets)
            chosenOffset
        }
        // Reject precision loss rather than silently rounding a time the user supplied.
        if (local.nano % 1_000_000 != 0) throw Rejected(Issue.SUB_MILLISECOND_TIME, endpoint)
        return try {
            local.toInstant(offset).toEpochMilli()
        } catch (_: ArithmeticException) {
            throw Rejected(Issue.TIME_OUT_OF_RANGE, endpoint)
        }
    }
}
