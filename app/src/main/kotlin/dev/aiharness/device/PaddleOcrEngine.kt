package dev.aiharness.device

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class OcrPoint(val x: Float, val y: Float)
internal data class OcrBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val points get() = listOf(OcrPoint(left, top), OcrPoint(right, top), OcrPoint(right, bottom), OcrPoint(left, bottom))
    fun scale(x: Float, y: Float) = OcrBox(left * x, top * y, right * x, bottom * y)
}
internal data class OcrLine(val text: String, val confidence: Float?, val box: OcrBox?)
internal data class OcrRecognition(
    val lines: List<OcrLine>, val route: String = "paddle", val fallback: Boolean = false,
    val reasonCode: String? = null, val text: String = lines.joinToString("\n") { it.text },
    val truncated: Boolean = false,
)
internal class OcrEngineException(val code: String, cause: Throwable? = null) : IllegalStateException(code, cause)
internal data class OcrModelFiles(val detector: File, val recognizer: File, val classifier: File?, val dictionary: File)
internal data class OcrTensor(val values: FloatArray, val shape: LongArray)
internal enum class OcrStage { DETECT, CLASSIFY, RECOGNIZE }
internal interface OcrTensorSession : AutoCloseable {
    val inputShape: LongArray
    fun run(input: OcrTensor): OcrTensor
}
internal fun interface OcrSessionProvider { fun open(file: File): OcrTensorSession }

internal object OrtOcrSessionProvider : OcrSessionProvider {
    override fun open(file: File): OcrTensorSession {
        val environment = OrtEnvironment.getEnvironment()
        val session = OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            options.setCPUArenaAllocator(false)
            environment.createSession(file.path, options)
        }
        try {
            val name = session.inputNames.single()
            val shape = (session.inputInfo.getValue(name).info as TensorInfo).shape
            return object : OcrTensorSession {
                override val inputShape = shape
                override fun run(input: OcrTensor): OcrTensor =
                    OnnxTensor.createTensor(environment, FloatBuffer.wrap(input.values), input.shape).use { tensor ->
                        session.run(mapOf(name to tensor)).use { result ->
                            val output = result[0] as OnnxTensor
                            val values = output.floatBuffer
                            OcrTensor(FloatArray(values.remaining()).also { values.get(it) }, output.info.shape)
                        }
                    }
                override fun close() = session.close()
            }
        } catch (e: Exception) { session.close(); throw e }
    }
}

internal object PaddleOcrPostprocess {
    /** DB threshold + connected components; boxes use the rectangular area/perimeter unclip approximation. */
    fun decodeDb(probability: FloatArray, width: Int, height: Int, limit: Int = 513, checkActive: () -> Unit = {}): List<OcrBox> {
        require(width in 1..1280 && height in 1..1280 && probability.size == width * height)
        val seen = BooleanArray(probability.size)
        val queue = IntArray(probability.size)
        val result = mutableListOf<OcrBox>()
        for (start in probability.indices) {
            if (start % 4096 == 0) checkActive()
            if (seen[start] || !(probability[start] >= .3f)) continue
            var head = 0; var tail = 1; queue[0] = start; seen[start] = true
            var left = width; var top = height; var right = 0; var bottom = 0; var sum = 0.0
            fun visit(n: Int) {
                if (!seen[n] && probability[n] >= .3f) { queue[tail++] = n; seen[n] = true }
            }
            while (head < tail) {
                if (head % 4096 == 0) checkActive()
                val p = queue[head++]; val x = p % width; val y = p / width
                left = minOf(left, x); top = minOf(top, y); right = maxOf(right, x + 1); bottom = maxOf(bottom, y + 1)
                sum += probability[p]
                if (x > 0) visit(p - 1)
                if (x + 1 < width) visit(p + 1)
                if (y > 0) visit(p - width)
                if (y + 1 < height) visit(p + width)
            }
            val w = right - left; val h = bottom - top
            if (w < 3 || h < 3 || sum / tail < .6) continue
            val d = w * h * 1.5f / (2 * (w + h))
            result += OcrBox(maxOf(0f, left - d), maxOf(0f, top - d), minOf(width.toFloat(), right + d), minOf(height.toFloat(), bottom + d))
            if (result.size == limit) break
        }
        // Group lines with nearly equal tops before ordering left-to-right.
        val sorted = result.sortedBy { it.top }.toMutableList()
        var start = 0
        while (start < sorted.size) {
            var end = start + 1
            while (end < sorted.size && sorted[end].top - sorted[start].top < 10f) end++
            sorted.subList(start, end).sortBy { it.left }
            start = end
        }
        return sorted
    }

