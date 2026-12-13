package dev.aiharness.device.speech

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import java.io.Closeable

/** Worker-only PCM source; the capture coroutine is the sole owner of an opened recorder. */
internal interface Qwen3AsrPcmPlatform {
    fun hasRecordAudioPermission(): Boolean
    fun open(): Recorder

    interface Recorder : Closeable {
        /** Actual mono capture buffer size; required by the live continuity check, not short capture. */
        val bufferCapacitySamples: Int get() = 0
        val isSilenced: Boolean get() = false
        fun start()
        /** Non-blocking. Returns a sample count (0 if not ready), or a negative error code. */
        fun read(pcm: ShortArray, offset: Int, count: Int): Int
    }
}

internal class AndroidQwen3AsrPcmPlatform(context: Context, private val minBufferSamples: Int = 0,
    private val meter: DictationLevelMeter? = null,) : Qwen3AsrPcmPlatform {
    private val appContext = context.applicationContext

    override fun hasRecordAudioPermission() =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // Checked by the engine; revocation can still make opening or starting fail.
    override fun open(): Qwen3AsrPcmPlatform.Recorder {
        val rate = Qwen3AsrShortDecoder.SAMPLE_RATE_HZ
        val channels = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val minBytes = AudioRecord.getMinBufferSize(rate, channels, format)
        check(minBytes in 1..Qwen3AsrShortDecoder.MAX_SAMPLES * Short.SIZE_BYTES)
        val bufferBytes = maxOf(minBytes, minBufferSamples * Short.SIZE_BYTES)
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channels, format, bufferBytes)
        return object : Qwen3AsrPcmPlatform.Recorder {
            override val bufferCapacitySamples: Int get() = record.bufferSizeInFrames

            override val isSilenced: Boolean get() =
                Build.VERSION.SDK_INT >= 29 && record.activeRecordingConfiguration?.isClientSilenced == true

            override fun start() {
                check(record.state == AudioRecord.STATE_INITIALIZED)
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            }

            override fun read(pcm: ShortArray, offset: Int, count: Int): Int =
                record.read(pcm, offset, count, AudioRecord.READ_NON_BLOCKING).also {
                    if (it in 1..count) meter?.pcm(pcm, offset, it)
                }

            override fun close() {
                try {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                } finally {
                    meter?.clear()
                    record.release()
                }
            }
        }
    }
}
