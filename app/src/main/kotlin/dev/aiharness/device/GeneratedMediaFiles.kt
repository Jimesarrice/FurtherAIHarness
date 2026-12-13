package dev.aiharness.device

import android.graphics.BitmapFactory
import android.util.Base64InputStream
import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class GeneratedMediaFiles(private val root: File) {
    fun write(taskId: String, index: Int, source: String): JsonObject {
        val encoded = if (source.startsWith("data:image/")) {
            require(source.substringBefore(',').endsWith(";base64")) { "不支持的内联图片编码" }
            source.substringAfter(',', "")
        } else source
        require(encoded.length in 4..MAX_ENCODED_IMAGE) { "内联图片内容为空或超过大小限制" }
        ensureRoot()
        val pending = File.createTempFile("inline-", ".part", root)
        try {
            pending.outputStream().use { output ->
                // Bound decoded bytes separately and never persist the response JSON.
                Base64InputStream(ByteArrayInputStream(encoded.toByteArray(Charsets.US_ASCII)), Base64.DEFAULT).use { input ->
                    val buffer = ByteArray(32_768)
                    var count = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        count += n
                        require(count <= MAX_IMAGE_BYTES) { "内联图片超过大小限制" }
                        output.write(buffer, 0, n)
                    }
                }
            }
            return finish(taskId, index, pending, video = false)
        } finally {
            pending.delete()
        }
    }

    fun createDownload(): File {
        ensureRoot()
        return File.createTempFile("download-", ".part", root)
    }

    fun finish(taskId: String, index: Int, pending: File, video: Boolean): JsonObject {
        val format = if (video) videoFormat(pending) else imageFormat(pending)
        val target = File(root, "${UUID.randomUUID()}.${format.first}")
        Files.move(pending.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return buildJsonObject {
            put("id", taskId)
            put("index", index)
            put("path", target.absolutePath)
            put("bytes", target.length())
            put("mime", format.second)
        }
    }

    private fun ensureRoot() {
        check(root.isDirectory || root.mkdirs()) { "无法创建媒体文件目录" }
        check(root.canonicalFile == root.absoluteFile) { "媒体文件目录发生变化" }
    }

    private fun imageFormat(file: File): Pair<String, String> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= 64_000_000) {
            "供应商返回的图片无法解码或尺寸超限"
        }
        val mime = bounds.outMimeType
        val extension = when (mime) {
            "image/png" -> "png"
            "image/jpeg" -> "jpeg"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp", "image/x-ms-bmp" -> "bmp"
            else -> error("供应商返回的图片格式不支持预览")
        }
        return extension to if (extension == "bmp") "image/bmp" else checkNotNull(mime)
    }

    private fun videoFormat(file: File): Pair<String, String> {
        val header = ByteArray(64)
        val size = file.inputStream().use { it.read(header) }
        val type = header.toString(Charsets.ISO_8859_1)
        return when {
            size >= 12 && type.startsWith("ftyp", 4) -> when {
                type.startsWith("qt  ", 8) -> "mov" to "video/quicktime"
                type.startsWith("3gp", 8) -> "3gp" to "video/3gpp"
                else -> "mp4" to "video/mp4"
            }
            size >= 12 && type.startsWith("RIFF") && type.startsWith("AVI ", 8) -> "avi" to "video/x-msvideo"
            size >= 4 && header[0] == 0x1a.toByte() && header[1] == 0x45.toByte() && header[2] == 0xdf.toByte() && header[3] == 0xa3.toByte() ->
                if ("webm" in type) "webm" to "video/webm" else "mkv" to "video/x-matroska"
            else -> error("供应商下载结果不是支持的视频格式")
        }
    }

    private companion object {
        const val MAX_IMAGE_BYTES = 16 * 1024 * 1024L
        const val MAX_ENCODED_IMAGE = 23 * 1024 * 1024
    }
}