    fun normalize(pixels: IntArray, contentWidth: Int, width: Int, height: Int, stage: OcrStage, rotate: Boolean): FloatArray {
        val stride = width * height
        val mean = floatArrayOf(.485f, .456f, .406f)
        val sd = floatArrayOf(.229f, .224f, .225f)
        return FloatArray(3 * stride).also { result ->
            for (i in pixels.indices) {
                val pixel = pixels[if (rotate) pixels.lastIndex - i else i]
                val dest = i / contentWidth * width + i % contentWidth
                val alpha = (pixel ushr 24) / 255f
                for (c in 0..2) {
                    val shift = if (stage == OcrStage.CLASSIFY) (2 - c) * 8 else c * 8
                    val sample = ((pixel ushr shift) and 255) / 255f * alpha + (1f - alpha)
                    result[c * stride + dest] = if (stage == OcrStage.RECOGNIZE) sample * 2 - 1 else (sample - mean[c]) / sd[c]
                }
            }
        }
    }

    fun shouldRotate180(scores: FloatArray, threshold: Float = .9f): Boolean {
        require(scores.size == 2 && scores.all { it in 0f..1f })
        return scores[1] >= threshold && scores[1] > scores[0]
    }

    fun ctcDecode(scores: FloatArray, timesteps: Int, classes: Int, dictionary: List<String>): Pair<String, Float> {
        require(timesteps > 0 && classes == dictionary.size + 1 && scores.size.toLong() == timesteps.toLong() * classes)
        var previous = 0; var confidence = 0.0; var count = 0
        val text = buildString {
            for (t in 0 until timesteps) {
                val offset = t * classes
                var best = 0
                for (c in 1 until classes) if (scores[offset + c] > scores[offset + best]) best = c
                val score = scores[offset + best]
                require(score in 0f..1f)
                if (best != 0 && best != previous) { append(dictionary[best - 1]); confidence += score; count++ }
                previous = best
            }
        }
        return text to if (count == 0) 0f else (confidence / count).toFloat()
    }
}

internal class PaddleOcrEngine(private val sessions: OcrSessionProvider = OrtOcrSessionProvider) {
    suspend fun recognize(bitmap: Bitmap, files: OcrModelFiles): OcrRecognition = withContext(Dispatchers.Default) {
        val scaled = bitmap.scaledForOcr(1280)
        try {
            val dictionary = try { files.dictionary.readLines(Charsets.UTF_8).also { require(it.isNotEmpty()) } }
                catch (e: Exception) { if (e is CancellationException) throw e; throw OcrEngineException("OCR_MODEL_LOAD_FAILED", e) }
            val candidates = stage(files.detector) { session ->
                val output = session.run(prepare(scaled, OcrStage.DETECT, session.inputShape))
                require(output.shape.size == 4 && output.shape[0] == 1L && output.shape[1] == 1L)
                val h = output.shape[2].toInt(); val w = output.shape[3].toInt()
                val job = currentCoroutineContext()
                PaddleOcrPostprocess.decodeDb(output.values, w, h) { job.ensureActive() }.map { box ->
                    box.scale(scaled.width.toFloat() / w, scaled.height.toFloat() / h)
                }
            }
            val boxes = candidates.take(512)
            if (boxes.isEmpty()) return@withContext OcrRecognition(emptyList())
            val rotated = files.classifier?.let { file -> stage(file) { session ->
                boxes.map { box ->
                    ensureActive()
                    withCrop(scaled, box) { crop ->
                        val output = session.run(prepare(crop, OcrStage.CLASSIFY, session.inputShape))
                        require(output.shape.contentEquals(longArrayOf(1, 2)))
                        PaddleOcrPostprocess.shouldRotate180(output.values)
                    }
                }
            } } ?: List(boxes.size) { false }
            stage(files.recognizer) { session ->
                val lines = boxes.mapIndexedNotNull { i, box ->
                    ensureActive()
                    withCrop(scaled, box) { crop ->
                        val output = session.run(prepare(crop, OcrStage.RECOGNIZE, session.inputShape, rotated[i]))
                        require(output.shape.size == 3 && output.shape[0] == 1L)
                        val classes = output.shape[2].toInt()
                        val symbols = when (classes) {
                            dictionary.size + 1 -> dictionary
                            dictionary.size + 2 -> dictionary + " "
                            else -> throw OcrEngineException("OCR_CTC_DICTIONARY_MISMATCH")
                        }
                        val (text, score) = PaddleOcrPostprocess.ctcDecode(output.values, output.shape[1].toInt(), classes, symbols)
                        val original = box.scale(bitmap.width.toFloat() / scaled.width, bitmap.height.toFloat() / scaled.height)
                        text.takeIf(String::isNotBlank)?.let { OcrLine(it, score, original) }
                    }
                }
                OcrRecognition(lines, truncated = candidates.size > boxes.size)
            }
        } finally { if (scaled !== bitmap) scaled.recycle() }
    }

