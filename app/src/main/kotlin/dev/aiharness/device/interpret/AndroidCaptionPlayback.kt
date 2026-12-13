package dev.aiharness.device.interpret

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import dev.aiharness.feature.interpret.SpeechPcm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Use Android's normal media output, without preferring or requiring a headset. */
internal suspend fun playInterpretCaption(audio: SpeechPcm): Unit = withContext(Dispatchers.IO) {
    val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(audio.sampleRateHz)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setBufferSizeInBytes(audio.samples.size * Short.SIZE_BYTES)
        .build()
    try {
        check(track.write(audio.samples, 0, audio.samples.size) == audio.samples.size)
        ensureActive()
        track.play()
        val timeout = audio.samples.size * 1000L / audio.sampleRateHz + 5_000L
        val completed = withTimeoutOrNull(timeout) {
            while (track.playbackHeadPosition < audio.samples.size) delay(25)
            true
        }
        check(completed == true) { "AudioTrack playback did not finish" }
    } finally {
        runCatching { track.stop() }
        track.release()
    }
}
