package dev.aiharness.feature.workspace

import dev.aiharness.core.workspace.MeetingScheduleDraft
import dev.aiharness.core.workspace.MeetingScheduleDraft.Endpoint
import dev.aiharness.core.workspace.MeetingScheduleDraft.Issue
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

private val datePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val timePattern = Regex("[0-9]{2}:[0-9]{2}")

enum class MeetingScheduleField { TITLE, ZONE, START_DATE, START_TIME, END_DATE, END_TIME }
enum class MeetingScheduleInputError {
    REQUIRED, INVALID_TITLE, INVALID_DATE, INVALID_TIME, INVALID_ZONE, GAP, CHOOSE_OFFSET, OUT_OF_RANGE, END_NOT_AFTER_START,
}

data class MeetingScheduleForm(
    val title: String,
    val zone: String = "",
    val startDate: String = "",
    val startTime: String = "",
    val endDate: String = "",
    val endTime: String = "",
    val startOffset: ZoneOffset? = null,
    val endOffset: ZoneOffset? = null,
) {
    internal fun edit(field: MeetingScheduleField, value: String): MeetingScheduleForm = when (field) {
        MeetingScheduleField.TITLE -> copy(title = value)
        MeetingScheduleField.ZONE -> if (value == zone) this else copy(zone = value, startOffset = null, endOffset = null)
        MeetingScheduleField.START_DATE -> if (value == startDate) this else copy(startDate = value, startOffset = null)
        MeetingScheduleField.START_TIME -> if (value == startTime) this else copy(startTime = value, startOffset = null)
        MeetingScheduleField.END_DATE -> if (value == endDate) this else copy(endDate = value, endOffset = null)
        MeetingScheduleField.END_TIME -> if (value == endTime) this else copy(endTime = value, endOffset = null)
    }

    internal fun withOffset(endpoint: Endpoint, offset: ZoneOffset) = when (endpoint) {
        Endpoint.START -> copy(startOffset = offset)
        Endpoint.END -> copy(endOffset = offset)
    }
}

data class MeetingScheduleFeedback(
    val errors: Map<MeetingScheduleField, MeetingScheduleInputError> = emptyMap(),
    val offsets: Map<Endpoint, List<ZoneOffset>> = emptyMap(),
)

data class MeetingScheduleEditor(
    val id: MeetingScheduleCandidateId,
    val draft: MeetingScheduleDraft,
    val form: MeetingScheduleForm = MeetingScheduleForm(draft.initialInput.title),
    val feedback: MeetingScheduleFeedback = MeetingScheduleFeedback(),
    val review: MeetingScheduleDraft.Validated? = null,
    val failedReviews: Int = 0,
    val busy: Boolean = false,
    val discardPending: Boolean = false,
    val invalid: Boolean = false,
    val calendarConfirmation: MeetingScheduleCalendarConfirmation? = null,
    val checkingCalendar: Boolean = false,
    val calendarFailure: MeetingScheduleCalendarLaunchResult? = null,
) {
    val dirty: Boolean get() = form != MeetingScheduleForm(draft.initialInput.title)
}

internal data class MeetingScheduleValidation(
    val feedback: MeetingScheduleFeedback,
    val review: MeetingScheduleDraft.Validated? = null,
)