    private suspend fun <T> stage(file: File, block: suspend (OcrTensorSession) -> T): T {
        currentCoroutineContext().ensureActive()
        val session = try { sessions.open(file) }
            catch (e: CancellationException) { throw e }
            catch (e: LinkageError) { throw OcrEngineException("OCR_MODEL_LOAD_FAILED", e) }
            catch (e: Exception) { throw OcrEngineException("OCR_MODEL_LOAD_FAILED", e) }
        try { return session.use { block(it).also { currentCoroutineContext().ensureActive() } } }
        catch (e: CancellationException) { throw e }
        catch (e: OcrEngineException) { throw e }
        catch (e: LinkageError) { throw OcrEngineException("OCR_INFERENCE_FAILED", e) }
        catch (e: Exception) { throw OcrEngineException("OCR_INFERENCE_FAILED", e) }
    }

    private inline fun <T> withCrop(bitmap: Bitmap, box: OcrBox, block: (Bitmap) -> T): T {
        val left = floor(box.left).toInt().coerceIn(0, bitmap.width - 1)
        val top = floor(box.top).toInt().coerceIn(0, bitmap.height - 1)
        val right = ceil(box.right).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = ceil(box.bottom).toInt().coerceIn(top + 1, bitmap.height)
        val crop = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
        try { return block(crop) } finally { if (crop !== bitmap) crop.recycle() }
    }

    private fun prepare(bitmap: Bitmap, stage: OcrStage, shape: LongArray, rotated: Boolean = false): OcrTensor {
        require(shape.size == 4 && shape[0] in listOf(-1L, 1L) && shape[1] == 3L)
        fun aligned(n: Int) = ((n + 16) / 32 * 32).coerceAtLeast(32)
        fun dimension(axis: Int, fallback: Int): Int = if (shape[axis] > 0) shape[axis].also { require(it <= 1280) }.toInt() else fallback
        val h = dimension(2, when (stage) { OcrStage.DETECT -> aligned(bitmap.height); OcrStage.CLASSIFY -> 80; else -> 48 })
        val aspectWidth = ceil(h * bitmap.width.toDouble() / bitmap.height).toInt().coerceAtLeast(1)
        val w = dimension(3, when (stage) { OcrStage.DETECT -> aligned(bitmap.width); OcrStage.CLASSIFY -> 160; else -> aspectWidth.coerceIn(320, 1280) })
        val resizedWidth = if (stage == OcrStage.RECOGNIZE) minOf(w, aspectWidth) else w
        val resized = Bitmap.createScaledBitmap(bitmap, resizedWidth, h, true)
        try {
            val pixels = IntArray(resizedWidth * h)
            resized.getPixels(pixels, 0, resizedWidth, 0, 0, resizedWidth, h)
            return OcrTensor(PaddleOcrPostprocess.normalize(pixels, resizedWidth, w, h, stage, rotated), longArrayOf(1, 3, h.toLong(), w.toLong()))
        } finally { if (resized !== bitmap) resized.recycle() }
    }
}

internal class OcrEngineSelector(private val paddle: suspend () -> OcrRecognition, private val mlkit: suspend () -> OcrRecognition) {
    suspend fun recognize(requested: String): OcrRecognition {
        require(requested in setOf("auto", "paddle", "mlkit")) { "OCR_ENGINE_INVALID" }
        if (requested == "mlkit") return mlkit()
        return try { paddle() } catch (e: OcrEngineException) {
            if (requested == "paddle") throw e
            currentCoroutineContext().ensureActive()
            mlkit().copy(fallback = true, reasonCode = e.code)
        }
    }
}

internal fun Bitmap.scaledForOcr(maxSide: Int): Bitmap = if (maxOf(width, height) <= maxSide) this else {
    val scale = maxSide.toFloat() / maxOf(width, height)
    Bitmap.createScaledBitmap(this, (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1), true)
}
