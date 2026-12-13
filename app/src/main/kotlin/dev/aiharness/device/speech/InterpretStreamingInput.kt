package dev.aiharness.device.speech

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.TwoPassAssetsUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Silero sentence boundaries with either Zipformer live previews or SenseVoice sentence decoding. */
internal class InterpretStreamingInput(
    context: Context,
    private val assets: SpeechAssets,
    private val recorder: MeetingRecorder,
    private val models: AppLocalChatModelSource,
    private val allowed: () -> Boolean,
    /** Microphone by default; the debug bench feeds recorded PCM through the same pipeline. */
    private val pcm: InterpretPcmSource? = null,
    /** Free memory was measured for recognition and translation together. */
    private val memoryChecked: Boolean = false,
    private val route: SpeechInputRoute = SpeechInputRoute.LOCAL_STREAMING,
    private val pairLabel: String = "zh-en",
) : SpeechInputEngine {
    private val platform = AndroidQwen3AsrPcmPlatform(context, minBufferSamples = RATE / 2)
    private val source: InterpretPcmSource = pcm ?: InterpretPcmSource { allowed, stopped, consume ->
        readInterpretPcm(platform, allowed, stopped, consume)
    }
    override fun start(): SpeechInputEngine.Capture = Capture()

    private inner class Capture : SpeechInputEngine.Capture {
        private val collected = AtomicBoolean()
        private val stopped = AtomicBoolean()
        private val cancelled = AtomicBoolean()
        private val job = AtomicReference<Job?>()
        private fun active() = allowed() && !cancelled.get()

        override val events = flow {
            check(collected.compareAndSet(false, true))
            job.set(currentCoroutineContext()[Job])
            try {
                if (stopped.get()) { emit(SpeechInputEvent.Completed); return@flow }
                if (!active()) return@flow
                var stage = Stage.LEASE
                suspend fun failed(at: Stage, code: String = at.code) {
                    if (!active()) return
                    Log.w(TAG, "pair=$pairLabel route=$route stage=${at.label} code=$code")
                    emit(SpeechInputEvent.Failed(code))
                }
                try {
                    require(route == SpeechInputRoute.LOCAL_STREAMING || route == SpeechInputRoute.LOCAL_SENSEVOICE)
                    try { LocalInferenceGuard.beginMeeting(memoryChecked) }
                    catch (_: IllegalStateException) { throw SenseVoiceDecoder.Busy() }
                    try {
                        if (!LocalInferenceGuard.concurrentAllowed) withContext(NonCancellable) { models.unloadForMeeting() }
                        stage = Stage.ASSET_VERIFY
                        when (route) {
                            SpeechInputRoute.LOCAL_SENSEVOICE -> {
                                SenseVoiceDecoder(assets, models).withPrepared(withVad = true, pauses = PAUSES,
                                    onNativeInit = { stage = Stage.NATIVE_INIT }) { recognizer, vad ->
                                    senseVoiceEvents(recognizer, checkNotNull(vad), ::active, stopped::get).collect { emit(it) }
                                }
                            }
                            else -> when (assets.withVerifiedStreamingModels { verified ->
                                stage = Stage.NATIVE_INIT
                                val zip = ZipformerStreamingDecoder(verified.zipformer, { true }, models)
                                val vad = SileroVadSegmenter(verified.vad, models, PAUSES)
                                zip.withRecognizer { recognizer ->
                                    atStage(Stage.VAD) { vad.withSession(LIMITS) { detector ->
                                        val admitted = atStage(Stage.MIC) { recorder.withIdleMicrophone {
                                            if (active() && !stopped.get()) listen(recognizer, detector, ::active, stopped::get)
                                        } }
                                        if (!admitted) throw StageFailure(Stage.MIC)
                                    } }
                                }
                            }) {
                                TwoPassAssetsUnavailable.BUSY -> throw SenseVoiceDecoder.Busy()
                                TwoPassAssetsUnavailable.NOT_READY -> throw SenseVoiceDecoder.AssetsMissing()
                                null -> Unit
                            }
                        }
                    } finally { LocalInferenceGuard.endMeeting() }
                    if (active()) emit(SpeechInputEvent.Completed)
                } catch (_: SenseVoiceDecoder.Busy) {
                    failed(Stage.LEASE, "interpret_assets_busy")
                } catch (_: SenseVoiceDecoder.AssetsMissing) {
                    failed(Stage.ASSET_VERIFY, "interpret_assets_not_ready")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: StageFailure) {
                    failed(e.stage)
                } catch (_: Exception) {
                    failed(stage)
                } catch (_: LinkageError) {
                    failed(stage, "interpret_asr_unavailable")
                }
            } finally { job.set(null) }
        }.buffer(Channel.RENDEZVOUS).flowOn(Dispatchers.IO)

        override suspend fun stop() { stopped.set(true) }
        override suspend fun cancel() { cancelled.set(true); job.get()?.cancel() }
    }

    private fun senseVoiceEvents(
        recognizer: SenseVoiceDecoder.Recognizer,
        vad: SileroVadSegmenter,
        allowed: () -> Boolean,
        stopped: () -> Boolean,
    ) = channelFlow {
        // Decode on a separate worker so a VAD boundary never stalls microphone reads.
        val sentences = Channel<FloatArray>(4, onUndeliveredElement = { it.fill(0f) })
        val ring = RecentPcm(18 * RATE)
        coroutineScope {
            val decoder = launch {
                var index = 0
                for (samples in sentences) {
                    try {
                        if (!allowed()) break
                        send(SpeechInputEvent.Partial(index, "", route, decoding = true))
                        val result = atStage(Stage.DECODE) { recognizer.decodeTagged(samples) }
                        ensureActive()
                        if (!allowed()) break
                        val text = result.text.trim()
                        if (text.isEmpty()) send(SpeechInputEvent.Partial(index, "", route))
                        else {
                            logFinal(result.languageTag)
                            send(SpeechInputEvent.Final(index, text, route, result.languageTag))
                        }
                        index++
                    } finally { samples.fill(0f) }
                }
            }
            val enqueue: suspend (SileroVadSegmenter.Boundary) -> Unit = { (start, end) ->
                if (allowed()) {
                    val samples = ring.floatSlice(start, end)
                    if (!sentences.trySend(samples).isSuccess) {
                        samples.fill(0f)
                        throw StageFailure(Stage.DECODE)
                    }
                }
            }
            try {
                atStage(Stage.VAD) { vad.withSession(LIMITS) { detector ->
                    val admitted = atStage(Stage.MIC) { recorder.withIdleMicrophone {
                        source.read(allowed, stopped) { chunk ->
                            ring.append(chunk)
                            atStage(Stage.VAD) { check(detector.accept(chunk, enqueue) == null) }
                        }
                        if (stopped() && allowed()) atStage(Stage.VAD) { check(detector.finish(enqueue) == null) }
                    } }
                    if (!admitted) throw StageFailure(Stage.MIC)
                } }
                sentences.close()
                decoder.join()
            } finally {
                sentences.cancel()
                ring.clear()
            }
        }
    }.buffer(Channel.RENDEZVOUS)

    private suspend fun FlowCollector<SpeechInputEvent>.listen(
        recognizer: ZipformerStreamingDecoder.Recognizer,
        vad: SileroVadSegmenter.Session,
        allowed: () -> Boolean,
        stopped: () -> Boolean,
    ) {
        val ring = RecentPcm(ZipformerStreamingDecoder.MAX_SESSION_SAMPLES)
        val rateLimit = ZipformerStreamingDecoder.MAX_SESSION_SAMPLES - TAIL_CHUNKS * TAIL_CHUNK_SAMPLES
        var index = 0
        var stream: ZipformerStreamingDecoder.Stream? = null
        var preview: ZipformerStreamingDecoder.Session? = null
        var previewSamples = 0
        var tailStart = 0
        var previewUntil = 0
        fun reset(start: Int = tailStart) = atStage(Stage.DECODE) {
            val old = stream
            stream = null
            old?.close()
            stream = recognizer.createStream()
            preview = ZipformerStreamingDecoder.Session(checkNotNull(stream))
            previewSamples = 0
            previewUntil = start
        }
        suspend fun feedPreview(pcm: ShortArray, emitDraft: Boolean = true) = atStage(Stage.DECODE) {
            if (previewSamples + pcm.size > rateLimit) reset(previewUntil)
            previewSamples += pcm.size
            check(preview?.accept(pcm) { if (emitDraft && allowed()) emit(SpeechInputEvent.Partial(index, it.text, ROUTE)) } == null)
            previewUntil += pcm.size
        }
        // The sentence's final text is the streaming preview itself, flushed with silence so the
        // transducer emits its last tokens. Re-decoding the VAD segment alone clipped the first and
        // last words, because Silero's segment starts at onset and has no right context.
        val finalize: suspend (SileroVadSegmenter.Boundary) -> Unit = { boundary ->
            atStage(Stage.DECODE) { if (allowed()) {
                // VAD can split inside the current chunk or drain several boundaries before preview catches up.
                if (boundary.endSampleExclusive > previewUntil) {
                    ring.replay(previewUntil, boundary.endSampleExclusive) { feedPreview(it, emitDraft = false) }
                }
                val session = checkNotNull(preview)
                repeat(TAIL_CHUNKS) { check(session.accept(ShortArray(TAIL_CHUNK_SAMPLES)) {} == null) }
                when (val final = session.finish()) {
                    is ZipformerStreamingDecoder.FinishResult.Text -> {
                        logFinal(null)
                        emit(SpeechInputEvent.Final(index, final.text, ROUTE))
                    }
                    ZipformerStreamingDecoder.FinishResult.Failure.EMPTY_TEXT -> emit(SpeechInputEvent.Partial(index, "", ROUTE))
                    else -> error("interpret_decode_failed")
                }
                index++
                tailStart = boundary.endSampleExclusive
                reset()
            } }
        }
        try {
            reset()
            atStage(Stage.MIC) { source.read(allowed, stopped) { chunk ->
                ring.append(chunk)
                val before = index
                atStage(Stage.VAD) { check(vad.accept(chunk, finalize) == null) }
                if (allowed()) {
                    if (before == index) feedPreview(chunk)
                    else ring.replay(tailStart, ring.end) { feedPreview(it) }
                }
            } }
            // Only explicit clean stop may finalize the tail. Route loss/cancellation never flushes.
            if (stopped() && allowed()) atStage(Stage.VAD) { check(vad.finish(finalize) == null) }
        } finally {
            try { stream?.close() } finally { ring.clear() }
        }
    }

    private fun logFinal(tag: String?) {
        val safeTag = tag?.takeIf { LANGUAGE_TAG.matches(it) } ?: "none"
        Log.i(TAG, "pair=$pairLabel route=$route native_language=$safeTag")
    }

    private enum class Stage(val label: String, val code: String) {
        LEASE("lease", "interpret_assets_busy"), ASSET_VERIFY("asset_verify", "interpret_asset_verify"),
        NATIVE_INIT("native_init", "interpret_native_init"), MIC("mic", "interpret_mic"),
        VAD("vad", "interpret_vad"), DECODE("decode", "interpret_decode"),
    }
    private class StageFailure(val stage: Stage) : RuntimeException()
    private inline fun <T> atStage(stage: Stage, block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: StageFailure) {
        throw e
    } catch (_: Exception) {
        throw StageFailure(stage)
    } catch (_: LinkageError) {
        throw StageFailure(stage)
    }

    private companion object {
        const val TAG = "AIH-INTERPRET"
        val LANGUAGE_TAG = Regex("(?:<\\|)?[a-zA-Z0-9_-]{1,16}(?:\\|>)?")
        val ROUTE = SpeechInputRoute.LOCAL_STREAMING
        // A comma pause must not end a sentence; long monologues still split every 15 s.
        val PAUSES = SileroVadSegmenter.Pauses(0.5f, 15f)
        val LIMITS = SileroVadSegmenter.Limits(Int.MAX_VALUE - RATE, Int.MAX_VALUE)
        const val TAIL_CHUNK_SAMPLES = RATE * 2 / 5
        const val TAIL_CHUNKS = 2
    }
}

