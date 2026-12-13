package dev.aiharness.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal class LocalChatAttachments @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val parser: LocalDocumentParser,
    private val ocr: Lazy<LocalOcr>,
) {
    suspend fun analyze(path: String, isImage: Boolean): String? = onIoOrNull {
        withSnapshot(path) { file ->
            val text = when {
                isImage -> {
                    val bitmap = decodeOcrImage(file)
                    try {
                        currentCoroutineContext().ensureActive()
                        ocr.get().bitmap(bitmap, "mlkit").text
                    } finally {
                        bitmap.recycle()
                    }
                }
                file.extension.equals("pdf", ignoreCase = true) -> extractPdf(file)
                else -> runInterruptible { parser.parse(file) }
            }.trim()
            val clipped = text.take(MAX_TEXT_CHARS).let {
                if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it
            }
            clipped.takeIf { it.isNotBlank() }
        }
    }

    /** Keep prepared images alive until generation (including native cancellation) completes. */
    suspend fun <T> withVisionImages(paths: List<String>, consume: suspend (List<String>?) -> T): T {
        val prepared = mutableListOf<File>()
        try {
            val images = onIoOrNull {
                require(paths.size in 1..MAX_IMAGES)
                for (path in paths) {
                    withSnapshot(path) { source ->
                        val target = File.createTempFile("chat-vision-", ".jpg", context.cacheDir)
                        prepared += target
                        writeVisionImage(source, target)
                        currentCoroutineContext().ensureActive()
                    }
                }
                prepared.map { it.absolutePath }
            }
            return consume(images)
        } finally {
            if (prepared.isNotEmpty()) withContext(NonCancellable + Dispatchers.IO) {
                prepared.forEach { it.delete() }
            }
        }
    }

    private suspend fun extractPdf(file: File): String {
        val pageCount = runInterruptible {
            PDFBoxResourceLoader.init(context)
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                require(!doc.isEncrypted && doc.numberOfPages > 0)
                doc.numberOfPages
            }
        }
        return try {
            val pages = "1-${minOf(pageCount, MAX_PDF_TEXT_PAGES)}"
            runInterruptible { parser.parse(file, pages) }
        } catch (e: DocumentNotIndexable) {
            if (e.reason != "no_text") throw e
            val pages = "1-${minOf(pageCount, MAX_PDF_OCR_PAGES)}"
            parser.routedOcr(file, pages, "mlkit", ocr.get()) { _, _ -> }
        }
    }

    private fun writeVisionImage(source: File, target: File) {
        // The local decoder applies EXIF orientation and rejects oversized source dimensions.
        val decoded = decodeOcrImage(source)
        try {
            val scaled = decoded.scaledForOcr(VISION_EDGE)
            try {
                val rgb = if (scaled.hasAlpha()) {
                    Bitmap.createBitmap(scaled.width, scaled.height, Bitmap.Config.ARGB_8888)
                } else scaled
                try {
                    if (rgb !== scaled) {
                        rgb.eraseColor(Color.WHITE)
                        Canvas(rgb).drawBitmap(scaled, null, Rect(0, 0, rgb.width, rgb.height), null)
                    }
                    target.outputStream().use { check(rgb.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                    require(target.length() in 1..MAX_VISION_BYTES)
                } finally {
                    if (rgb !== scaled) rgb.recycle()
                }
            } finally {
                if (scaled !== decoded) scaled.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }

    private suspend fun <T> withSnapshot(path: String, consume: suspend (File) -> T): T {
        val input = File(path)
        require(input.isAbsolute && importName.matches(input.name))
        val cache = context.cacheDir
        val files = context.filesDir
        val cacheBase = trustedBase(cache)
        val filesBase = trustedBase(files)
        // Match the importer path before opening anything, including equivalent Android app-directory spellings.
        val (base, components) = when (input.parentFile) {
            File(cache, "chat-attachments"), File(cacheBase, "chat-attachments") ->
                cacheBase to listOf("chat-attachments")
            File(files, "agent-files/chat-media"), File(filesBase, "agent-files/chat-media") ->
                filesBase to listOf("agent-files", "chat-media")
            else -> throw IllegalArgumentException("附件不在聊天导入目录中")
        }
        val suffix = input.extension.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ".tmp"
        val snapshot = File.createTempFile("chat-analysis-", suffix, cache)
        try {
            val job = currentCoroutineContext()
            ParcelFileDescriptor.AutoCloseInputStream(openImported(base, components, input.name)).use { stream ->
                val stat = Os.fstat(stream.fd)
                require(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L && stat.st_size in 1..MAX_INPUT_BYTES)
                snapshot.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        job.ensureActive()
                        val count = stream.read(buffer)
                        if (count == -1) break
                        copied += count
                        require(copied <= stat.st_size)
                        output.write(buffer, 0, count)
                    }
                    require(copied == stat.st_size)
                }
                val after = Os.fstat(stream.fd)
                require(after.st_size == stat.st_size && after.st_mtime == stat.st_mtime)
            }
            job.ensureActive()
            return consume(snapshot)
        } finally {
            snapshot.delete()
        }
    }

    // Allow system aliases above cacheDir/filesDir while leaving their final component for O_NOFOLLOW.
    private fun trustedBase(directory: File): File = File(checkNotNull(directory.parentFile).canonicalFile, directory.name)

    private fun openImported(base: File, components: List<String>, name: String): ParcelFileDescriptor =
        openDirectory(base.path).use { baseFd ->
            // Anchor each open in its directory FD so a concurrent rename cannot redirect it via a link.
            fun openChild(dir: ParcelFileDescriptor, index: Int): ParcelFileDescriptor {
                val prefix = "/proc/self/fd/${dir.fd}"
                if (index == components.size) return openNoFollow("$prefix/$name")
                return openDirectory("$prefix/${components[index]}").use { openChild(it, index + 1) }
            }
            openChild(baseFd, 0)
        }

    private fun openDirectory(path: String): ParcelFileDescriptor {
        val dir = openNoFollow(path)
        try {
            require(OsConstants.S_ISDIR(Os.fstat(dir.fileDescriptor).st_mode))
            return dir
        } catch (e: Exception) {
            dir.close()
            throw e
        }
    }

    private fun openNoFollow(path: String): ParcelFileDescriptor {
        val flags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC or OsConstants.O_NONBLOCK
        val fd = Os.open(path, flags, 0)
        return try { ParcelFileDescriptor.dup(fd) } finally { Os.close(fd) }
    }

    private suspend fun <T> onIoOrNull(block: suspend () -> T): T? = withContext(Dispatchers.IO) {
        try {
            block().also { currentCoroutineContext().ensureActive() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    private companion object {
        // The importer previously used epoch milliseconds and now uses a UUID.
        val importName = Regex("chat-att-(?:[0-9]{13}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})-[A-Za-z0-9._\\u4e00-\\u9fa5-]{1,100}")
        const val MAX_INPUT_BYTES = 20L * 1024 * 1024
        const val MAX_TEXT_CHARS = 6_000
        const val MAX_PDF_TEXT_PAGES = 8
        const val MAX_PDF_OCR_PAGES = 2
        const val MAX_IMAGES = 4
        const val VISION_EDGE = 1536
        const val MAX_VISION_BYTES = 8L * 1024 * 1024
    }
}
