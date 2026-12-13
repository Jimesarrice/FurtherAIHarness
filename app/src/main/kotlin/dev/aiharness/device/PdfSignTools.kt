package dev.aiharness.device

import android.content.Context
import android.util.Base64
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import dev.aiharness.agent.*
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.engine.ToolSchema
import java.io.ByteArrayOutputStream
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** Bridge between pdf_sign and the signature pad dialog. The saved signature is kept only in the Keystore-backed vault. */
@Singleton
class PdfSignBroker @Inject constructor(private val vault: SecretVault) {
    /** x, y, width in PDF points (origin bottom-left); height follows the image aspect ratio. */
    class Placement(val png: ByteArray, val x: Float, val y: Float, val width: Float, val save: Boolean)

    class Request internal constructor(
        val id: String,
        val sessionId: String,
        val path: String,
        val page: Int,
        internal val bounds: PdfSignPageBounds,
        val hasSaved: Boolean,
    ) {
        internal val answer = CompletableDeferred<Placement?>()
    }

    private val lock = Mutex()
    private val uiLock = Any()
    private var attachedSession: String? = null
    private val current = MutableStateFlow<Request?>(null)
    val request = current.asStateFlow()
    val uiAttached: Boolean get() = synchronized(uiLock) { attachedSession != null }

    internal fun attachUi(sessionId: String) = synchronized(uiLock) {
        attachedSession = sessionId
        current.value?.takeIf { it.sessionId != sessionId }?.answer?.complete(null)
    }

    internal fun detachUi(sessionId: String) = synchronized(uiLock) {
        if (attachedSession == sessionId) {
            attachedSession = null
            current.value?.answer?.complete(null)
        }
    }

