package dev.aiharness.core.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 助手领域模型（计划书 §4.7，R10）：字段 / 默认值 / 可改。 */
class AssistantTest {

    @Test
    fun defaults() {
        val a = Assistant("id", "名称", "提示词")
        assertNull(a.defaultModel)
        assertEquals(ThinkingLevel.MEDIUM, a.thinkingLevel)
        assertTrue(a.toolSet.isEmpty())
        assertEquals(4096, a.contextLimit)
    }

    @Test
    fun fieldsRetained() {
        val a = Assistant(
            id = "x", name = "调研助手", systemPrompt = "你是助手",
            defaultModel = "claude", thinkingLevel = ThinkingLevel.HIGH,
            toolSet = setOf("web_search", "read_url"), contextLimit = 8192,
        )
        assertEquals("x", a.id)
        assertEquals("调研助手", a.name)
        assertEquals("claude", a.defaultModel)
        assertEquals(ThinkingLevel.HIGH, a.thinkingLevel)
        assertEquals(setOf("web_search", "read_url"), a.toolSet)
        assertEquals(8192, a.contextLimit)
    }

    @Test
    fun copyModifies() {
        val a = Assistant("id", "原名", "原提示词")
        val b = a.copy(name = "新名", contextLimit = 16384)
        assertEquals("新名", b.name)
        assertEquals(16384, b.contextLimit)
        assertEquals("原提示词", b.systemPrompt)
        assertEquals("原名", a.name) // 原对象不变
    }
}