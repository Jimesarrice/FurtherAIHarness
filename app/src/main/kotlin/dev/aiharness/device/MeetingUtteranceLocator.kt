package dev.aiharness.device

internal data class ApproximateMeetingChunkLocation(val chunkLocalOffsetMs: Long)

/**
 * Locates the earliest millisecond shared by the recorder's one-second stamp bucket and the chunk.
 * The caller must authenticate the actual recorder journal/archive chunk and bind the exact,
 * isolated recorder-generated utterance start stamp to it. This only checks elapsed capture
 * offsets; an intersection does not establish provenance. Returns null if not locatable.
 */
internal fun locateMeetingUtteranceStart(
    utteranceStartStamp: String,
    chunkStartMs: Long,
    chunkDurationMs: Long,
): ApproximateMeetingChunkLocation? {
    if (chunkStartMs < 0 || chunkDurationMs <= 0 || chunkStartMs > Long.MAX_VALUE - chunkDurationMs) {
        return null
    }
    val secondStartMs = parseRecorderSecondStart(utteranceStartStamp) ?: return null
    val chunkEndMs = chunkStartMs + chunkDurationMs
    val secondEndMs = secondStartMs + MILLIS_PER_SECOND
    val earliestMs = maxOf(chunkStartMs, secondStartMs)
    if (earliestMs >= minOf(chunkEndMs, secondEndMs)) return null
    return ApproximateMeetingChunkLocation(earliestMs - chunkStartMs)
}

private const val MILLIS_PER_SECOND = 1_000L

private fun parseRecorderSecondStart(stamp: String): Long? {
    // Recorder %02d pads hours to at least two digits. Long milliseconds fit in at most 13 hour digits.
    if (stamp.length !in 8..19) return null
    val hoursEnd = stamp.length - 6
    if (stamp[hoursEnd] != ':' || stamp[hoursEnd + 3] != ':') return null

    // Formatter emits one contiguous decimal digit family throughout a stamp, irrespective of
    // today's locale. Derive its zero from the first Nd digit and accept only digits in that family.
    val zeroDigit = stamp[0] - (stamp[0].digitToIntOrNull() ?: return null)
    if (hoursEnd > 2 && stamp[0] == zeroDigit) return null // No extra leading zero in recorder output.
    fun digits(start: Int, end: Int): Long? {
        var value = 0L
        for (index in start until end) {
            val digit = stamp[index] - zeroDigit
            if (digit !in 0..9) return null
            value = value * 10 + digit
        }
        return value
    }

    val hours = digits(0, hoursEnd) ?: return null
    val minutes = digits(hoursEnd + 1, hoursEnd + 3) ?: return null
    val seconds = digits(hoursEnd + 4, stamp.length) ?: return null
    if (minutes > 59 || seconds > 59) return null
    // At most 13 hour digits also keep totalSeconds in range. Reserve room for the exclusive end.
    val totalSeconds = hours * 3_600 + minutes * 60 + seconds
    if (totalSeconds > (Long.MAX_VALUE - MILLIS_PER_SECOND) / MILLIS_PER_SECOND) return null
    return totalSeconds * MILLIS_PER_SECOND
}
