package dev.aiharness.device

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/**
 * Non-authoritative metadata for one recorder journal record. The checksum only matches exact
 * key/end/text, not lifecycle, the current page, a fresh commit or playback rights. The caller
 * must independently establish a unique record in the right recording and all eligibility gates.
 * Never backfill from flattened transcript text.
 */
internal class MeetingJournalUtteranceSpans private constructor(private val encoded: Encoded) {
    data class Encoded(val sha256Hex: String, val spans: List<Span>)

    fun snapshot(): Encoded = encoded.copy(spans = encoded.spans.toList())
    fun hasCount(utteranceCount: Int): Boolean = encoded.spans.size == utteranceCount

    override fun equals(other: Any?): Boolean = other is MeetingJournalUtteranceSpans && encoded == other.encoded
    override fun hashCode(): Int = encoded.hashCode()
    /** Zero-based ASR ordinal and half-open UTF-16 offsets within the exact record text. */
    data class Span(val ordinal: Int, val start: Int, val endExclusive: Int)

    class Rendered(val text: String, val candidate: MeetingJournalUtteranceSpans)

    fun verify(recordingKey: String, committedEndOffsetMs: Long, recordText: String): List<Span>? {
        val actual = fingerprint(recordingKey, committedEndOffsetMs, recordText) ?: return null
        if (!MessageDigest.isEqual(encoded.sha256Hex.hexToByteArray(), actual)) return null
        val spans = encoded.spans
        if (spans.last().endExclusive != recordText.length) return null
        for ((ordinal, span) in spans.withIndex()) {
            if (!recordText.isCodePointBoundary(span.start) || !recordText.isCodePointBoundary(span.endExclusive) ||
                (ordinal != spans.lastIndex && recordText[span.endExclusive] != '\n')
            ) return null
        }
        return spans.toList()
    }

    companion object {
        private const val MAX_KEY_CODE_UNITS = 128
        private const val MAX_TEXT_CODE_UNITS = 64 * 1024
        private val SHA256 = Regex("[a-f0-9]{64}")

        /** Structural checks before accepting persisted metadata; verify() still requires the exact record. */
        fun restore(encoded: Encoded, utteranceCount: Int): MeetingJournalUtteranceSpans? {
            if (!SHA256.matches(encoded.sha256Hex) || utteranceCount !in 1..MAX_PLAYBACK_UTTERANCES ||
                encoded.spans.size != utteranceCount
            ) return null
            val spans = encoded.spans.toList()
            var nextStart = 0
            for ((ordinal, span) in spans.withIndex()) {
                if (span.ordinal != ordinal || span.start != nextStart ||
                    span.endExclusive <= span.start || span.endExclusive > MAX_TEXT_CODE_UNITS
                ) return null
                nextStart = span.endExclusive + 1 // One join separator, excluded from both spans.
            }
            return MeetingJournalUtteranceSpans(encoded.copy(spans = spans))
        }

        fun render(
            recordingKey: String,
            chunkStartMs: Long,
            committedEndOffsetMs: Long,
            utterances: List<MeetingUtterance>,
        ): Rendered? {
            if (!validKey(recordingKey) || chunkStartMs < 0 || committedEndOffsetMs <= chunkStartMs ||
                utterances.size !in 1..MAX_PLAYBACK_UTTERANCES
            ) return null
            val duration = committedEndOffsetMs - chunkStartMs
            if (duration > 10_000L) return null // Recorder chunks are at most ten seconds.

            val text = StringBuilder()
            val spans = ArrayList<Span>(utterances.size)
            for ((ordinal, utterance) in utterances.withIndex()) {
                val (startMs, endMs, speaker, speech) = utterance
                if (startMs < 0 || endMs <= startMs || endMs > duration) return null
                // Bounds above prove both sums fit. Keep formatting identical to MeetingRecorder.
                val prefix = "[${MeetingRecorder.stamp(chunkStartMs + startMs)}–${MeetingRecorder.stamp(chunkStartMs + endMs)}] "
                val separatorLength = if (ordinal == 0) 0 else 1
                val remaining = MAX_TEXT_CODE_UNITS - text.length - separatorLength - prefix.length - 1 // full-width colon
                if (speaker.length > remaining || speech.length > remaining - speaker.length) return null
                if (ordinal != 0) text.append('\n')
                val start = text.length
                text.append(prefix).append(speaker).append('：').append(speech)
                spans += Span(ordinal, start, text.length)
            }
            val recordText = text.toString()
            val digest = fingerprint(recordingKey, committedEndOffsetMs, recordText) ?: return null
            return Rendered(recordText, MeetingJournalUtteranceSpans(Encoded(digest.toHexString(), spans)))
        }

        private fun fingerprint(key: String, endMs: Long, text: String): ByteArray? {
            if (!validKey(key) || endMs <= 0 || text.length !in 1..MAX_TEXT_CODE_UNITS || !text.isWellFormedUtf16()) return null
            // Fixed domain, version, then big-endian length-prefixed UTF-16 code units and a
            // fixed-width end offset. No charset fallback, normalization, or delimiter ambiguity.
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.writeBytes("aiharness.meeting.journal-utterance-spans\u0000")
                out.writeInt(1)
                out.writeInt(key.length)
                out.writeChars(key)
                out.writeLong(endMs)
                out.writeInt(text.length)
                out.writeChars(text)
            }
            return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
        }

        private fun validKey(key: String): Boolean =
            key.length in 1..MAX_KEY_CODE_UNITS && key.isNotBlank() && key.isWellFormedUtf16()

        private fun String.isWellFormedUtf16(): Boolean {
            var index = 0
            while (index < length) {
                val unit = this[index++]
                if (unit.isHighSurrogate()) {
                    if (index == length || !this[index++].isLowSurrogate()) return false
                } else if (unit.isLowSurrogate()) return false
            }
            return true
        }

        private fun String.isCodePointBoundary(index: Int): Boolean =
            index == 0 || index == length || !(this[index - 1].isHighSurrogate() && this[index].isLowSurrogate())
    }
}
