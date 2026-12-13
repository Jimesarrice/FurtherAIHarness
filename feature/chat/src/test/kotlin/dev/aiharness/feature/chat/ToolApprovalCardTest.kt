package dev.aiharness.feature.chat

import dev.aiharness.core.engine.TodoToolNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ToolApprovalCardTest {

    @Test
    fun `parseSummaryRows parses key-value lines`() {
        val text = "title = 买菜\ndue_at = 2026-11-25\npriority = HIGH"
        val rows = parseSummaryRows(text)
        assertEquals(listOf("title" to "买菜", "due_at" to "2026-11-25", "priority" to "HIGH"), rows)
    }

    @Test
    fun `parseSummaryRows appends trailing note to last field`() {
        val text = "todo_id = abc123\nversion = 7\n完成本次；如果重复待办还有下一次，将推进到下一次并保持未完成。"
        val rows = parseSummaryRows(text)
        assertEquals(2, rows.size)
        assertEquals("todo_id" to "abc123", rows[0])
        // Note line is appended to the last key-value row.
        assertEquals("version", rows[1].first)
        assertTrue(rows[1].second.startsWith("7\n"))
        assertTrue(rows[1].second.contains("完成本次"))
    }

    @Test
    fun `parseSummaryRows handles null JSON value`() {
        val text = "title = 买菜\ndue_at = null"
        val rows = parseSummaryRows(text)
        assertEquals("due_at" to "null", rows[1])
    }

    @Test
    fun `parseSummaryRows ignores blank lines`() {
        val text = "title = 买菜\n\npriority = NONE"
        val rows = parseSummaryRows(text)
        assertEquals(2, rows.size)
    }

    @Test
    fun `parseSummaryRows handles undo token excluded summary`() {
        // approvalSummary filters out undo_token; only todo_id and version appear.
        val text = "todo_id = xyz\nversion = 3\n使用指定的一次性令牌撤销；恢复内容由本机待办日志决定。"
        val rows = parseSummaryRows(text)
        assertEquals(2, rows.size)
        assertEquals("todo_id" to "xyz", rows[0])
        assertEquals("version", rows[1].first)
        assertTrue(rows[1].second.contains("令牌撤销"))
        assertTrue(rows.none { it.first == "undo_token" })
    }

    @Test
    fun `a leading note without fields becomes its own row`() {
        assertEquals(listOf("note" to "只有说明"), parseSummaryRows("只有说明"))
    }

    @Test
    fun `query is not shown as a write card`() {
        assertTrue(TodoToolNames.QUERY !in TodoToolNames.writes)
    }
}
