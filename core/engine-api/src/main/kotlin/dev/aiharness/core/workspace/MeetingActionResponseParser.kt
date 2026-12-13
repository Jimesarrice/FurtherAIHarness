package dev.aiharness.core.workspace

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Strict, provider-neutral response v1. The entire response must be one JSON object:
 * {"version":1,"source":{"meetingId":"...","transcriptSha256":"..."},"candidates":[
 *   {"kind":"todo|schedule","title":"...","assigneeText":null,"timeText":null,
 *    "uncertainties":[],"evidence":[{"startUtf16":0,"endUtf16":2,"quote":"原文"}]}]}
 * All fields are required (including nullable ones); additional/duplicate fields at any depth fail.
 * Candidates may be empty. Each candidate needs 1..4 evidence spans; other limits are public constants.
 * Strings are preserved verbatim; blank non-null values fail. Only plain nonnegative JSON integers
 * are accepted for version/offsets. There is no Markdown/fence extraction, fallback, coercion or I/O.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
object MeetingActionResponseParser {
    private val json = Json {
        isLenient = false
        ignoreUnknownKeys = false
        coerceInputValues = false
        allowTrailingComma = false
    }
    private val number = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    private val nonnegativeInt = Regex("0|[1-9][0-9]*")

    fun parse(response: String, snapshot: MeetingTranscriptSnapshot): MeetingActionCandidates {
        if (response.length > MeetingActionLimits.MAX_RESPONSE_BYTES ||
            response.toByteArray(Charsets.UTF_8).size > MeetingActionLimits.MAX_RESPONSE_BYTES
        ) failMeetingActions(MeetingActionFailure.LIMIT_EXCEEDED)
        try {
            checkLexicalBoundsAndDuplicates(response)
            val root = json.parseToJsonElement(response).obj("version", "source", "candidates")
            if (root.getValue("version").integer() != MeetingActionLimits.SCHEMA_VERSION) {
                failMeetingActions(MeetingActionFailure.UNSUPPORTED_VERSION)
            }
            val source = root.getValue("source").obj("meetingId", "transcriptSha256")
            val binding = MeetingActionSource(
                source.getValue("meetingId").text(MeetingActionLimits.MAX_MEETING_ID_LENGTH),
                source.getValue("transcriptSha256").text(64),
            )
            if (binding != snapshot.source) failMeetingActions(MeetingActionFailure.SOURCE_MISMATCH)
            val candidates = root.getValue("candidates").array(MeetingActionLimits.MAX_CANDIDATES).map { item ->
                val candidate = item.obj("kind", "title", "assigneeText", "timeText", "uncertainties", "evidence")
                val kind = when (candidate.getValue("kind").text(8)) {
                    "todo" -> MeetingActionKind.TODO
                    "schedule" -> MeetingActionKind.SCHEDULE
                    else -> failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
                }
                MeetingActionCandidate(
                    kind = kind,
                    title = candidate.getValue("title").text(MeetingActionLimits.MAX_TITLE_LENGTH),
                    assigneeText = candidate.getValue("assigneeText").nullableText(MeetingActionLimits.MAX_ASSIGNEE_LENGTH),
                    timeText = candidate.getValue("timeText").nullableText(MeetingActionLimits.MAX_TIME_TEXT_LENGTH),
                    uncertainties = candidate.getValue("uncertainties").array(MeetingActionLimits.MAX_UNCERTAINTIES)
                        .map { it.text(MeetingActionLimits.MAX_UNCERTAINTY_LENGTH) },
                    evidence = candidate.getValue("evidence").array(MeetingActionLimits.MAX_EVIDENCE, min = 1)
                        .map { evidence(it, snapshot.transcript) },
                )
            }
            return MeetingActionCandidates(binding, candidates)
        } catch (error: SerializationException) {
            // Do not leak the serialization exception: it can contain original model/source text.
            failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
        }
    }