    suspend fun savedSignature(): ByteArray? = withContext(Dispatchers.IO) {
        try {
            vault.get(KEY)?.let { Base64.decode(it, Base64.NO_WRAP) }?.takeIf { it.size in 1..MAX_PNG }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun saveSignature(png: ByteArray) = vault.put(KEY, Base64.encodeToString(png, Base64.NO_WRAP))
    suspend fun deleteSaved() = vault.delete(KEY)

    internal suspend fun ask(sessionId: String, path: String, page: Int, bounds: PdfSignPageBounds): Placement? {
        fun checkUi() = check(attachedSession == sessionId) {
            "CHAT_UI_REQUIRED：请保持手机对话界面开启后重试；没有自动签名"
        }
        synchronized(uiLock) { checkUi() }
        check(lock.tryLock()) { "已有一份签名等待确认，请先完成或取消" }
        try {
            val pending = Request(UUID.randomUUID().toString(), sessionId, path, page, bounds, savedSignature() != null)
            synchronized(uiLock) {
                checkUi()
                current.value = pending
            }
            return withTimeoutOrNull(5 * 60_000L) { pending.answer.await() }
        } finally {
            current.value = null
            lock.unlock()
        }
    }

    fun respond(id: String, placement: Placement?) {
        current.value?.takeIf { it.id == id }?.answer?.complete(placement)
    }

    companion object {
        const val KEY = "pdf_signature_default"
        const val MAX_PNG = 512 * 1024
        internal const val MIN_WIDTH = 20f
        internal const val MAX_WIDTH = 400f
    }
}

/** User-space bounds of the unrotated media box. Android's renderer may show a smaller crop box. */
internal data class PdfSignPageBounds(
    val left: Float,
    val bottom: Float,
    val right: Float,
    val top: Float,
    val cropMatchesMedia: Boolean,
) {
    val width: Float get() = right - left
    val height: Float get() = top - bottom
}

/** Visual (image) signature stamp: the user draws and places it on screen, the original is backed up. Not a cryptographic signature. */
class PdfSignTools(context: Context, private val fs: SafeFileSystem, private val files: FileOperations, private val broker: PdfSignBroker) {
    init { PDFBoxResourceLoader.init(context.applicationContext) }

    val definition = ToolDefinition(
        ToolSchema("pdf_sign", DESCRIPTION, PARAMS), false,
        executor = object : ToolExecutor {
            override suspend fun execute(argumentsJson: String) = ToolResult("pdf_sign 须在手机对话界面内使用。", true)
            override suspend fun executeWithContext(argumentsJson: String, invoker: ToolInvoker, context: ToolExecutionContext): ToolResult =
                withContext(Dispatchers.IO) {
                    try {
                        sign(Json.parseToJsonElement(argumentsJson).jsonObject, context)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ToolResult(e.message ?: "签名失败", true)
                    }
                }
        },
        approvalLevel = { 2 },
        approvalSummary = { raw ->
            runCatching {
                val a = Json.parseToJsonElement(raw).jsonObject
                "在 ${fs.resolve(a.s("path")).path} 第 ${a["page"]} 页盖上你手写的签名图片（可视签名，不是数字证书签名）；下一步在签名板手写并拖放确认位置，原文件自动备份"
            }.getOrDefault(raw)
        },
    )

    private suspend fun sign(a: JsonObject, ctx: ToolExecutionContext): ToolResult {
        val file = fs.mutable(a.s("path"))
        require(file.isFile && file.extension.equals("pdf", true)) { "仅支持已存在的 .pdf 文件：${file.path}" }
        require(file.length() in 1..PdfEditTools.MAX_BYTES) { "PDF 为空或超过 40MiB" }
        require(ctx.sessionId.isNotBlank()) { "请在手机对话中使用 pdf_sign" }
        val number = (a["page"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: error("缺少 page（从 1 起）")
        val originalHash = FileOperations.hash(file)
        val bounds = try {
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                require(!doc.isEncrypted) { "不处理加密 PDF" }
                require(number in 1..doc.numberOfPages) { "page 须在 1..${doc.numberOfPages}" }
                val page = doc.getPage(number - 1)
                require(page.rotation % 360 == 0) { "暂不支持旋转页面的签名" }
                val box = page.mediaBox
                val crop = page.cropBox
                PdfSignPageBounds(
                    box.lowerLeftX, box.lowerLeftY, box.upperRightX, box.upperRightY,
                    crop.lowerLeftX == box.lowerLeftX && crop.lowerLeftY == box.lowerLeftY &&
                        crop.upperRightX == box.upperRightX && crop.upperRightY == box.upperRightY,
                )
            }
        } catch (_: InvalidPasswordException) {
            error("不处理加密 PDF")
        }
        val placement = broker.ask(ctx.sessionId, file.path, number, bounds)
            ?: return ToolResult("用户未完成签名，文件未修改。不要重复发起，等用户再次提出。", isError = true, awaitUser = true)
        require(placement.png.size in 1..PdfSignBroker.MAX_PNG) { "签名图为空或过大" }
        fun checkOriginal() = require(FileOperations.hash(file) == originalHash) { "PDF 在签名期间已变更，请重新预览后签名" }
        checkOriginal()
        val out = ByteArrayOutputStream()
        PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
            val page = doc.getPage(number - 1)
            val image = PDImageXObject.createFromByteArray(doc, placement.png, "signature")
            require(image.width > 0 && image.height > 0) { "签名图无法解析" }
            val width = placement.width
            val height = width * (image.height.toFloat() / image.width)
            require(width in PdfSignBroker.MIN_WIDTH..PdfSignBroker.MAX_WIDTH &&
                placement.x in bounds.left..(bounds.right - width) &&
                placement.y in bounds.bottom..(bounds.top - height)) { "签名位置须完全在页面内" }
            PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { s ->
                s.drawImage(image, placement.x, placement.y, width, height)
            }
            doc.save(out)
        }
        checkOriginal()
        currentCoroutineContext().ensureActive()
        val token = files.overwriteBytes(file.path, out.toByteArray())
        val saved = if (placement.save) {
            try {
                broker.saveSignature(placement.png)
                "，并已加密保存供下次使用"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "，但未能将签名保存到加密保管库"
            }
        } else ""
        return ToolResult("已在第 $number 页盖上签名（可视签名）$saved\n路径 ${file.path}\nundo_token=$token", media = listOf(dev.aiharness.core.engine.ChatMedia(file.path, "application/pdf")))
    }

    companion object {
        private const val DESCRIPTION = "在已有 PDF 的指定页盖上用户手写的签名图片：打开签名板让用户手写（或使用已加密保存的签名）、拖放到页面上预览并确认后才写入。这是可视签名，不是数字证书签名，不保留原有数字签名的有效性。原地修改，自动备份并返回 undo_token。需 L2 审批；用户取消则文件不变。"
        private const val PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"page":{"type":"integer"}},"required":["path","page"],"additionalProperties":false}"""
    }
}
