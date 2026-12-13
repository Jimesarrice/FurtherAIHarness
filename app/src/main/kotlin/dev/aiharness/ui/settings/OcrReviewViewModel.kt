package dev.aiharness.ui.settings

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.device.AndroidHostTools
import dev.aiharness.device.LocalOcr
import dev.aiharness.device.OcrEngineException
import dev.aiharness.device.OcrRecognition
import dev.aiharness.device.resolveOcrImage
import java.io.File
import javax.inject.Inject
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class OcrWorkspaceEntry(val path: String, val name: String, val directory: Boolean)

internal fun SafeFileSystem.ocrDirectory(path: String): List<OcrWorkspaceEntry> {
    val root = workspace.canonicalFile
    val folder = resolve(path)
    require(containsWorkspace(root, folder) && folder.isDirectory)
    return checkNotNull(folder.listFiles()).mapNotNull { file ->
        val relative = file.relativeTo(root).invariantSeparatorsPath
        val target = runCatching { resolve(relative) }.getOrNull() ?: return@mapNotNull null
        // Do not display symlinks or reserved entries, even when another tool grants their target.
        if (target != file || !containsWorkspace(root, target)) return@mapNotNull null
        if (!target.isDirectory && !(target.isFile && target.extension.lowercase() in
                setOf("png", "jpg", "jpeg", "webp", "heic", "heif", "gif", "bmp", "avif"))) return@mapNotNull null
        OcrWorkspaceEntry(relative, target.name, target.isDirectory)
    }.sortedWith(compareBy<OcrWorkspaceEntry> { !it.directory }.thenBy { it.name.lowercase() })
}

private fun containsWorkspace(root: File, child: File) = SafeFileSystem.contains(root, child)

internal data class OcrReview(
    val name: String, val preview: Bitmap, val recognition: OcrRecognition, val elapsedMs: Long,
    val edits: List<String> = recognition.lines.map { it.text }, val selected: Int? = null,
) {
    val pageText get() = edits.joinToString("\n")
}

internal data class OcrReviewState(
    val folder: String = ".", val entries: List<OcrWorkspaceEntry> = emptyList(), val engine: String = "auto",
    val busy: Boolean = false, val review: OcrReview? = null, val error: String? = null,
)

/** Original pixels and edited text are held only by this destination's ViewModel. */
@HiltViewModel
internal class OcrReviewViewModel @Inject constructor(host: AndroidHostTools, private val ocr: LocalOcr) : ViewModel() {
    private val fs = host.fs
    private val mutable = MutableStateFlow(OcrReviewState())
    val state = mutable.asStateFlow()
    private var job: Job? = null

    init { browse(".") }

    fun browse(path: String = mutable.value.folder) = run("OCR_FOLDER_UNAVAILABLE") {
        val entries = withContext(Dispatchers.IO) { fs.ocrDirectory(path) }
        mutable.value = mutable.value.copy(folder = path, entries = entries)
    }

    fun up() = browse(mutable.value.folder.substringBeforeLast('/', "."))
    fun engine(engine: String) { if (!mutable.value.busy) mutable.value = mutable.value.copy(engine = engine) }

    fun recognize(entry: OcrWorkspaceEntry) = run("OCR_INFERENCE_FAILED") {
        val engine = mutable.value.engine
        val start = TimeSource.Monotonic.markNow()
        val review = withContext(Dispatchers.IO) {
            val file = try { fs.resolveOcrImage(entry.path) } catch (e: Exception) {
                throw OcrEngineException("OCR_WORKSPACE_IMAGE_REQUIRED", e)
            }
            ocr.workspaceImage(file, engine) { bitmap, result ->
                OcrReview(entry.name, checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)),
                    result, start.elapsedNow().inWholeMilliseconds)
            }
        }
        mutable.value = mutable.value.copy(review = review)
    }

    fun select(index: Int) = editReview { if (index in it.edits.indices) it.copy(selected = index) else it }
    fun edit(index: Int, text: String) = editReview { review ->
        if (index !in review.edits.indices) review else review.copy(edits = review.edits.toMutableList().also { it[index] = text })
    }
    fun cancel() { job?.cancel() }
    fun clearReview() { mutable.value = mutable.value.copy(review = null, error = null) }

    private inline fun editReview(block: (OcrReview) -> OcrReview) {
        val current = mutable.value
        current.review?.let { mutable.value = current.copy(review = block(it)) }
    }

    private fun run(error: String, action: suspend () -> Unit) {
        if (mutable.value.busy) return
        mutable.value = mutable.value.copy(busy = true, error = null)
        job = viewModelScope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutable.value = mutable.value.copy(error = (e as? OcrEngineException)?.code ?: error) }
            finally { mutable.value = mutable.value.copy(busy = false) }
        }
    }
}
