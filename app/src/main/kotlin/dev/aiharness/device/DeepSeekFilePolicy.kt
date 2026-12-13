package dev.aiharness.device

import java.io.File
import java.util.Locale

/**
 * DeepSeek Files/OCR 的本地文件策略（纯函数，JVM 可测）。
 *
 * 官方限制：图片 64 MiB、PDF/Word/PPT 100 MiB、文本/表格/电子书 32 MiB；
 * 文档解析需 `text_recognition` 或 `rich_layout_recognition`，纯文本/表格走 `user_data`。
 */
object DeepSeekFilePolicy {

    const val PURPOSE_TEXT = "text_recognition"
    const val PURPOSE_RICH = "rich_layout_recognition"
    const val PURPOSE_USER_DATA = "user_data"

    private val documentExt = setOf("pdf", "doc", "docx", "ppt", "pptx")
    private val imageExt = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "tiff")
    private val userDataExt = setOf(
        "txt", "md", "csv", "json", "xlsx", "xls", "epub", "mobi",
        "kt", "kts", "java", "py", "js", "ts", "html", "xml", "yaml", "yml",
    )

    fun extensionOf(path: String): String =
        File(path).name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    fun isDocument(path: String): Boolean = extensionOf(path) in documentExt

    fun isImage(path: String): Boolean = extensionOf(path) in imageExt

    fun isUserData(path: String): Boolean = extensionOf(path) in userDataExt

    fun purposeForOcr(path: String, richLayout: Boolean): String {
        require(isDocument(path) || isImage(path)) {
            "OCR 仅支持 PDF、Word、PowerPoint 与图片"
        }
        return if (richLayout) PURPOSE_RICH else PURPOSE_TEXT
    }

    fun purposeForAnalyze(path: String, richLayout: Boolean): String = when {
        isDocument(path) -> if (richLayout) PURPOSE_RICH else PURPOSE_TEXT
        isImage(path) || isUserData(path) -> PURPOSE_USER_DATA
        else -> error("不支持的文件类型：${extensionOf(path).ifBlank { File(path).name }}")
    }

    fun maxBytes(path: String): Long = when {
        isImage(path) -> 64L * 1024 * 1024
        isDocument(path) -> 100L * 1024 * 1024
        else -> 32L * 1024 * 1024
    }

    fun validate(path: String): File {
        val file = File(path)
        require(file.isFile && file.canRead()) { "文件不存在或不可读：$path" }
        require(file.length() <= maxBytes(path)) {
            "文件过大：${formatSize(file.length())}（上限 ${formatSize(maxBytes(path))}）"
        }
        return file
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.0f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
