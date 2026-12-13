package dev.aiharness.device.speech

import android.content.Context
import android.os.SystemClock
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.SpeechAssets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Standalone foreground short-utterance capture. The host must explicitly authorize LOCAL_QWEN
 * before collecting, cancel on leaving the foreground, and NOT wrap collection in a microphone
 * or inference reservation: this engine reserves the meeting microphone only for recording.
 * This reservation does not arbitrate unrelated recording sources.
 */
internal class Qwen3AsrSpeechInputEngine(
    private val platform: Qwen3AsrPcmPlatform,
    private val assetsReady: () -> Boolean,
    private val withIdleMicrophone: suspend (suspend () -> Unit) -> Boolean,
    private val decode: suspend (ShortArray, Int, Int) -> Qwen3AsrShortDecoder.Result,
    private val worker: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) : SpeechInputEngine {
    constructor(context: Context, assets: SpeechAssets, recorder: MeetingRecorder, decoder: Qwen3AsrShortDecoder,
        meter: DictationLevelMeter? = null,
    ) : this(
        AndroidQwen3AsrPcmPlatform(context, meter = meter),
        { !assets.running.value && assets.ready(asr = true) },
        recorder::withIdleMicrophone,
        decoder::decode,
    )

    private val capture = RecordedSpeechInputEngine(
        platform, assetsReady, withIdleMicrophone, { pcm ->
            when (val result = decode(pcm, Qwen3AsrShortDecoder.SAMPLE_RATE_HZ, 1)) {
                is Qwen3AsrShortDecoder.Result.Success -> SpeechInputEvent.Final(0, result.text, result.route)
                is Qwen3AsrShortDecoder.Result.Failure -> SpeechInputEvent.Failed(
                    if (result.reason == Qwen3AsrShortDecoder.FailureReason.ASSETS_NOT_READY) "asr_assets_not_ready"
                    else result.reason.name.lowercase(),
                )
            }
        },
        maxSamples = Qwen3AsrShortDecoder.MAX_SAMPLES,
        captureTimeoutMs = 12_000L,
        worker = worker,
        nowMs = nowMs,
    )

    override fun start(): SpeechInputEngine.Capture = capture.start()
}
