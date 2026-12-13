package dev.aiharness.device.speech

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** Operations and callbacks are confined to the main thread. No non-device route is exposed. */
internal interface OnDeviceSpeechPlatform {
    val sdkInt: Int
    fun hasRecordAudioPermission(): Boolean
    fun isOnDeviceRecognitionAvailable(): Boolean
    fun create(): Recognizer

    interface Recognizer {
        fun start(listener: Listener)
        fun stop()
        fun cancel()
        fun destroy()
    }

    interface Listener {
        fun onRms(db: Float) = Unit
        fun onPartial(text: String?)
        fun onFinal(text: String?)
        fun onEndOfSpeech()
        fun onError(error: Int)
    }
}

internal class AndroidOnDeviceSpeechPlatform(context: Context) : OnDeviceSpeechPlatform {
    private val appContext = context.applicationContext

    override val sdkInt: Int get() = Build.VERSION.SDK_INT

    override fun hasRecordAudioPermission() =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun isOnDeviceRecognitionAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)

    override fun create(): OnDeviceSpeechPlatform.Recognizer {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            error("端侧语音识别需要 Android 12 或更高版本")
        }
        return AndroidRecognizer(SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext))
    }

    private class AndroidRecognizer(private val recognizer: SpeechRecognizer) : OnDeviceSpeechPlatform.Recognizer {
        override fun start(listener: OnDeviceSpeechPlatform.Listener) {
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = listener.onRms(rmsdB)
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = listener.onEndOfSpeech()
                override fun onError(error: Int) = listener.onError(error)
                override fun onResults(results: Bundle?) = listener.onFinal(topResult(results))
                override fun onPartialResults(partialResults: Bundle?) = listener.onPartial(topResult(partialResults))
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            })
        }

        override fun stop() = recognizer.stopListening()
        override fun cancel() = recognizer.cancel()
        override fun destroy() = recognizer.destroy()

        private fun topResult(results: Bundle?): String? = try {
            results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
        } catch (_: RuntimeException) {
            // Treat malformed provider data as missing, without including any payload in errors.
            null
        }
    }
}
