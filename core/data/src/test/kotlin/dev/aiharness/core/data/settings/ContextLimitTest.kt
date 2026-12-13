package dev.aiharness.core.data.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 上下文上限的边界与阶梯（R7）。纯 JVM，不需要 Android。
 *
 * 这些数字是 UI 滑杆与压缩预算的共同前提，写错会让「用户设了 8K 实际发 80K」这类
 * 难以察觉的超支发生，所以逐个边界钉死。
 */
class ContextLimitTest {

    @Test
    fun `默认值落在合法区间内且是 2 的幂`() {
        assertTrue(ContextLimit.DEFAULT in ContextLimit.MIN..ContextLimit.MAX)
        assertEquals(8192, ContextLimit.DEFAULT)
        assertTrue(ContextLimit.LADDER.contains(ContextLimit.DEFAULT))
    }

    @Test
    fun `clamp 把越界值压到边界而不是抛异常`() {
        assertEquals(ContextLimit.MIN, ContextLimit.clamp(0))
        assertEquals(ContextLimit.MIN, ContextLimit.clamp(-1))
        assertEquals(ContextLimit.MIN, ContextLimit.clamp(Int.MIN_VALUE))
        assertEquals(ContextLimit.MAX, ContextLimit.clamp(Int.MAX_VALUE))
        assertEquals(ContextLimit.MAX, ContextLimit.clamp(ContextLimit.MAX + 1))
    }

    @Test
    fun `clamp 对区间内的值恒等`() {
        listOf(1024, 4096, 8192, 12345, 1_048_576).forEach {
            assertEquals(it, ContextLimit.clamp(it))
        }
    }

    @Test
    fun `阶梯严格递增且全为 2 的幂`() {
        val ladder = ContextLimit.LADDER
        assertTrue(ladder.size >= 2)
        ladder.zipWithNext().forEach { (a, b) -> assertTrue(b > a, "阶梯必须严格递增：$a → $b") }
        ladder.forEach { v ->
            assertTrue(v > 0 && (v and (v - 1)) == 0, "$v 不是 2 的幂")
        }
    }

    @Test
    fun `阶梯两端正好是合法区间边界`() {
        assertEquals(ContextLimit.MIN, ContextLimit.LADDER.first())
        assertEquals(ContextLimit.MAX, ContextLimit.LADDER.last())
    }

    @Test
    fun `ladderIndex 把任意值落到最近档位`() {
        assertEquals(0, ContextLimit.ladderIndex(1024))
        assertEquals(3, ContextLimit.ladderIndex(8192))
        assertEquals(ContextLimit.LADDER.lastIndex, ContextLimit.ladderIndex(1_048_576))
        // 越界输入先钳制再取档位，不会返回 -1 或越界下标。
        assertEquals(0, ContextLimit.ladderIndex(0))
        assertEquals(ContextLimit.LADDER.lastIndex, ContextLimit.ladderIndex(Int.MAX_VALUE))
    }

    @Test
    fun `ladderIndex 对每个档位都还原自身`() {
        ContextLimit.LADDER.forEachIndexed { i, v ->
            assertEquals(i, ContextLimit.ladderIndex(v), "档位 $v 应落在下标 $i")
        }
    }

    @Test
    fun `ladderIndex 返回值永远是合法下标`() {
        listOf(Int.MIN_VALUE, -5, 0, 1, 1500, 3000, 100_000, 999_999, Int.MAX_VALUE).forEach { v ->
            val i = ContextLimit.ladderIndex(v)
            assertTrue(i in ContextLimit.LADDER.indices, "输入 $v 得到非法下标 $i")
        }
    }
}