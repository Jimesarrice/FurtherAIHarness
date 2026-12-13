package dev.aiharness.device.speech

import android.content.Context
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.StreamingAssetsUnavailable
import dev.aiharness.device.VerifiedTwoPassModels
import dev.aiharness.feature.chat.ChatStreamingDictationSource
import dev.aiharness.feature.chat.ChatStreamingDictationSource.Capture
import dev.aiharness.feature.chat.ChatStreamingDictationSource.Event
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

internal fun verifiedChatStreamingDictationSource(
    context: Context,
    assets: SpeechAssets,
    recorder: MeetingRecorder,
    localModels: AppLocalChatModelSource,
    meter: DictationLevelMeter? = null,
): ChatStreamingDictationSource {
    val platform = AndroidQwen3AsrPcmPlatform(context, minBufferSamples = ZipformerStreamingDecoder.MAX_CHUNK_SAMPLES, meter = meter)
    return verifiedChatStreamingDictationSource(platform::hasRecordAudioPermission, assets::withVerifiedTwoPassModels) { models ->
        createStreamingCapture(platform, recorder, localModels, models.zipformer, models.vad) { streaming ->
            val pipeline = LocalTwoPassPcmPipeline(streaming, Qwen3AsrShortDecoder(models.qwen, localModels))
            LocalTwoPassSpeechCapture.RunPipeline { next, draft, input ->
                pipeline.run(ZipformerStreamingDecoder.SAMPLE_RATE_HZ, 1, next, draft, input)
            }
        }
    }
}

internal fun verifiedChatStreamingOnlyDictationSource(
    context: Context,
    assets: SpeechAssets,
    recorder: MeetingRecorder,
    localModels: AppLocalChatModelSource,
    meter: DictationLevelMeter? = null,
): ChatStreamingDictationSource {
    val platform = AndroidQwen3AsrPcmPlatform(context, minBufferSamples = ZipformerStreamingDecoder.MAX_CHUNK_SAMPLES, meter = meter)
    return verifiedStreamingSource(platform::hasRecordAudioPermission, assets::withStreamingOnlyModels) { models ->
        createStreamingCapture(platform, recorder, localModels, models.zipformer, models.vad) { streaming ->
            streamingOnlyPipeline(streaming::runWithFinalText)
        }
    }
}

internal fun streamingOnlyPipeline(
    finish: suspend (Int, Int, suspend () -> ShortArray?, suspend (ZipformerStreamingDecoder.Draft) -> Unit,
        LocalStreamingPcmPipeline.InputLifecycle) -> LocalStreamingPcmPipeline.FinishedResult,
) = LocalTwoPassSpeechCapture.RunPipeline { next, draft, input ->
    when (val result = finish(ZipformerStreamingDecoder.SAMPLE_RATE_HZ, 1, next, draft, input)) {
        is LocalStreamingPcmPipeline.FinishedResult.Completed -> LocalTwoPassPcmPipeline.Result.StreamingOnlyCompleted(result.text)
        is LocalStreamingPcmPipeline.FinishedResult.PipelineFailed -> LocalTwoPassPcmPipeline.Result.StreamingFailed(result.reason)
        is LocalStreamingPcmPipeline.FinishedResult.FinalizationFailed -> LocalTwoPassPcmPipeline.Result.StreamingOnlyFailed(result.reason)
    }
}

private fun createStreamingCapture(
    platform: Qwen3AsrPcmPlatform,
    recorder: MeetingRecorder,
    localModels: AppLocalChatModelSource,
    zipformerFiles: ZipformerStreamingDecoder.LocalModelFiles,
    vad: java.io.File,
    pipeline: (LocalStreamingPcmPipeline) -> LocalTwoPassSpeechCapture.RunPipeline,
): ChatStreamingDictationSource {
    val zipformer = ZipformerStreamingDecoder(zipformerFiles, { true }, localModels)
    val silero = SileroVadSegmenter(vad, localModels)
    val streaming = LocalStreamingPcmPipeline(zipformer, silero, localModels::unloadForMeeting)
    return LocalTwoPassSpeechCapture(platform, captureAllowed = { true }, verifiedAssetsReady = { true },
        recorder::withIdleMicrophone, pipeline(streaming)).asChatStreamingDictationSource()
}

/** Main-confined handle; a new capture is constructed only within a successful asset claim. */
internal fun verifiedChatStreamingDictationSource(
    hasPermission: () -> Boolean,
    withModels: suspend (suspend (VerifiedTwoPassModels) -> Unit) -> StreamingAssetsUnavailable?,
    create: (VerifiedTwoPassModels) -> ChatStreamingDictationSource,
) = verifiedStreamingSource(hasPermission, withModels, create)

private fun <M> verifiedStreamingSource(
    hasPermission: () -> Boolean,
    withModels: suspend (suspend (M) -> Unit) -> StreamingAssetsUnavailable?,
    create: (M) -> ChatStreamingDictationSource,
) = ChatStreamingDictationSource { isCurrentPage ->
    object : Capture {
        private var collected = false
        private var stopped = false
        private var cancelled = false
        private var active: Capture? = null
        private val recording = kotlinx.coroutines.CompletableDeferred<Unit>()
        private fun isAllowed() = !cancelled && isCurrentPage()

        override val recordingStarted: kotlinx.coroutines.Deferred<Unit>? get() = recording

        override val events = flow {
            check(!collected)
            collected = true
            if (!isAllowed()) return@flow
            if (stopped) return@flow emit(Event.Completed(emptyList()))
            if (!hasPermission()) return@flow emit(Event.Failed("record_audio_permission_missing"))
            val unavailable = withModels { models ->
                currentCoroutineContext().ensureActive()
                if (!isAllowed()) return@withModels
                if (stopped) return@withModels emit(Event.Completed(emptyList()))
                if (!hasPermission()) return@withModels emit(Event.Failed("record_audio_permission_missing"))
                val capture = create(models).start(::isAllowed)
                active = capture
                // Forward the inner readiness; a capture that never reports is ready at once.
                val inner = capture.recordingStarted
                if (inner == null) recording.complete(Unit) else inner.invokeOnCompletion { if (it == null) recording.complete(Unit) }
                try {
                    // Structured SP12 collection joins its children (including in-flight JNI)
                    // before returning or throwing. Keep the claim until that cleanup finishes.
                    emitAll(capture.events)
                } finally {
                    active = null
                    withContext(NonCancellable) { capture.cancel() }
                }
            }
            if (!isAllowed()) return@flow
            when (unavailable) {
                StreamingAssetsUnavailable.BUSY -> emit(Event.Failed("streaming_assets_busy"))
                StreamingAssetsUnavailable.NOT_READY -> emit(Event.Failed("streaming_assets_not_ready"))
                StreamingAssetsUnavailable.QWEN_NOT_READY -> emit(Event.Failed("finalization_assets_not_ready"))
                null -> Unit
            }
        }

        override suspend fun stop() {
            stopped = true
            active?.stop()
        }

        override suspend fun cancel() {
            cancelled = true
            active?.cancel()
        }
    }
}