    private fun evidence(element: JsonElement, transcript: String): MeetingActionEvidence {
        val item = element.obj("startUtf16", "endUtf16", "quote")
        val start = item.getValue("startUtf16").integer()
        val end = item.getValue("endUtf16").integer()
        val quote = item.getValue("quote").text(MeetingActionLimits.MAX_QUOTE_LENGTH)
        if (start >= end || end > transcript.length || splitsPair(transcript, start) || splitsPair(transcript, end) ||
            transcript.substring(start, end) != quote
        ) failMeetingActions(MeetingActionFailure.EVIDENCE_MISMATCH)
        return MeetingActionEvidence(start, end, quote)
    }

    private fun splitsPair(text: String, offset: Int): Boolean =
        offset in 1 until text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()

    private fun JsonElement.obj(vararg keys: String): JsonObject {
        val value = this as? JsonObject ?: failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
        if (value.keys != keys.toSet()) failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
        return value
    }

    private fun JsonElement.array(max: Int, min: Int = 0): JsonArray {
        val value = this as? JsonArray ?: failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
        if (value.size > max) failMeetingActions(MeetingActionFailure.LIMIT_EXCEEDED)
        if (value.size < min) failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
        return value
    }

    private fun JsonElement.text(max: Int): String {
        val value = this as? JsonPrimitive ?: failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
        if (!value.isString) failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
        return value.content.also { checkMeetingActionText(it, max) }
    }

    private fun JsonElement.nullableText(max: Int): String? = if (this === JsonNull) null else text(max)

    private fun JsonElement.integer(): Int {
        val value = this as? JsonPrimitive ?: failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
        if (value.isString || !nonnegativeInt.matches(value.content)) failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
        return value.content.toIntOrNull() ?: failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
    }

    /**
     * Small lexical guard, not a second JSON parser. kotlinx handles grammar/string decoding, but its
     * tree overwrites duplicate keys. Inspect every quoted key BEFORE tree construction, decoding
     * escapes with kotlinx too ("title" and "tit\\u006ce" collide). Bound nesting before parsing so
     * deeply nested untrusted responses cannot overflow the JSON reader. Reject non-JSON bare tokens
     * and unescaped controls, which tree primitives alone would not reliably reject.
     */
    private fun checkLexicalBoundsAndDuplicates(raw: String) {
        val scopes = mutableListOf<MutableSet<String>?>()
        var index = 0
        while (index < raw.length) {
            when (val char = raw[index]) {
                ' ', '\t', '\r', '\n', ':', ',' -> index++
                '{', '[' -> {
                    if (scopes.size == MeetingActionLimits.MAX_JSON_DEPTH) failMeetingActions(MeetingActionFailure.LIMIT_EXCEEDED)
                    scopes.add(if (char == '{') mutableSetOf() else null)
                    index++
                }
                '}', ']' -> {
                    if (scopes.isEmpty() || (scopes.last() != null) != (char == '}')) {
                        failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
                    }
                    scopes.removeAt(scopes.lastIndex)
                    index++
                }
                '"' -> {
                    val start = index++
                    var closed = false
                    while (index < raw.length) {
                        val current = raw[index++]
                        if (current < ' ') failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
                        if (current == '\\') {
                            if (index == raw.length || raw[index] < ' ') failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
                            index++
                        } else if (current == '"') {
                            closed = true
                            break
                        }
                    }
                    if (!closed) failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
                    val decoded = json.parseToJsonElement(raw.substring(start, index)).text(MeetingActionLimits.MAX_RESPONSE_BYTES)
                    var next = index
                    while (next < raw.length && raw[next] in " \t\r\n") next++
                    if (next < raw.length && raw[next] == ':') {
                        val keys = scopes.lastOrNull() ?: failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
                        if (!keys.add(decoded)) failMeetingActions(MeetingActionFailure.DUPLICATE_FIELD)
                    }
                }
                else -> {
                    val start = index
                    while (index < raw.length && raw[index] !in " \t\r\n{}[]:,\"") index++
                    val token = raw.substring(start, index)
                    if (token !in setOf("true", "false", "null") && !number.matches(token)) {
                        failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
                    }
                }
            }
        }
        if (scopes.isNotEmpty()) failMeetingActions(MeetingActionFailure.INVALID_RESPONSE)
    }
}
