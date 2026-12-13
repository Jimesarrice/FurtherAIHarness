package dev.aiharness.device

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.tasks.Task
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Only invoked after the routing layer has ruled out all sensitive provenance. */
internal suspend fun translateWithMlKit(context: Context, text: String, source: String, target: String): String? {
    if (GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) != ConnectionResult.SUCCESS) return null
    val from = TranslateLanguage.fromLanguageTag(source) ?: return null
    val to = TranslateLanguage.fromLanguageTag(target) ?: return null
    if (from == to) return text
    val translator = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build())
    return try {
        // Only language assets are downloaded; text is processed by the on-device client.
        translator.downloadModelIfNeeded().awaitResult()
        translator.translate(text).awaitResult()
    } finally {
        translator.close()
    }
}

private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (task.isCanceled) continuation.cancel()
        else if (task.isSuccessful) continuation.resume(task.result)
        else continuation.resumeWithException(task.exception ?: IllegalStateException("ML Kit translation failed"))
    }
}
