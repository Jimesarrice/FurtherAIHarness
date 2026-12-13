package dev.aiharness.device

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class MeetingArchiveChunkTiming(val chunkStartMs: Long, val chunkDurationMs: Long)

private val pendingChunkKey = Regex("pending-([0-9]{14,19})-([1-9][0-9]{0,9})\\.wav")
internal fun meetingArchiveBasename(key: String): String? {
    val (offset, segment) = pendingChunkKey.matchEntire(key)?.destructured ?: return null
    val start = offset.toLongOrNull() ?: return null
    if (offset != start.toString().padStart(14, '0') || segment.toIntOrNull() == null) return null
    return "audio-$offset-$segment.wav"
}

private const val WAV_HEADER_BYTES = 44
private const val RECORDER_SAMPLE_RATE = 16_000
private const val MAX_CHUNK_SAMPLES = 160_000

/**
 * Checks structural agreement between a caller-verified recorder journal record and the supplied
 * archive basename, 44-byte header and actual file length. The caller must provide the key and
 * committed end offset from the same record. This neither resolves paths nor establishes
 * authorization, authenticity, immutable file identity or protection against replacement races.
 */
internal fun checkMeetingArchiveChunkMetadata(
    journalKey: String,
    committedEndOffset: Long,
    archiveBasename: String,
    header: ByteArray,
    actualLength: Long,
): MeetingArchiveChunkTiming? {
    val (offsetText, segmentText) = pendingChunkKey.matchEntire(journalKey)?.destructured ?: return null
    val startMs = offsetText.toLongOrNull() ?: return null
    if (offsetText != startMs.toString().padStart(14, '0') || segmentText.toIntOrNull() == null) return null
    if (archiveBasename != "audio-$offsetText-$segmentText.wav") return null

    if (header.size != WAV_HEADER_BYTES) return null
    if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
        String(header, 8, 8, Charsets.US_ASCII) != "WAVEfmt " ||
        String(header, 36, 4, Charsets.US_ASCII) != "data"
    ) return null

    // Match the fixed PcmWav.encode layout, not the more permissive WAV decoder.
    val wav = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    val dataBytes = wav.getInt(40)
    if (dataBytes !in 2..(MAX_CHUNK_SAMPLES * 2) || dataBytes % 2 != 0) return null
    if (wav.getInt(4) != 36 + dataBytes || wav.getInt(16) != 16 ||
        wav.getShort(20).toInt() != 1 || wav.getShort(22).toInt() != 1 ||
        wav.getInt(24) != RECORDER_SAMPLE_RATE || wav.getInt(28) != RECORDER_SAMPLE_RATE * 2 ||
        wav.getShort(32).toInt() != 2 || wav.getShort(34).toInt() != 16 ||
        actualLength != WAV_HEADER_BYTES.toLong() + dataBytes
    ) return null

    // Like flush/startWorker, floor the sample count to whole milliseconds.
    val durationMs = (dataBytes / 2) * 1_000L / RECORDER_SAMPLE_RATE
    if (durationMs <= 0 || startMs > Long.MAX_VALUE - durationMs) return null
    if (committedEndOffset != startMs + durationMs) return null
    return MeetingArchiveChunkTiming(startMs, durationMs)
}
