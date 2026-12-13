package dev.aiharness.device

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlin.coroutines.suspendCoroutine

internal data class RecognizedLine(val text: String, val bounds: Rect)

internal fun interface PageTextRecognizer {
    suspend fun recognize(bitmap: Bitmap): List<RecognizedLine>
}

internal class MlKitPageTextRecognizer : PageTextRecognizer {
    override suspend fun recognize(bitmap: Bitmap): List<RecognizedLine> {
        val client = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        try {
            // ML Kit tasks are not cancellable; keep the bitmap alive until the task actually ends.
            return suspendCoroutine { continuation ->
                client.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        continuation.resumeWith(runCatching {
                            task.result.textBlocks.flatMap { block ->
                                block.lines.mapNotNull { line -> line.boundingBox?.let { RecognizedLine(line.text, it) } }
                            }
                        })
                    } else continuation.resumeWith(Result.failure(task.exception ?: IllegalStateException("OCR_TASK_CANCELLED")))
                }
            }
        } finally { client.close() }
    }
}
