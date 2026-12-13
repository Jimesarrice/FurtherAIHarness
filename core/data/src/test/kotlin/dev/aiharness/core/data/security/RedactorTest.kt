package dev.aiharness.core.data.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 日志脱敏（计划书 §6.1）。
 *
 * 断言的核心不是「打了几个星号」，而是**明文中间段绝不出现在输出里** ——
 * 只要中间段泄露，脱敏就等于没做。
 */
class RedactorTest {

    @Test
    fun `null 与空串有各自的可辨识标记`() {
        assertEquals("<null>", Redactor.secret(null))
        assertEquals("<empty>", Redactor.secret(""))
    }

    @Test
    fun `短密钥全打码不留头尾`() {
        for (len in 1..8) {
            val secret = "a".repeat(len)
            val masked = Redactor.secret(secret)
            assertEquals(len, masked.length)
            assertEquals("*".repeat(len), masked, "长度 $len 应全打码")
        }
    }

    @Test
    fun `长密钥只保留头尾各两字符`() {
        val secret = "sk-ABCDEFGHIJKLMNOPQRSTUVWXyz01"
        val masked = Redactor.secret(secret)
        assertEquals(secret.length, masked.length)
        assertEquals(secret.take(2), masked.take(2))
        assertEquals(secret.takeLast(2), masked.takeLast(2))
        assertEquals("*".repeat(secret.length - 4), masked.substring(2, masked.length - 2))
    }

    @Test
    fun `明文中间段绝不出现`() {
        val secret = "sk-_super_secret_middle_part_99"
        val masked = Redactor.secret(secret)
        val middle = secret.substring(2, secret.length - 2)
        assertFalse(masked.contains(middle), "脱敏结果里出现了明文中间段")
        // 逐 4 字符滑窗检查：任何一段连续明文都不该留下。
        for (i in 2..secret.length - 6) {
            val chunk = secret.substring(i, i + 4)
            assertFalse(masked.contains(chunk), "泄露了明文片段 $chunk")
        }
    }

    @Test
    fun `长度九是留头尾的最小长度`() {
        val secret = "123456789"
        val masked = Redactor.secret(secret)
        assertEquals("12*****89", masked)
        assertTrue(masked.contains("*"))
    }

    @Test
    fun `输出长度恒等于输入长度便于日志对齐`() {
        listOf("a", "abcdefgh", "abcdefghi", "sk-" + "x".repeat(64)).forEach {
            assertEquals(it.length, Redactor.secret(it).length)
        }
    }
}