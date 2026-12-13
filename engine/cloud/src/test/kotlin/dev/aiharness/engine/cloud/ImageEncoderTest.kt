package dev.aiharness.engine.cloud

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 图片编码（03 分册 §3 / 04 分册 §3）：base64/dataUrl、magic bytes 媒体类型、5MB 守卫。纯函数离线测。
 */
class ImageEncoderTest {

    private val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)

    @Test
    fun detectPng() {
        assertEquals("image/png", ImageEncoder.detectMediaType(pngMagic))
    }

    @Test
    fun detectJpeg() {
        assertEquals("image/jpeg", ImageEncoder.detectMediaType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
    }

    @Test
    fun detectGif() {
        assertEquals("image/gif", ImageEncoder.detectMediaType("GIF89a".toByteArray()))
    }

    @Test
    fun detectWebp() {
        val b = ByteArray(12)
        "RIFF".toByteArray().copyInto(b)
        "WEBP".toByteArray().copyInto(b, 8)
        assertEquals("image/webp", ImageEncoder.detectMediaType(b))
    }

    @Test
    fun unknownFormatThrows() {
        assertFailsWith<IllegalArgumentException> { ImageEncoder.detectMediaType(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)) }
    }

    @Test
    fun encodeRoundtripAndDataUrl() {
        val enc = ImageEncoder.encode(pngMagic)
        assertEquals("image/png", enc.mediaType)
        assertTrue(enc.dataUrl.startsWith("data:image/png;base64,"))
        assertEquals("data:image/png;base64,${enc.base64}", enc.dataUrl)
        assertContentEquals(pngMagic, Base64.getDecoder().decode(enc.base64))
        assertEquals(pngMagic.size, enc.byteSize)
    }

    @Test
    fun sizeGuardThrows() {
        val big = ByteArray(ImageEncoder.MAX_BYTES + 1) // 全 0，但尺寸守卫先于格式检测
        val ex = assertFailsWith<IllegalArgumentException> { ImageEncoder.encode(big) }
        assertTrue(ex.message!!.contains("5MB"))
    }

    @Test
    fun exactlyMaxBytesAllowed() {
        // 恰 5MB 的 PNG（magic + 0 填充）不应被尺寸守卫拒（格式合法）
        val bytes = ByteArray(ImageEncoder.MAX_BYTES)
        pngMagic.copyInto(bytes)
        val enc = ImageEncoder.encode(bytes)
        assertEquals(ImageEncoder.MAX_BYTES, enc.byteSize)
    }

    @Test
    fun fromFileMissingThrows() {
        assertFailsWith<IllegalArgumentException> { ImageEncoder.fromFile("/nonexistent/x.png") }
    }

    @Test
    fun maxBytesIs5MiB() {
        assertEquals(5 * 1024 * 1024, ImageEncoder.MAX_BYTES)
    }
}