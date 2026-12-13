package dev.aiharness.feature.workspace

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * 资料库文件导入的文本抽取（B17b）。
 *
 * 支持：txt/md 直读 UTF-8；docx 解压 word/document.xml 去标签；pdf 用 pdfbox-android 抽文本。
 * 上限 20MB，避免一次性读入超大文件撑爆内存；不支持的类型显式报错，不静默导入空内容。
 */
object FileTextExtractor {

    const val MAX_BYTES = 20 * 1024 * 1024

    fun extensionOf(fileName: String?): String =
        fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()

    fun extract(context: Context, fileName: String?, bytes: ByteArray): String {
        require(bytes.size <= MAX_BYTES) { "文件超过 20MB" }
        return when (extensionOf(fileName)) {
            "md", "markdown", "txt", "text" -> bytes.toString(Charsets.UTF_8)
            "docx" -> DocxTextExtractor.extract(bytes)
            "pdf" -> extractPdf(context, bytes)
            else -> error("不支持的文件类型：${fileName ?: "未知"}")
        }
    }

    private fun extractPdf(context: Context, bytes: ByteArray): String {
        PDFBoxResourceLoader.init(context.applicationContext)
        return PDDocument.load(bytes).use { document ->
            PDFTextStripper().getText(document).trim().also { require(it.isNotBlank()) { "PDF_NO_TEXT_LAYER：PDF没有可抽取的有效文本，可能为扫描件；请用doc_parse的ocr=true并指定pages进行本地OCR" } }
        }
    }
}

/** DOCX → 纯文本：按段落保留换行，制表/换行标签还原，其余标签剥离。 */
object DocxTextExtractor {

    fun extract(bytes: ByteArray): String {
        val xml = readDocumentXml(bytes)
        val withBreaks = xml
            .replace(Regex("<w:tab[^>]*/>"), "\t")
            .replace(Regex("<w:br[^>]*/>"), "\n")
            .replace(Regex("</w:p>"), "\n")
            .replace(Regex("<[^>]+>"), "")
        return unescapeXml(withBreaks).trim()
    }

    private fun readDocumentXml(bytes: ByteArray): String {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == "word/document.xml") {
                    return zip.readBytes().toString(Charsets.UTF_8)
                }
                entry = zip.nextEntry
            }
        }
        error("DOCX 缺少 word/document.xml")
    }

    private fun unescapeXml(value: String): String = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}
