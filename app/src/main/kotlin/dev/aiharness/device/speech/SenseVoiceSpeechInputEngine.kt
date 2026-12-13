package dev.aiharness.device.speech

import android.content.Context
import android.os.SystemClock
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.SpeechAssets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Local, stop-to-transcribe capture. Never falls back to another engine. */
internal class SenseVoiceSpeechInputEngine(
    platform: Qwen3AsrPcmPlatform,
    assetsReady: suspend () -> Boolean,
    withIdleMicrophone: suspend (suspend () -> Unit) -> Boolean,
    decode: suspend (ShortArray) -> String,
    worker: CoroutineDispatcher = Dispatchers.IO,
    nowMs: () -> Long = SystemClock::elapsedRealtime,
) : SpeechInputEngine {
    constructor(
        context: Context, assets: SpeechAssets, recorder: MeetingRecorder, decoder: SenseVoiceDecoder,
        meter: DictationLevelMeter? = null,
    ) : this(
        AndroidQwen3AsrPcmPlatform(context, meter = meter),
        { assets.senseVoiceReady(withVad = true) },
        recorder::withIdleMicrophone,
        decoder::dictation,
    )

    private val capture = RecordedSpeechInputEngine(
        platform, assetsReady, withIdleMicrophone, { pcm ->
            try {
                val text = decode(pcm)
                if (text.isBlank()) SpeechInputEvent.Failed("empty_result")
                else SpeechInputEvent.Final(0, text, SpeechInputRoute.LOCAL_SENSEVOICE)
            } catch (_: SenseVoiceDecoder.AssetsMissing) {
                SpeechInputEvent.Failed(ASSETS_NOT_READY)
            } catch (_: SenseVoiceDecoder.Busy) {
                SpeechInputEvent.Failed("local_inference_busy")
            }
        },
        maxSamples = SenseVoiceDecoder.MAX_INPUT_SAMPLES,
        captureTimeoutMs = 90_000L,
        requireExplicitStop = true,
        assetsMissingCode = ASSETS_NOT_READY,
        worker = worker,
        nowMs = nowMs,
    )

    override fun start(): SpeechInputEngine.Capture = capture.start()

    private companion object {
        const val ASSETS_NOT_READY = "sensevoice_assets_not_ready"
    }
}
