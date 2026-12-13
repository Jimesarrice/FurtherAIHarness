package dev.aiharness.agent

import dev.aiharness.core.engine.ThinkingLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 内置助手预设（计划书 §4.7）：5 套齐全 / 可查 / 可改。 */
class AssistantPresetsTest {

    @Test
    fun fivePresets() {
        assertEquals(5, AssistantPresets.all.size)
    }

    @Test
    fun allIdsPresent() {
        val ids = AssistantPresets.all.map { it.id }.toSet()
        assertTrue(ids.containsAll(setOf("preset-general", "preset-doc-writing", "preset-meeting", "preset-research", "preset-translation")))
    }

    @Test
    fun byIdLookup() {
        assertNotNull(AssistantPresets.byId("preset-general"))
        assertEquals("翻译润色助手", AssistantPresets.byId("preset-translation")?.name)
        assertNull(AssistantPresets.byId("nonexistent"))
    }

    @Test
    fun presetsHaveContent() {
        for (p in AssistantPresets.all) {
            assertTrue(p.name.isNotBlank(), "${p.id} 名称非空")
            assertTrue(p.systemPrompt.isNotBlank(), "${p.id} 提示词非空")
        }
    }

    @Test
    fun researchHasWebTools() {
        val r = AssistantPresets.RESEARCH
        assertTrue(r.toolSet.contains("web_search"))
        assertTrue(r.toolSet.contains("read_url"))
        assertTrue(r.systemPrompt.contains("{{tool_budget}}"))
    }

    @Test
    fun presetModifiable() {
        val custom = AssistantPresets.GENERAL.copy(id = "custom", name = "我的助手", systemPrompt = "自定义提示词")
        assertEquals("custom", custom.id)
        assertEquals("我的助手", custom.name)
        assertEquals("自定义提示词", custom.systemPrompt)
        // 原预设不受影响
        assertEquals("通用助手", AssistantPresets.GENERAL.name)
    }

    @Test
    fun translationLowThinking() {
        assertEquals(ThinkingLevel.LOW, AssistantPresets.TRANSLATION.thinkingLevel)
    }
}