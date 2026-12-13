package dev.aiharness.device

import android.content.Context
import android.graphics.Bitmap
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolInvoker
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

internal class DocScanTool(
    private val context: Context,
    private val fs: SafeFileSystem,
    files: FileOperations,
    private val broker: DocScanBroker,
    private val layer: PdfTextLayer,
    private val camera: ScanCamera,
    private val processor: DocumentImageProcessor = OpenCvDocumentImageProcessor(),
    private val decoder: ScanImageDecoder = AndroidScanImageDecoder,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    init { PDFBoxResourceLoader.init(context.applicationContext) }
    private val output = ScanPdfOutput(fs, files)
    private val chatRequired = "CHAT_UI_REQUIRED：请在当前手机对话界面使用文档扫描"

    val definition = ToolDefinition(
        ToolSchema("doc_scan", "用系统相机或工作区图片扫描文档。在聊天界面逐页调整四角和增强模式，完成后另存新 PDF 并返回 undo_token。提供 images 时不打开相机；否则 pages 为拍摄页数上限（1..20，默认1），可提前完成。OCR 默认开启，全部在设备端处理、不上传。",
            """{"type":"object","properties":{"destination":{"type":"string"},"images":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":20},"pages":{"type":"integer","minimum":1,"maximum":20},"enhance":{"enum":["original","color","gray","bw"]},"ocr":{"type":"boolean"}},"required":["destination"]}"""),
        false,
        executor = object : ToolExecutor {
            override suspend fun execute(argumentsJson: String) = ToolResult(chatRequired, true)
            override suspend fun executeWithContext(argumentsJson: String, invoker: ToolInvoker, context: ToolExecutionContext) =
                withContext(io) {
                    try { broker.run(context.sessionId) { compose(parse(argumentsJson)) } }
                    catch (e: CancellationException) { throw e }
                    catch (e: ScanAborted) { ToolResult(checkNotNull(e.message), isError = true, awaitUser = true) }
                    catch (e: Exception) { ToolResult(e.message ?: "文档扫描失败", true) }
                }
        },
        approvalLevel = { 1 },
        approvalSummary = { raw ->
            val args = ToolArguments.parseObject(raw)
            val input = if ("images" in args) "读取工作区图片，不打开相机" else "打开系统相机拍摄文档"
            "$input；在设备上调整并生成新 PDF，不覆盖现有文件、不上传。\n$raw"
        },
        preflight = { if (broker.uiAttached) null else ToolResult(chatRequired, true) },
    )

    private data class Options(val destination: File, val images: List<File>?, val limit: Int, val enhance: ScanEnhance, val ocr: Boolean)

    private fun parse(raw: String): Options {
        val args = ToolArguments.parseObject(raw)
        val dest = (args["destination"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        val images = args["images"]?.let { item ->
            require(item is JsonArray && item.size in 1..20) { "images 须为包含 1–20 个工作区图片路径的数组" }
            item.map {
                val path = (it as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                require(path.isNotBlank()) { "images 含无效路径" }
                fs.resolve(path).also { file ->
                    require(SafeFileSystem.contains(fs.workspace.canonicalFile, file) && file.isFile && file.canRead()) {
                        "SCAN_IMAGE_REQUIRED：images 仅接受可读的工作区图片文件"
                    }
                }
            }
        }
        val limit = images?.size ?: (args["pages"]?.let {
            (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull?.takeIf { n -> n in 1..20 }
                ?: error("pages 须为 1–20 的整数")
        } ?: 1)
        val enhance = when (args["enhance"]) {
            null, JsonPrimitive("color") -> ScanEnhance.COLOR
            JsonPrimitive("original") -> ScanEnhance.ORIGINAL
            JsonPrimitive("gray") -> ScanEnhance.GRAY
            JsonPrimitive("bw") -> ScanEnhance.BW
            else -> error("enhance 须为 original、color、gray 或 bw")
        }
        val ocr = args["ocr"]?.let { (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.booleanOrNull
            ?: error("ocr 须为布尔值") } ?: true
        return Options(output.destination(dest), images, limit, enhance, ocr)
    }

    private suspend fun DocScanBroker.Scan.compose(options: Options): ToolResult {
        val warnings = mutableListOf<Int>()
        var unsupported = 0
        var enhance = options.enhance
        PDDocument(MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir)).use { doc ->
            (if (options.ocr) layer.openFonts(doc) else null).use { fonts ->
                while (doc.numberOfPages < options.limit) {
                    checkActive()
                    val number = doc.numberOfPages + 1
                    val source = options.images?.get(number - 1)
                    val bitmap = if (source == null) cameraBitmap() else decoder.decode(source)
                    try {
                        currentCoroutineContext().ensureActive()
                        checkActive()
                        val detected = processor.detect(bitmap)?.takeIf { it.valid(bitmap.width, bitmap.height, .20) }
                        val initial = detected ?: ScanQuad.inset(bitmap.width, bitmap.height)
                        val choice = review(DocScanBroker.Request(sessionId, scanPreview(bitmap), bitmap.width, bitmap.height,
                            initial, detected == null, enhance, number, camera = source == null,
                            canNext = number < options.limit, canFinish = source == null || number == options.limit))
                        checkActive()
                        enhance = choice.enhance
                        if (choice.action == DocScanBroker.Action.RETAKE) {
                            check(source == null)
                            continue
                        }
                        require(choice.quad.valid(bitmap.width, bitmap.height)) { "SCAN_CORNERS_INVALID：扫描四角无效" }
                        check(when (choice.action) {
                            DocScanBroker.Action.NEXT -> number < options.limit
                            DocScanBroker.Action.FINISH -> source == null || number == options.limit
                            DocScanBroker.Action.RETAKE -> false
                        })
                        val corrected = processor.process(bitmap, choice.quad, enhance)
                        try {
                            currentCoroutineContext().ensureActive()
                            checkActive()
                            val page = addScanImage(doc, corrected, enhance)
                            if (fonts != null) {
                                val lines = try { layer.recognize(corrected) }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { warnings += number; emptyList() }
                                unsupported += layer.append(doc, page, fonts, lines, corrected.width, corrected.height).unsupported
                            }
                        } finally { if (corrected !== bitmap) corrected.recycle() }
                        if (choice.action == DocScanBroker.Action.FINISH) break
                    } finally { bitmap.recycle() }
                }
                fonts?.finish()
                val report = buildString {
                    append("pages=${doc.numberOfPages}\nocr=${options.ocr}\nunsupported_characters=$unsupported")
                    if (fonts?.fileLimitReached == true) append("\nfont_fallback_file_limit=${SystemScanFonts.MAX_FONT_FILES}")
                    if (warnings.isNotEmpty()) append("\nocr_failed_pages=${warnings.joinToString(",")}（识别失败，扫描图像已保留）")
                    if (unsupported > 0) append("\n部分字符缺少可嵌入字体，已省略。")
                }
                return output.save(doc, options.destination, report) { commit -> publish(commit) }
            }
        }
    }

    private suspend fun DocScanBroker.Scan.cameraBitmap(): Bitmap {
        val directory = File(context.cacheDir, "outgoing").apply { mkdirs() }
        val photo = File.createTempFile("doc-scan-", ".jpg", directory)
        try {
            capture { camera.capture(photo) }
            checkActive()
            return decoder.decode(photo)
        } finally { photo.delete() }
    }

}
