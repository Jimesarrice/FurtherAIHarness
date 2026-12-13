package dev.aiharness.device.speech

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.TwoPassAssetsUnavailable
import dev.aiharness.device.VerifiedSenseVoiceModels
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class SenseVoiceDecoder(
    private val assets: SpeechAssets,
    private val unloadIdleChat: suspend () -> Unit,
    private val openVad: (File) -> SileroVadSegmenter.Detector = SileroVadSegmenter.Companion::openSherpaDetector,
    private val open: (VerifiedSenseVoiceModels) -> Recognizer = ::openSenseVoice,
) {
    constructor(assets: SpeechAssets, localModels: AppLocalChatModelSource) : this(assets, localModels::unloadForMeeting)

    class AssetsMissing : IllegalStateException()
    class Busy : IllegalStateException()

    interface Recognizer : Closeable {
        fun decode(samples: FloatArray): String
        fun decodeTagged(samples: FloatArray): Recognition = Recognition(decode(samples))
    }

    data class Recognition(val text: String, val languageTag: String? = null)

    data class Segment(val start: Int, val end: Int, val text: String) {
        val startMs get() = start * 1000L / SAMPLE_RATE
        val endMs get() = end * 1000L / SAMPLE_RATE
    }

    suspend fun dictation(pcm: ShortArray): String = withContext(Dispatchers.IO) {
        try { LocalInferenceGuard.beginMeeting() } catch (_: IllegalStateException) { throw Busy() }
        try {
            if (!LocalInferenceGuard.concurrentAllowed) withContext(NonCancellable) { unloadIdleChat() }
            val longClip = pcm.size > MAX_STREAM_SAMPLES
            var text = ""
            withPrepared(withVad = longClip) { recognizer, vad ->
                val segments = if (longClip) recognizeWithVad(pcm, recognizer, checkNotNull(vad))
                else decodeRanges(pcm, listOf(SileroVadSegmenter.Boundary(0, pcm.size)), recognizer)
                text = segments.joinToString("\n") { it.text }
            }
            text
        } finally {
            LocalInferenceGuard.endMeeting()
        }
    }

    /** Call only from a structured owner of the shared inference reservation. */
    suspend fun withPrepared(
        withVad: Boolean,
        pauses: SileroVadSegmenter.Pauses? = null,
        onNativeInit: () -> Unit = {},
        use: suspend (Recognizer, SileroVadSegmenter?) -> Unit,
    ) = withContext(Dispatchers.IO) {
        check(LocalInferenceGuard.meetingActive)
        when (assets.withVerifiedSenseVoiceModels(withVad) { files ->
            val vad = files.vad?.let { file ->
                SileroVadSegmenter(
                    modelReady = { file.isFile && file.canRead() },
                    openDetector = { if (pauses == null) openVad(file) else SileroVadSegmenter.openSherpaDetector(file, pauses) },
                    unloadIdleChat = unloadIdleChat,
                )
            }
            onNativeInit()
            open(files).use { recognizer ->
                ensureActive()
                use(recognizer, vad)
                ensureActive()
            }
        }) {
            TwoPassAssetsUnavailable.NOT_READY -> throw AssetsMissing()
            TwoPassAssetsUnavailable.BUSY -> throw Busy()
            null -> Unit
        }
    }

    suspend fun meeting(pcm: ShortArray, recognizer: Recognizer, vad: SileroVadSegmenter): List<Segment> =
        recognizeWithVad(pcm, recognizer, vad)

    private suspend fun recognizeWithVad(pcm: ShortArray, recognizer: Recognizer, vad: SileroVadSegmenter): List<Segment> {
        require(pcm.isNotEmpty() && pcm.size <= MAX_INPUT_SAMPLES)
        val ranges = mutableListOf<SileroVadSegmenter.Boundary>()
        check(LocalInferenceGuard.meetingActive)
        vad.withSession(SileroVadSegmenter.Limits(MAX_INPUT_SAMPLES, 512)) { session ->
            var offset = 0
            while (offset < pcm.size) {
                val end = minOf(offset + SileroVadSegmenter.MAX_CHUNK_SAMPLES, pcm.size)
                val chunk = pcm.copyOfRange(offset, end)
                try {
                    check(session.accept(chunk) { ranges.add(it) } == null) { "sensevoice_vad_failed" }
                } finally { chunk.fill(0) }
                offset = end
            }
            check(session.finish { ranges.add(it) } == null) { "sensevoice_vad_failed" }
        }
        return decodeRanges(pcm, ranges, recognizer)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_STREAM_SAMPLES = SAMPLE_RATE * 30
        const val MAX_INPUT_SAMPLES = SAMPLE_RATE * 90
        private const val SHORT = SAMPLE_RATE
        private const val GAP = SAMPLE_RATE / 4

        internal fun recognitionRanges(size: Int, boundaries: List<SileroVadSegmenter.Boundary>): List<SileroVadSegmenter.Boundary> {
            require(size in 1..MAX_INPUT_SAMPLES)
            val output = mutableListOf<SileroVadSegmenter.Boundary>()
            var previousEnd = 0
            for ((start, end) in boundaries) {
                require(start >= previousEnd && end in (start + 1)..size)
                previousEnd = end
                var next = start
                val last = output.lastOrNull()
                if (last != null && start - last.endSampleExclusive <= GAP &&
                    (end - start < SHORT || last.endSampleExclusive - last.startSample < SHORT) &&
                    end - last.startSample <= MAX_STREAM_SAMPLES
                ) {
                    output[output.lastIndex] = SileroVadSegmenter.Boundary(last.startSample, end)
                    continue
                }
                while (next < end) {
                    val limit = minOf(next + MAX_STREAM_SAMPLES, end)
                    output += SileroVadSegmenter.Boundary(next, limit)
                    next = limit
                }
            }
            return output
        }

        internal suspend fun decodeRanges(pcm: ShortArray, ranges: List<SileroVadSegmenter.Boundary>, recognizer: Recognizer): List<Segment> =
            recognitionRanges(pcm.size, ranges).mapNotNull { (start, end) ->
                currentCoroutineContext().ensureActive()
                val samples = FloatArray(end - start) { pcm[start + it] / 32768f }
                val text = try { recognizer.decode(samples).trim() } finally { samples.fill(0f) }
                currentCoroutineContext().ensureActive()
                text.takeIf(String::isNotBlank)?.let { Segment(start, end, it) }
            }
    }
}

private fun openSenseVoice(files: VerifiedSenseVoiceModels): SenseVoiceDecoder.Recognizer {
    val native = OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
        senseVoice = OfflineSenseVoiceModelConfig(model = files.model.path, language = "auto", useInverseTextNormalization = true),
        tokens = files.tokens.path,
        numThreads = 2,
        provider = "cpu",
    )))
    return object : SenseVoiceDecoder.Recognizer {
        override fun decode(samples: FloatArray) = decodeTagged(samples).text

        override fun decodeTagged(samples: FloatArray): SenseVoiceDecoder.Recognition {
            require(samples.size in 1..SenseVoiceDecoder.MAX_STREAM_SAMPLES)
            val stream = native.createStream()
            return try {
                stream.acceptWaveform(samples, SenseVoiceDecoder.SAMPLE_RATE)
                native.decode(stream)
                native.getResult(stream).let { SenseVoiceDecoder.Recognition(it.text, it.lang) }
            } finally { stream.release() }
        }
        override fun close() = native.release()
    }
}