/** Parses explicit text only. Offset options, gap detection and instant ordering come from the domain. */
internal fun MeetingScheduleEditor.validate(current: MeetingTranscriptSnapshot): MeetingScheduleValidation {
    val errors = linkedMapOf<MeetingScheduleField, MeetingScheduleInputError>()
    val offsets = mutableMapOf<Endpoint, List<ZoneOffset>>()
    fun <T> parse(field: MeetingScheduleField, raw: String, invalid: MeetingScheduleInputError, parse: (String) -> T?): T? {
        val text = raw.trim()
        if (text.isEmpty()) {
            errors[field] = MeetingScheduleInputError.REQUIRED
            return null
        }
        val value = try { parse(text) } catch (_: DateTimeException) { null }
        if (value == null) errors[field] = invalid
        return value
    }
    fun date(field: MeetingScheduleField, value: String) = parse(field, value, MeetingScheduleInputError.INVALID_DATE) {
        if (datePattern.matches(it)) LocalDate.parse(it) else null
    }
    fun time(field: MeetingScheduleField, value: String) = parse(field, value, MeetingScheduleInputError.INVALID_TIME) {
        if (timePattern.matches(it)) LocalTime.parse(it) else null
    }
    val zone = parse(MeetingScheduleField.ZONE, form.zone, MeetingScheduleInputError.INVALID_ZONE) { ZoneId.of(it) }
    val startDate = date(MeetingScheduleField.START_DATE, form.startDate)
    val startTime = time(MeetingScheduleField.START_TIME, form.startTime)
    val endDate = date(MeetingScheduleField.END_DATE, form.endDate)
    val endTime = time(MeetingScheduleField.END_TIME, form.endTime)
    val input = MeetingScheduleDraft.Input(
        title = form.title,
        start = if (startDate != null && startTime != null) startDate.atTime(startTime) else null,
        end = if (endDate != null && endTime != null) endDate.atTime(endTime) else null,
        zoneId = zone,
        startOffset = form.startOffset,
        endOffset = form.endOffset,
    )
    val validated = try {
        draft.validate(input, current)
    } catch (error: MeetingScheduleDraft.Rejected) {
        val field = if (error.endpoint == Endpoint.START) MeetingScheduleField.START_TIME else MeetingScheduleField.END_TIME
        when (error.issue) {
            Issue.INVALID_TITLE -> errors[MeetingScheduleField.TITLE] = if (form.title.isBlank())
                MeetingScheduleInputError.REQUIRED else MeetingScheduleInputError.INVALID_TITLE
            Issue.UNAVAILABLE_ZONE -> errors[MeetingScheduleField.ZONE] = MeetingScheduleInputError.INVALID_ZONE
            // Parsing already records the specific missing or invalid date/time/zone fields.
            Issue.MISSING_TIME, Issue.MISSING_ZONE -> Unit
            Issue.NONEXISTENT_TIME -> errors[field] = MeetingScheduleInputError.GAP
            Issue.INVALID_OFFSET, Issue.OFFSET_REQUIRED -> {
                errors[field] = MeetingScheduleInputError.CHOOSE_OFFSET
                error.endpoint?.let { offsets[it] = error.validOffsets }
            }
            Issue.SUB_MILLISECOND_TIME, Issue.TIME_OUT_OF_RANGE -> errors[field] = MeetingScheduleInputError.OUT_OF_RANGE
            Issue.END_NOT_AFTER_START -> errors[MeetingScheduleField.END_TIME] = MeetingScheduleInputError.END_NOT_AFTER_START
            Issue.SOURCE_MISMATCH, Issue.INVALID_CANDIDATE_INDEX, Issue.NOT_SCHEDULE -> throw error
        }
        null
    }
    // The domain's full validation stops at its first error. To show choices and gaps for both
    // endpoints independently, probe each as the first endpoint, without an offset or other fields.
    // This diagnostic input is never used to produce a review.
    if (zone != null) {
        listOf(Triple(Endpoint.START, MeetingScheduleField.START_TIME, input.start),
            Triple(Endpoint.END, MeetingScheduleField.END_TIME, input.end)).forEach { (endpoint, field, local) ->
            if (local != null) try {
                draft.validate(MeetingScheduleDraft.Input(title = "Schedule", start = local, zoneId = zone), current)
            } catch (error: MeetingScheduleDraft.Rejected) {
                when (error.issue) {
                    Issue.OFFSET_REQUIRED -> {
                        offsets[endpoint] = error.validOffsets
                        val choice = if (endpoint == Endpoint.START) form.startOffset else form.endOffset
                        if (choice == null || choice !in error.validOffsets) errors[field] = MeetingScheduleInputError.CHOOSE_OFFSET
                    }
                    Issue.NONEXISTENT_TIME -> errors[field] = MeetingScheduleInputError.GAP
                    Issue.SOURCE_MISMATCH -> throw error
                    else -> Unit
                }
            }
        }
    }
    return MeetingScheduleValidation(MeetingScheduleFeedback(errors, offsets), validated)
}
