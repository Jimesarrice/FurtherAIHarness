package dev.aiharness.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.engine.LocalInferenceGuard
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun SafeFileSystem.resolveOcrImage(path: String): File = resolve(path).also {
    require(path.isNotBlank() && SafeFileSystem.contains(workspace.canonicalFile, it) && it.isFile) { "OCR_WORKSPACE_IMAGE_REQUIRED" }
}

@Singleton
class LocalOcr @Inject constructor(
    @ApplicationContext private val context: Context,
    private val assets: SpeechAssets,
) {
    private val lock = Mutex()
    private val paddle by lazy { PaddleOcrEngine() }
    private suspend fun paddle(bitmap: Bitmap): OcrRecognition = LocalInferenceGuard.tryWithDeferredExclusive {
        assets.withVerifiedOcr { paddle.recognize(bitmap, it) }
    } ?: throw OcrEngineException("OCR_BUSY")

    internal suspend fun documentImage(file: File, requested: String): OcrRecognition = lock.withLock {
        withContext(Dispatchers.IO) {
            OcrEngineSelector(
                paddle = {
                    val bitmap = decodeOcrImage(file)
                    try { paddle(bitmap) } finally { bitmap.recycle() }
                },
                mlkit = { mlkit { InputImage.fromFilePath(context, Uri.fromFile(file)) } },
            ).recognize(requested)
        }
    }

    internal suspend fun bitmap(bitmap: Bitmap, requested: String): OcrRecognition = lock.withLock {
        recognizeBitmap(bitmap, requested)
    }

    internal suspend fun <T> workspaceImage(file: File, requested: String, consume: (Bitmap, OcrRecognition) -> T): T = lock.withLock {
        withContext(Dispatchers.IO) {
            val bitmap = decodeOcrImage(file)
            try { consume(bitmap, recognizeBitmap(bitmap, requested)) } finally { bitmap.recycle() }
        }
    }

    private suspend fun recognizeBitmap(bitmap: Bitmap, requested: String): OcrRecognition = OcrEngineSelector(
        paddle = { paddle(bitmap) }, mlkit = { mlkit { InputImage.fromBitmap(bitmap, 0) } },
    ).recognize(requested)

    private suspend fun mlkit(input: () -> InputImage): OcrRecognition = try {
        val client = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        try {
            val image = input()
            val result = suspendCoroutine { continuation ->
                client.process(image).addOnCompleteListener { task ->
                    continuation.resumeWith(if (task.isSuccessful) Result.success(task.result)
                        else Result.failure(task.exception ?: IllegalStateException("OCR_TASK_CANCELLED")))
                }
            }
            currentCoroutineContext().ensureActive()
            OcrRecognition(result.textBlocks.flatMap { block -> block.lines.map { line ->
                OcrLine(line.text, null, line.boundingBox?.let { OcrBox(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat()) })
            } }, route = "mlkit", text = result.text)
        } finally { client.close() }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { throw OcrEngineException("OCR_MLKIT_FAILED", e) }
}

/** Coordinates use the EXIF-oriented preview; sampled dimensions are reported alongside them. */
internal fun decodeOcrImage(file: File): Bitmap {
    if (!file.isFile || file.length() !in 1..20L * 1024 * 1024) throw OcrEngineException("OCR_INVALID_IMAGE")
    return try {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outMimeType?.startsWith("image/") == true && bounds.outWidth > 0 && bounds.outHeight > 0 &&
            bounds.outWidth.toLong() * bounds.outHeight <= 16_000_000)
        val original = AndroidScanImageDecoder.decode(file)
        var output: Bitmap? = null
        try { original.scaledForOcr(2000).also { output = it } }
        finally { if (output !== original) original.recycle() }
    } catch (e: Exception) { throw OcrEngineException("OCR_INVALID_IMAGE", e) }
}