/** Emits 0.1 s chunks of 16 kHz mono PCM until [stopped], [allowed] turns false, or the input ends. */
internal fun interface InterpretPcmSource {
    suspend fun read(allowed: () -> Boolean, stopped: () -> Boolean, consume: suspend (ShortArray) -> Unit)
}

/** Camera/meeting microphone arbitration is caller-owned; this loop owns only the native recorder. */
internal suspend fun readInterpretPcm(
    platform: Qwen3AsrPcmPlatform,
    allowed: () -> Boolean,
    stopped: () -> Boolean,
    consume: suspend (ShortArray) -> Unit,
) {
    if (!allowed() || stopped()) return
    check(platform.hasRecordAudioPermission())
    platform.open().use { microphone ->
        val context = currentCoroutineContext()
        context.ensureActive()
        if (!allowed() || stopped()) return
        microphone.start()
        val buffer = ShortArray(RATE / 10)
        try {
            var used = 0
            val started = SystemClock.elapsedRealtime()
            var last = started
            var count = 0L
            val maxGap = minOf(150L, microphone.bufferCapacitySamples * 500L / RATE)
            check(maxGap > 10)
            while (allowed() && !stopped()) {
                context.ensureActive()
                check(platform.hasRecordAudioPermission() && !microphone.isSilenced)
                val now = SystemClock.elapsedRealtime()
                check(now - last < maxGap && now - started - count * 1_000 / RATE < 250)
                val read = microphone.read(buffer, used, buffer.size - used)
                check(read in 0..(buffer.size - used))
                last = now
                count += read
                used += read
                context.ensureActive()
                if (!allowed() || stopped()) break
                if (used == buffer.size) {
                    consume(buffer)
                    buffer.fill(0)
                    used = 0
                }
                if (read == 0) delay(10)
            }
        } finally { buffer.fill(0) }
    }
}

/** Bounded ephemeral PCM of the current run; zeroized on abort. No cross-run retention. */
internal class RecentPcm(capacity: Int) {
    private val samples = ShortArray(capacity)
    var end = 0
        private set

    fun append(chunk: ShortArray) { chunk.forEach { samples[end++ % samples.size] = it } }

    suspend fun replay(from: Int, until: Int, consume: suspend (ShortArray) -> Unit) {
        check(from >= maxOf(0, end - samples.size) && until in from..end)
        var index = from
        while (index < until) {
            val part = ShortArray(minOf(ZipformerStreamingDecoder.MAX_CHUNK_SAMPLES, until - index)) {
                samples[(index + it) % samples.size]
            }
            try { consume(part) } finally { part.fill(0) }
            index += part.size
        }
    }

    fun floatSlice(from: Int, until: Int): FloatArray {
        check(from >= maxOf(0, end - samples.size) && until in from..end)
        return FloatArray(until - from) { samples[(from + it) % samples.size] / 32768f }
    }

    fun clear() { samples.fill(0); end = 0 }
}

internal const val RATE = 16_000
