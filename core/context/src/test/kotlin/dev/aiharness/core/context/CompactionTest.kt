package dev.aiharness.core.context

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 上下文压缩（02 分册 §4 DSH 参数）：免费剪枝、触发阈值/保留额度、选段 tool 对不拆 + system 头跳过、8 段模板。
 */
class CompactionTest {

    private val meter = TokenMeter()
    private val selector = CompactionSelector(meter)

    // ── 免费剪枝 ────────────────────────────────────────────────────────────

    @Test
    fun pruneShortUnchanged() {
        val s = "x".repeat(100)
        assertEquals(s, ToolResultPruner.prune(s))
        assertFalse(ToolResultPruner.isPrunable(s))
    }

    @Test
    fun pruneThresholdBoundary() {
        assertFalse(ToolResultPruner.isPrunable("x".repeat(8192)))
        assertTrue(ToolResultPruner.isPrunable("x".repeat(8193)))
        assertEquals("x".repeat(8192), ToolResultPruner.prune("x".repeat(8192)))
    }

    @Test
    fun pruneLongHeadTailPlaceholder() {
        val s = "x".repeat(10000)
        val p = ToolResultPruner.prune(s)
        assertEquals(4096 + ToolResultPruner.PLACEHOLDER.length + 1024, p.length)
        assertTrue(p.startsWith("x".repeat(4096)))
        assertTrue(p.endsWith("x".repeat(1024)))
        assertTrue(p.contains(ToolResultPruner.PLACEHOLDER))
    }

    @Test
    fun pruneCustomParams() {
        val s = "abcdefghij".repeat(100) // 1000 chars
        val p = ToolResultPruner.prune(s, thresholdChars = 500, headChars = 100, tailChars = 50)
        assertEquals(100 + ToolResultPruner.PLACEHOLDER.length + 50, p.length)
        assertTrue(p.startsWith(s.take(100)))
        assertTrue(p.endsWith(s.takeLast(50)))
    }

    // ── 触发阈值 / 保留额度（DSH 公式）─────────────────────────────────────

    @Test
    fun thresholdHeadroomBinds() {
        // min(200000×0.8=160000, 200000−8192−65536=126272) = 126272
        assertEquals(126272, selector.thresholdTokens(200_000, 8192))
        // min(80000, 100000−8192−65536=26272) = 26272
        assertEquals(26272, selector.thresholdTokens(100_000, 8192))
    }

    @Test
    fun thresholdClampedNonNegative() {
        // 小窗口：10000−1000−65536 < 0 → 0
        assertEquals(0, selector.thresholdTokens(10_000, 1000))
    }

    @Test
    fun retainRatio() {
        // floor((200000−8192)×0.16)=floor(30689.28)=30689
        assertEquals(30689, selector.retainTokens(200_000, 8192))
        assertEquals(0, selector.retainTokens(1000, 2000))
    }

    @Test
    fun shouldCompactStrictlyGreater() {
        assertTrue(selector.shouldCompact(101, 100))
        assertFalse(selector.shouldCompact(100, 100))
        assertFalse(selector.shouldCompact(99, 100))
    }

    // ── 选段：system 头跳过 + tool 对不拆 ──────────────────────────────────

    @Test
    fun selectSkipsSystemHead() {
        val msgs = listOf(
            ChatMessage(Role.SYSTEM, "s"),
            ChatMessage(Role.SYSTEM, "s2"),
            ChatMessage(Role.USER, "u"),
            ChatMessage(Role.ASSISTANT, "a"),
        )
        val sel = selector.select(msgs, retainTokens = 1)
        assertEquals(2, sel.systemHeadCount)
        assertEquals(2, sel.compactFrom)
        assertEquals(3, sel.retainFrom)
        assertEquals(listOf(msgs[2]), sel.compactable(msgs))
        assertEquals(listOf(msgs[0], msgs[1], msgs[3]), sel.retained(msgs))
    }

    @Test
    fun selectNeverSplitsToolPair() {
        // 估算：40 字符内容=12 token；retainTokens=36 → 尾部累加恰停在 TOOL(index3)，须回退纳入 ASSISTANT(index2)
        val msgs = listOf(
            ChatMessage(Role.SYSTEM, "s"),                       // 0 est1
            ChatMessage(Role.USER, "u".repeat(400)),             // 1 est120
            ChatMessage(Role.ASSISTANT, "c".repeat(40)),         // 2 est12 (tool 调用者)
            ChatMessage(Role.TOOL, "t".repeat(40), toolCallId = "call1"), // 3 est12 (tool 结果)
            ChatMessage(Role.USER, "r".repeat(40)),              // 4 est12
            ChatMessage(Role.ASSISTANT, "a".repeat(40)),         // 5 est12
        )
        val sel = selector.select(msgs, retainTokens = 36)
        assertEquals(1, sel.systemHeadCount)
        assertEquals(2, sel.retainFrom, "应从 TOOL 回退到 ASSISTANT 调用者，不拆 tool 对")
        assertEquals(2, sel.compactTo)
        assertTrue(sel.hasCompactable)
        assertEquals(listOf(msgs[1]), sel.compactable(msgs))

        val retained = sel.retained(msgs)
        assertEquals(5, retained.size)
        // tool 对 (ASSISTANT call, TOOL result) 必须相邻保留
        assertEquals(Role.ASSISTANT, retained[1].role)
        assertEquals(Role.TOOL, retained[2].role)
        assertEquals("call1", retained[2].toolCallId)
        // 保留段中任何 TOOL 都紧跟其 ASSISTANT 调用者
        for (i in retained.indices) {
            if (retained[i].role == Role.TOOL) {
                assertTrue(i > 0 && retained[i - 1].role == Role.ASSISTANT, "TOOL 不得脱离 ASSISTANT 调用者")
            }
        }
    }

    @Test
    fun selectAllSystemNothingCompactable() {
        val msgs = listOf(ChatMessage(Role.SYSTEM, "s"), ChatMessage(Role.SYSTEM, "s2"))
        val sel = selector.select(msgs, retainTokens = 10)
        assertFalse(sel.hasCompactable)
        assertEquals(msgs, sel.retained(msgs))
    }

    @Test
    fun selectEmpty() {
        val sel = selector.select(emptyList(), retainTokens = 10)
        assertFalse(sel.hasCompactable)
        assertTrue(sel.retained(emptyList()).isEmpty())
    }

    @Test
    fun selectHistoryTooSmallNothingCompactable() {
        val msgs = listOf(
            ChatMessage(Role.SYSTEM, "s"),
            ChatMessage(Role.USER, "x"),
            ChatMessage(Role.ASSISTANT, "y"),
        )
        val sel = selector.select(msgs, retainTokens = 100_000)
        assertFalse(sel.hasCompactable)
        assertEquals(msgs, sel.retained(msgs))
    }

    // ── 8 段摘要指令模板 ────────────────────────────────────────────────────

    @Test
    fun instructionHasEightSections() {
        val ins = CompactionSelector.COMPACTION_INSTRUCTION
        listOf(
            "1. Primary Request and Intent",
            "2. Key Technical Concepts",
            "3. Files and Code",
            "4. Errors and Fixes",
            "5. Pending Jobs",
            "6. Current Work",
            "7. Next Step",
            "8. Critical Context",
        ).forEach { assertTrue(ins.contains(it), "缺段：$it") }
        assertTrue(ins.contains("(none)"), "应要求缺段写 (none)")
        assertTrue(ins.contains("Do NOT mention"), "应要求不得提及被压缩")
    }
}