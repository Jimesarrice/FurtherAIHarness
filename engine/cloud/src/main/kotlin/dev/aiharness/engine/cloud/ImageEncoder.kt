package dev.aiharness.engine.cloud

import java.io.File
import java.util.Base64

/**
 * 图片编码（计划书 §4.5、03 分册 §3 / 04 分册 §3，R6 多模态核心）。
 *
 * 纯 JVM：bytes → base64 / data URL，magic bytes 检测媒体类型，≤5MB 守卫（04 分册 §3 单图上限）。
 * 两种线上形态：
 * - OpenAI `image_url.url` = **data URL**（`data:image/png;base64,...`）；
 * - Anthropic `image.source` = **裸 base64** + 独立 `media_type` 字段。
 *
 * 拍照/压缩（长边 ≤2048 JPEG q80）属 Android UI 层（Photo Picker/CameraX），不在本模块；
 * 本模块只负责把已有图片字节编码为线上形态。能力档案 vision 门控由调用方（agent）发送前校验。
 */
data class EncodedImage(
    val mediaType: String,
    /** 裸 base64（Anthropic source.data 用）。 */
    val base64: String,
    /** data URL（OpenAI image_url.url 用）。 */
    val dataUrl: String,
    val byteSize: Int,
)

object ImageEncoder {

    /** 单图上限 5MB（04 分册 §3，base64 前的原始字节）。 */
    const val MAX_BYTES: Int = 5 * 1024 * 1024

    /** 从文件读取并编码；超 5MB 或未知格式抛 IllegalArgumentException（适配器归一为 INVALID_REQUEST）。 */
    fun fromFile(path: String): EncodedImage {
        val file = File(path)
        if (!file.isFile) throw IllegalArgumentException("图片文件不存在：$path")
        val bytes = file.readBytes()
        return encode(bytes)
    }

    /** 编码字节为线上形态（纯函数，可离线单测）。 */
    fun encode(bytes: ByteArray): EncodedImage {
        if (bytes.size > MAX_BYTES) {
            throw IllegalArgumentException("图片超 5MB 上限：${bytes.size} 字节")
        }
        val mediaType = detectMediaType(bytes)
        val b64 = Base64.getEncoder().encodeToString(bytes)
        return EncodedImage(mediaType, b64, "data:$mediaType;base64,$b64", bytes.size)
    }

    /** magic bytes 检测媒体类型；未知格式抛 IllegalArgumentException（不臆造类型）。 */
    fun detectMediaType(bytes: ByteArray): String {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return "image/png"
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return "image/jpeg"
        if (bytes.size >= 4 && bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte()) return "image/gif"
        if (bytes.size >= 12 &&
            bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
            bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() && bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
        ) return "image/webp"
        throw IllegalArgumentException("不支持的图片格式（非 PNG/JPEG/GIF/WEBP）")
    }
}