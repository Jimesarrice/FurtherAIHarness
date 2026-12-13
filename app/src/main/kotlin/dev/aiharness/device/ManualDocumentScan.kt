package dev.aiharness.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class CapturedScanPage(val image: File, val enhance: ScanEnhance, val thumbnail: ByteArray)
internal data class SavedScan(val file: File, val searchablePages: Int, val totalPages: Int, val partialText: Boolean)

/** Direct user-initiated scan. The caller owns the scratch directory until its jobs finish. */
internal class ManualDocumentScan @Inject constructor(
    @ApplicationContext private val context: Context,
    capabilities: CapabilityBroker,
) {
    private val camera = SystemScanCamera(context, capabilities)
    private val processor = OpenCvDocumentImageProcessor()
    private val layer = PdfTextLayer(MlKitPageTextRecognizer(), SystemScanFonts())

    fun scratchDirectory(): File {
        val outgoing = File(context.cacheDir, "outgoing").apply { mkdirs() }
        return Files.createTempDirectory(outgoing.toPath(), "scan-").toFile()
    }

    suspend fun capture(
        scratch: File,
        page: Int,
        enhance: ScanEnhance,
        review: suspend (DocScanBroker.Request) -> DocScanBroker.Choice?,
    ): CapturedScanPage? = withContext(Dispatchers.IO) {
        val photo = File.createTempFile("capture-", ".jpg", scratch)
        try {
            while (true) {
                camera.capture(photo)
                val bitmap = AndroidScanImageDecoder.decode(photo)
                try {
                    val detected = processor.detect(bitmap)?.takeIf { it.valid(bitmap.width, bitmap.height, .20) }
                    val choice = review(DocScanBroker.Request(
                        "", scanPreview(bitmap), bitmap.width, bitmap.height,
                        detected ?: ScanQuad.inset(bitmap.width, bitmap.height), detected == null,
                        enhance, page, camera = true, canNext = false, canFinish = true,
                    )) ?: return@withContext null
                    if (choice.action == DocScanBroker.Action.RETAKE) {
                        photo.writeBytes(byteArrayOf())
                        continue
                    }
                    ensureActive()
                    val corrected = processor.process(bitmap, choice.quad, choice.enhance)
                    try {
                        val image = File.createTempFile("page-", ".png", scratch)
                        try {
                            image.outputStream().use { check(corrected.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                            return@withContext CapturedScanPage(image, choice.enhance, scanPreview(corrected, maxEdge = 192))
                        } catch (t: Throwable) { image.delete(); throw t }
                    } finally { if (corrected !== bitmap) corrected.recycle() }
                } finally { bitmap.recycle() }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } finally { photo.delete() }
    }

    suspend fun save(pages: List<CapturedScanPage>): SavedScan = withContext(Dispatchers.IO) {
        require(pages.isNotEmpty())
        PDFBoxResourceLoader.init(context.applicationContext)
        val tmp = File.createTempFile("scan-export-", ".tmp", context.cacheDir)
        try {
            var searchable = 0
            var partial = false
            PDDocument(MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir)).use { document ->
                layer.openFonts(document).use { fonts ->
                    for (source in pages) {
                        ensureActive()
                        val bitmap = checkNotNull(BitmapFactory.decodeFile(source.image.path))
                        try {
                            val page = addScanImage(document, bitmap, source.enhance, fixedA4 = true)
                            val lines = try { layer.recognize(bitmap) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { emptyList() }
                            ensureActive()
                            val result = layer.append(document, page, fonts, lines, bitmap.width, bitmap.height)
                            if (result.lines > 0) searchable++
                            partial = partial || result.unsupported > 0
                        } finally { bitmap.recycle() }
                    }
                    fonts.finish()
                    document.save(tmp)
                }
            }
            require(tmp.length() <= 80L * 1024 * 1024)
            val destination = File(context.filesDir, "agent-files").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
            val file = File(destination, "Scan-$stamp-${UUID.randomUUID().toString().take(8)}.pdf")
            currentCoroutineContext().ensureActive()
            Files.move(tmp.toPath(), file.toPath())
            SavedScan(file, searchable, pages.size, partial)
        } finally { tmp.delete() }
    }
}
