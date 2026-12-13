package dev.aiharness.core.workspace

import java.security.MessageDigest

/** Version 1 limits. Text lengths and evidence offsets count UTF-16 code units, not code points. */
object MeetingActionLimits {
    const val SCHEMA_VERSION = 1
    const val MAX_RESPONSE_BYTES = 131_072
    const val MAX_TRANSCRIPT_LENGTH = 1_000_000
    const val MAX_MEETING_ID_LENGTH = 256
    const val MAX_CANDIDATES = 32
    const val MAX_TITLE_LENGTH = 200
    const val MAX_ASSIGNEE_LENGTH = 120
    const val MAX_TIME_TEXT_LENGTH = 256
    const val MAX_UNCERTAINTIES = 8
    const val MAX_UNCERTAINTY_LENGTH = 256
    const val MAX_EVIDENCE = 4
    const val MAX_QUOTE_LENGTH = 2_048
    const val MAX_JSON_DEPTH = 8
}

/** Content identity only: neither this digest nor any candidate conveys consent or write authority. */
data class MeetingActionSource(val meetingId: String, val transcriptSha256: String)

/**
 * Caller-owned original transcription, captured before requesting extraction. No trimming, newline
 * conversion or Unicode normalization. Identity is lowercase SHA-256 of the exact, valid UTF-8 text.
 * MeetingView has no transcript revision field, so timestamps/titles/summaries are not identities.
 */
class MeetingTranscriptSnapshot private constructor(
    val source: MeetingActionSource,
    val transcript: String,
) {
    companion object {
        fun capture(meeting: MeetingView): MeetingTranscriptSnapshot {
            checkMeetingActionText(meeting.id, MeetingActionLimits.MAX_MEETING_ID_LENGTH)
            checkMeetingActionText(meeting.transcript, MeetingActionLimits.MAX_TRANSCRIPT_LENGTH, allowBlank = true)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(meeting.transcript.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "0123456789abcdef"[(byte.toInt() ushr 4) and 15].toString() +
                    "0123456789abcdef"[byte.toInt() and 15] }
            return MeetingTranscriptSnapshot(MeetingActionSource(meeting.id, digest), meeting.transcript)
        }
    }
}

/** TODO timeText is a deadline phrase; SCHEDULE timeText is the proposed schedule phrase. */
enum class MeetingActionKind { TODO, SCHEDULE }

/**
 * A verbatim nonempty [startUtf16, endUtf16) range in the bound original transcript. Offsets are
 * zero-based Kotlin/Java String indices (emoji usually count as two); neither endpoint may split a
 * surrogate pair. CRLF counts as two, LF as one. This is a text location, never an audio timestamp.
 */
data class MeetingActionEvidence(val startUtf16: Int, val endUtf16: Int, val quote: String)

/**
 * A proposal for human review, never a confirmed action. Unknown assignee/time MUST be null, not an
 * invented owner, resolved epoch, local timezone or placeholder. uncertainties holds model-reported
 * doubts/missing details; an empty list is not a claim of certainty. A matching quote proves only
 * occurrence, not entailment, truth, absence of hallucination, prompt-injection resistance or consent.
 */
data class MeetingActionCandidate(
    val kind: MeetingActionKind,
    val title: String,
    val assigneeText: String?,
    val timeText: String?,
    val uncertainties: List<String>,
    val evidence: List<MeetingActionEvidence>,
)

/** Parsed proposals; all quoted ranges were checked against source at parsing time only. */
data class MeetingActionCandidates(
    val source: MeetingActionSource,
    val candidates: List<MeetingActionCandidate>,
) {
    /** Call again with a freshly captured transcript before displaying/reusing old proposals. */
    fun requireMatchingSnapshot(current: MeetingTranscriptSnapshot) {
        if (source != current.source) failMeetingActions(MeetingActionFailure.SOURCE_MISMATCH)
    }
}

/** Whole response fails; there are no partial candidates or silently repaired/truncated values. */
enum class MeetingActionFailure {
    INVALID_RESPONSE,
    DUPLICATE_FIELD,
    UNSUPPORTED_VERSION,
    LIMIT_EXCEEDED,
    SOURCE_MISMATCH,
    EVIDENCE_MISMATCH,
}

/** Deliberately contains no model response, transcript, quotes or owner names in its message. */
class MeetingActionParseException(val reason: MeetingActionFailure) :
    IllegalArgumentException("Meeting action candidates rejected: ${reason.name}")

internal fun failMeetingActions(reason: MeetingActionFailure): Nothing = throw MeetingActionParseException(reason)

internal fun checkMeetingActionText(value: String, maxLength: Int, allowBlank: Boolean = false) {
    if (value.length > maxLength) failMeetingActions(MeetingActionFailure.LIMIT_EXCEEDED)
    if ((!allowBlank && value.isBlank()) || !value.hasValidSurrogates()) {
        failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
    }
}

private fun String.hasValidSurrogates(): Boolean {
    var index = 0
    while (index < length) {
        val char = this[index++]
        if (char.isHighSurrogate()) {
            if (index == length || !this[index++].isLowSurrogate()) return false
        } else if (char.isLowSurrogate()) return false
    }
    return true
}
