package dev.aiharness.device.image

import android.os.SystemClock
import com.scsonic.qwenimage21.QwenImage21
import com.scsonic.qwenimage21.QwenImage21Exception
import dev.aiharness.engine.image.*
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

/** Owns at most one native handle. Large model allocations are not kept loaded across requests. */
internal class QwenImageBackend(
    private val root: File,
    private val marker: File,
    private val cancelRequested: () -> Boolean = { false },
) : LocalImageBackend {
    private var engine: QwenImage21? = null
    private var turbo: Boolean? = null

    fun reset() {
        engine?.close()
        engine = null
        turbo = null
    }

    fun crashPhase(): ImagePhase? {
        if (!marker.isFile) return null
        val detail = try { QwenImage21.readCrashMarker(marker) } catch (_: LinkageError) { return null }
        return when {
            detail == null -> null
            "VAE encoder" in detail -> ImagePhase.ENCODE
            "DiT prefix" in detail -> ImagePhase.PREFIX
            "DiT denoising" in detail -> ImagePhase.DENOISE
            "VAE decoder" in detail -> ImagePhase.DECODE
            "text encoder" in detail -> ImagePhase.TEXT
            else -> null
        }
    }

    override suspend fun render(request: ImageRequest, output: File, progress: (ImageProgress) -> Unit): ImageDimensions =
        render(request, emptyList(), output, progress)

    suspend fun render(
        request: ImageRequest,
        referenceDimensions: List<ImageDimensions>,
        output: File,
        progress: (ImageProgress) -> Unit,
    ): ImageDimensions {
        try {
            val missingDit = if (request.turbo) QwenImage21.missingTurboDitFiles(root) else QwenImage21.missingStandardDitFiles(root)
            if (missingDit != null || QwenImage21.missingTinyVaeFiles(root) != null ||
                (request.references.isNotEmpty() && QwenImage21.missingEditFiles(root) != null)) throw ImageFailure(ImageError.MODEL_MISSING)
            if (engine == null || turbo != request.turbo) {
                reset()
                engine = QwenImage21(root, QwenImage21.Options().apply {
                    this.turbo = request.turbo
                    useGpu = true
                    textEncoderOnCpu = true
                    vaeOnCpu = true
                    tinyVae = true
                    keepModelsLoaded = false
                    crashMarkerFile = marker
                })
                turbo = request.turbo
            }
            val instance = checkNotNull(engine)
            val size = if (request.references.isEmpty()) qwenTextImageSize(request) else null
            val job = currentCoroutineContext()[Job]
            val ditWait = QwenDitMemoryWait(
                hintKb = if (size != null) qwenDitWaitHintKb(size) else qwenEditDitWaitHintKb(request, referenceDimensions),
                cancelled = { job?.isActive == false || cancelRequested() },
                nowMs = SystemClock::elapsedRealtime,
            )
            val listener = QwenImage21.ProgressListener { percent ->
                // Do not throw across JNI. Cancellation is handled by the job after JNI returns.
                val update = when (percent) {
                    in 0..2 -> ImageProgress(ImagePhase.TEXT)
                    in 3..4 -> ImageProgress(ImagePhase.ENCODE)
                    in 5..9 -> ImageProgress(ImagePhase.PREFIX)
                    in 10..89 -> ImageProgress(ImagePhase.DENOISE, ((percent - 10) * request.steps / 80 + 1).coerceAtMost(request.steps))
                    in 90..99 -> ImageProgress(ImagePhase.DECODE, request.steps)
                    else -> ImageProgress(ImagePhase.SAVE, request.steps)
                }
                runCatching { progress(update) }
                // Progress persistence has returned; no job-record lock is held while we wait.
                ditWait.onProgress(percent)
            }
            val bitmap = if (size != null) {
                instance.generate(request.prompt, size.width, size.height, request.steps, request.seed, output, listener)
            } else {
                instance.edit(request.prompt, File(request.references.first()), request.references.getOrNull(1)?.let(::File),
                    QwenImage21.Size.Tier.valueOf(request.tier.name), request.steps, request.seed, output, listener)
            } ?: throw ImageFailure(ImageError.INFERENCE_FAILED)
            return try { ImageDimensions(bitmap.width, bitmap.height) } finally { bitmap.recycle() }
        } catch (error: QwenImage21Exception) {
            // v0.4.0 guarantees its handle can be reused after a native OOM.
            throw ImageFailure(if (error.isOutOfMemory) ImageError.OUT_OF_MEMORY else ImageError.INFERENCE_FAILED)
        }
    }
}
