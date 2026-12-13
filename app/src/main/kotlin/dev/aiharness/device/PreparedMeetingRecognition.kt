package dev.aiharness.device

import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import dev.aiharness.device.speech.Qwen3AsrModelFiles
import dev.aiharness.device.speech.Qwen3AsrShortDecoder
import dev.aiharness.device.speech.Qwen3AsrShortDecoder.Companion.SAMPLE_RATE_HZ
import dev.aiharness.device.speech.qwen3AsrRepetitive
import java.io.Closeable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Local inference for one supplied recorder chunk (16 kHz, mono, signed PCM16). Call only inside
 * the LR4D verified asset borrow AND the LR4C exclusive inference lease, holding both through
 * return/cleanup. This does not acquire either gate or fence independent LAN or external writers.
 * The caller must keep PCM unchanged until return. No path, input or native handle is retained.
 *
 * Returns chunk-relative, bounded utterances in segmentation order (empty for no speech).
 * A cluster from one chunk cannot establish meeting-wide identity: do not assign a speaker ID or
 * read or stage persistent vectors. Failures throw, never masquerade as empty successful results.
 * Only the future host can authorize publication at the journal checkpoint.
 */
internal class PreparedMeetingRecognition(
    private val factory: Factory = SherpaFactory,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
) {
    interface Factory {
        fun openSegmenter(models: PreparedMeetingModels): Segmenter
        fun openRecognizer(files: Qwen3AsrModelFiles): Qwen3AsrShortDecoder.Recognizer
    }

    interface Segmenter : Closeable {
        fun process(samples: FloatArray): Array<OfflineSpeakerDiarizationSegment>
    }

    suspend fun transcribeLocal(
        pcm: ShortArray,
        models: PreparedMeetingModels,
        checkAuthority: () -> Unit = {},
    ): List<MeetingUtterance> {
        currentCoroutineContext().ensureActive()
        require(pcm.size in 1..MAX_CHUNK_SAMPLES) { "Invalid recorder chunk length" }
        // Blocking JNI is deliberately structured: cancellation cannot release the caller's
        // borrow/lease or close a handle on a different thread while JNI is still using it.
        return withContext(worker) {
            try {
                val result = recognize(pcm, models) {
                    ensureActive()
                    checkAuthority()
                    ensureActive()
                }
                ensureActive() // Also covers cancellation during synchronous cleanup.
                result
            } catch (_: LinkageError) {
                ensureActive()
                throw IllegalStateException("Prepared meeting native recognizer unavailable")
            }
        }
    }

    private fun recognize(
        pcm: ShortArray,
        models: PreparedMeetingModels,
        checkActive: () -> Unit,
    ): List<MeetingUtterance> {
        if (pcm.size < MIN_TURN_SAMPLES || pcm.all { it == 0.toShort() }) return emptyList()
        val floats = FloatArray(pcm.size) { pcm[it] / 32768f }
        try {
            checkActive()
            val turns = factory.openSegmenter(models).use { segmenter ->
                checkActive()
                segmenter.process(floats)
            }
            checkActive()
            val windows = windows(turns, pcm.size)
            if (windows.isEmpty()) return emptyList()

            checkActive()
            // Segmentation is finished; do not keep its models loaded during Qwen inference.
            return factory.openRecognizer(models.qwen).use { recognizer ->
                val result = ArrayList<MeetingUtterance>(windows.size)
                var totalText = 0
                for ((start, end, overlap) in windows) {
                    checkActive()
                    val samples = floats.copyOfRange(start, end)
                    val reading = try {
                        recognizer.createStream().use { stream ->
                            checkActive()
                            stream.acceptWaveform(samples)
                            checkActive()
                            stream.decode()
                            checkActive()
                            stream.result()
                        }
                    } finally {
                        samples.fill(0f)
                    }
                    checkActive()
                    val text = checkedText(reading)
                    if (text.isEmpty()) continue
                    totalText += text.length
                    check(totalText <= MAX_CHUNK_TEXT) { "Prepared meeting transcript exceeds chunk bound" }
                    val speaker = if (overlap) "说话人未确定（重叠发言，需核对）" else "说话人未确定"
                    result += MeetingUtterance(start * 1000L / SAMPLE_RATE_HZ, end * 1000L / SAMPLE_RATE_HZ, speaker, text)
                }
                result
            }
        } finally {
            floats.fill(0f)
        }
    }

    private data class Window(val start: Int, val end: Int, val overlap: Boolean)

    private fun windows(turns: Array<OfflineSpeakerDiarizationSegment>, samples: Int): List<Window> {
        check(turns.size <= MAX_PLAYBACK_UTTERANCES && turns.all {
            it.start.isFinite() && it.end.isFinite() && it.start < it.end
        }) { "Invalid prepared meeting segmentation" }
        return turns.mapIndexedNotNull { index, turn ->
            // Match the ordinary worker's clipping, minimum 200 ms and overlap warning.
            val start = (turn.start * SAMPLE_RATE_HZ).toInt().coerceIn(0, samples)
            val end = (turn.end * SAMPLE_RATE_HZ).toInt().coerceIn(start, samples)
            if (end - start < MIN_TURN_SAMPLES) return@mapIndexedNotNull null
            val overlap = turns.indices.any { other ->
                other != index && minOf(turns[other].end, turn.end) - maxOf(turns[other].start, turn.start) > 0.1f
            }
            Window(start, end, overlap)
        }
    }

    private fun checkedText(reading: Qwen3AsrShortDecoder.Reading): String {
        val raw = reading.text
        check(raw.length <= MAX_UTTERANCE_TEXT && raw.isValidSpeechText() && reading.tokenCount >= 0 &&
            !qwen3AsrRepetitive(raw, reading.tokenCount)) { "Invalid prepared meeting recognition output" }
        return raw.trim()
    }

    private fun String.isValidSpeechText(): Boolean {
        var index = 0
        while (index < length) {
            val ch = this[index++]
            if (ch.isHighSurrogate()) {
                if (index == length || !this[index++].isLowSurrogate()) return false
            } else if (ch.isLowSurrogate() || (ch.isISOControl() && ch !in "\t\r\n")) return false
        }
        return true
    }

    private object SherpaFactory : Factory {
        override fun openSegmenter(models: PreparedMeetingModels): Segmenter {
            val native = openMeetingSpeakerDiarizer(
                models.segmentation.path,
                SpeakerEmbeddingExtractorConfig(model = models.embedding.path, numThreads = 2),
            )
            return object : Segmenter {
                override fun process(samples: FloatArray) = native.process(samples)
                override fun close() = native.release()
            }
        }

        override fun openRecognizer(files: Qwen3AsrModelFiles) = Qwen3AsrShortDecoder.openPreparedRecognizer(files)
    }

    private companion object {
        const val MAX_CHUNK_SAMPLES = SAMPLE_RATE_HZ * 10
        const val MIN_TURN_SAMPLES = SAMPLE_RATE_HZ / 5
        const val MAX_UTTERANCE_TEXT = 2048 // UTF-16 code units, checked before normalization.
        const val MAX_CHUNK_TEXT = 48 * 1024 // Leave room for journal timestamps and speaker prefixes.
    }
}
