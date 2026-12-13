package dev.aiharness.device.speech

import android.content.Context
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.device.AppLocalChatModelSource
import dev.aiharness.device.MeetingRecorder
import dev.aiharness.device.SpeechAssets
import dev.aiharness.feature.interpret.CloudAudioInput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** VAD-only microphone source for the explicitly selected segmented transport. */
internal fun interpretCloudUtterances(context: Context, assets: SpeechAssets, meeting: MeetingRecorder,
    models: AppLocalChatModelSource): CloudAudioInput = CloudAudioInput { allowed ->
    flow {
        if (!allowed()) return@flow
        val platform = AndroidQwen3AsrPcmPlatform(context, minBufferSamples = RATE / 2)
        val ring = RecentPcm(30 * RATE)
        try {
            val unavailable = assets.withVerifiedCloudVad { file ->
                if (!allowed()) return@withVerifiedCloudVad
                val admitted = LocalInferenceGuard.tryWithDeferredExclusive {
                    SileroVadSegmenter(file, models).withSession(SileroVadSegmenter.Limits(Int.MAX_VALUE - RATE, Int.MAX_VALUE)) { detector ->
                        check(meeting.withIdleMicrophone {
                            readInterpretPcm(platform, allowed, { false }) { chunk ->
                                ring.append(chunk)
                                check(detector.accept(chunk) { boundary ->
                                    if (allowed()) {
                                        val wav = utteranceWav(ring, boundary)
                                        var submitted = false
                                        try {
                                            if (allowed()) { emit(wav); submitted = true }
                                        } finally { if (!submitted) wav.fill(0) }
                                    }
                                } == null)
                            }
                        })
                        // Never flush a route-revoked tail into a new recipient or connection.
                    }
                    true
                }
                check(admitted == true)
            }
            check(unavailable == null)
        } finally { ring.clear() }
    }.buffer(Channel.RENDEZVOUS).flowOn(Dispatchers.IO)
}

private suspend fun utteranceWav(ring: RecentPcm, boundary: SileroVadSegmenter.Boundary): ByteArray {
    val samples = boundary.endSampleExclusive - boundary.startSample
    check(samples in 1..(RATE * 30))
    val length = samples * Short.SIZE_BYTES
    val data = ByteBuffer.allocate(44 + length).order(ByteOrder.LITTLE_ENDIAN)
    data.put("RIFF".toByteArray()).putInt(36 + length).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(length)
    try {
        ring.replay(boundary.startSample, boundary.endSampleExclusive) { chunk -> chunk.forEach { data.putShort(it) } }
        return data.array()
    } catch (error: Exception) { data.array().fill(0); throw error }
}
