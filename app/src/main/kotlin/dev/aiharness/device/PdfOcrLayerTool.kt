package dev.aiharness.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class ScanPdfOutput(private val fs: SafeFileSystem, private val files: FileOperations) {
    fun destination(path: String): File {
        require(path.isNotBlank()) { "缺少 destination" }
        return fs.mutable(path).also {
            require(it.extension.equals("pdf", true) && !it.exists()) { "destination 须为不存在的 .pdf 文件" }
            require(it.parentFile?.isDirectory == true) { "输出父目录须存在" }
        }
    }

    suspend fun save(
        doc: PDDocument, destination: File, report: String,
        publish: (() -> ToolResult) -> ToolResult = { it() },
    ): ToolResult {
        val tmp = File.createTempFile(".scan-pdf-", ".tmp", destination.parentFile)
        try {
            doc.save(tmp)
            require(tmp.length() <= 80L * 1024 * 1024) { "PDF_OUTPUT_TOO_LARGE：输出超过80MiB" }
            val job = currentCoroutineContext()
            return publish {
                job.ensureActive()
                Files.move(tmp.toPath(), fs.mutable(destination.path).toPath())
                try {
                    ToolResult("已生成PDF path=${destination.path}\n$report\nundo_token=${files.recordCreated(destination.path)}", media = listOf(dev.aiharness.core.engine.ChatMedia(destination.path, "application/pdf")))
                } catch (e: Exception) {
                    destination.delete()
                    throw e
                }
            }
        } finally { tmp.delete() }
    }
}

internal fun interface ScanPdfRenderer { fun open(file: File): ScanPdfPages }
internal interface ScanPdfPages : Closeable { fun render(index: Int): Bitmap }

private val androidPdfRenderer = ScanPdfRenderer { file ->
    val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    val renderer = try { PdfRenderer(descriptor) } catch (t: Throwable) { descriptor.close(); throw t }
    object : ScanPdfPages {
        override fun render(index: Int): Bitmap = renderer.openPage(index).use { page ->
            val factor = 2000.0 / maxOf(page.width, page.height)
            val bitmap = Bitmap.createBitmap((page.width * factor).roundToInt().coerceAtLeast(1),
                (page.height * factor).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            } catch (t: Throwable) { bitmap.recycle(); throw t }
        }
        override fun close() = renderer.close()
    }
}

internal class PdfOcrLayerTool(
    private val context: Context,
    private val fs: SafeFileSystem,
    files: FileOperations,
    private val layer: PdfTextLayer,
    private val renderer: ScanPdfRenderer = androidPdfRenderer,
) {
    init { PDFBoxResourceLoader.init(context.applicationContext) }
    private val output = ScanPdfOutput(fs, files)
    val definition = ToolDefinition(
        ToolSchema("pdf_ocr_layer", "设备上为 PDF 添加不可见可搜索 OCR 文字层；已可抽取文字的页跳过；pages 从 1 起（如 1-3,5，单次最多 50 页）；另存到新 .pdf，原件不动、不上传，返回 undo_token。",
            """{"type":"object","properties":{"path":{"type":"string"},"destination":{"type":"string"},"pages":{"type":"string"}},"required":["path","destination"]}"""),
        false, false, ToolExecutor { raw ->
            try {
                withContext(Dispatchers.IO) {
                    val args = ToolArguments.parseObject(raw)
                    val source = fs.resolve(args.s("path"))
                    require(source.isFile && source.canRead() && source.extension.equals("pdf", true)) { "PDF_PATH_REQUIRED：path 须为可读的 PDF 文件" }
                    val destination = output.destination(args.s("destination"))
                    addLayer(source, destination, args.s("pages"))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: InvalidPasswordException) { ToolResult("PDF_ENCRYPTED：不处理加密PDF", true) }
            catch (e: Exception) { ToolResult(e.message ?: "PDF OCR 失败", true) }
        },
        approvalLevel = { 1 },
        approvalSummary = { "为 PDF 在设备上添加 OCR 文字层并另存新文件；不覆盖、不上传。\n$it" },
    )

    private suspend fun addLayer(source: File, destination: File, pages: String): ToolResult =
        PDDocument.load(source, MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir)).use { document ->
            require(!document.isEncrypted) { "PDF_ENCRYPTED：不处理加密PDF" }
            val selected = PdfPages.select(pages, document.numberOfPages, 50)
            val stripper = PDFTextStripper()
            val pending = selected.filter { number ->
                currentCoroutineContext().ensureActive()
                stripper.startPage = number
                stripper.endPage = number
                stripper.getText(document).isBlank()
            }
            val updated = mutableListOf<Int>()
            val empty = mutableListOf<Int>()
            var unsupported = 0
            layer.openFonts(document).use { fonts ->
                if (pending.isNotEmpty()) renderer.open(source).use { images ->
                    for (number in pending) {
                        currentCoroutineContext().ensureActive()
                        val bitmap = images.render(number - 1)
                        try {
                            val result = layer.append(document, document.getPage(number - 1), fonts,
                                layer.recognize(bitmap), bitmap.width, bitmap.height)
                            unsupported += result.unsupported
                            (if (result.lines > 0) updated else empty).add(number)
                        } finally { bitmap.recycle() }
                    }
                }
                fonts.finish()
                output.save(document, destination, "pages=${document.numberOfPages}\nocr_pages=${updated.joinToString(",")}" +
                    "\nskipped_existing_text_pages=${(selected - pending.toSet()).joinToString(",")}" +
                    "\nno_added_text_pages=${empty.joinToString(",")}\nunsupported_characters=$unsupported" +
                    (if (fonts.fileLimitReached) "\nfont_fallback_file_limit=${SystemScanFonts.MAX_FONT_FILES}" else "") +
                    if (unsupported > 0) "\n部分字符缺少可嵌入字体，已省略；未上传。" else "")
            }
        }
}
