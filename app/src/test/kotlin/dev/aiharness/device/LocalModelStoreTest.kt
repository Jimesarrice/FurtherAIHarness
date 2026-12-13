package dev.aiharness.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 模型文件名清洗：去路径、非法字符替换、强制 .gguf、限长；纯 JVM。 */
class LocalModelStoreTest {

    @Test
    fun stripsPathAndKeepsGguf() {
        assertEquals("model.gguf", sanitizeModelFileName("../../etc/model.gguf"))
        assertEquals("model.gguf", sanitizeModelFileName("C:\\models\\model.gguf"))
    }

    @Test
    fun replacesIllegalCharacters() {
        val name = sanitizeModelFileName("qwen:35b*?.gguf")
        assertFalse(name.contains(':'))
        assertFalse(name.contains('*'))
        assertFalse(name.contains('?'))
        assertTrue(name.endsWith(".gguf"))
    }

    @Test
    fun appendsGgufWhenMissing() {
        assertEquals("qwen-4b.gguf", sanitizeModelFileName("qwen-4b"))
        assertEquals("model.gguf", sanitizeModelFileName("   "))
    }

    @Test
    fun truncatesLongNamesButKeepsSuffix() {
        val name = sanitizeModelFileName("a".repeat(300) + ".gguf")
        assertTrue(name.length <= 120)
        assertTrue(name.endsWith(".gguf"))
    }

    @Test
    fun formatsBytes() {
        assertEquals("1.00 GB", formatBytes(1024L * 1024 * 1024))
        assertEquals("2 MB", formatBytes(2L * 1024 * 1024))
    }
}
