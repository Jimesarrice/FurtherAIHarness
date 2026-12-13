package dev.aiharness.feature.chat

import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.engine.PromptMode
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatToolModePolicyTest {
    @Test
    fun `mode overrides distinguish defaults from none and preserve legacy IDs`() {
        val settings = AppSettings(standardTools = "[]", geekTools = "calculate, script_custom ,old_id")
        assertEquals(emptySet(), ToolModeSelection.forMode(settings, PromptMode.STANDARD))
        assertNull(ToolModeSelection.forMode(settings, PromptMode.MINIMAL))
        val legacy = setOf("calculate", "script_custom", "old_id")
        assertEquals(legacy, ToolModeSelection.forMode(settings, PromptMode.GEEK))
        for (value in listOf(null, emptySet(), legacy)) {
            assertEquals(value, ToolModeSelection.decode(ToolModeSelection.encode(value)))
        }
    }

    @Test
    fun `minimal search is a default with model and user opt outs`() {
        fun allows(local: Boolean, selected: Set<String>? = null, engine: Set<String>? = null) =
            ChatToolModePolicy.allowsBase("web_search", PromptMode.MINIMAL, selected, local,
                compact = engine != null, engineTools = engine, assistantTools = emptySet())

        assertTrue(ChatToolModePolicy.isMinimalCandidate("web_search"))
        for (local in listOf(false, true)) {
            assertTrue(allows(local))
            assertTrue(allows(local, selected = setOf("web_search")))
            assertFalse(allows(local, selected = emptySet()))
            assertFalse(allows(local, selected = setOf("calculate")))
        }
        assertTrue(allows(true, engine = setOf("web_search")))
        assertFalse(allows(true, engine = setOf("calculate")))
        assertFalse(allows(true, selected = emptySet(), engine = setOf("web_search")))
    }

    @Test
    fun `selection intersects mode and engine limits`() {
        val selection = setOf("calculate", "apk_toolchain_prepare", "unlisted")
        fun allows(name: String, mode: PromptMode, local: Boolean = false, engine: Set<String>? = null) =
            ChatToolModePolicy.allowsBase(name, mode, selection, local, engine != null, engine, emptySet())

        assertTrue(allows("calculate", PromptMode.STANDARD))
        assertFalse(allows("datetime", PromptMode.STANDARD))
        assertFalse(allows("unlisted", PromptMode.STANDARD))
        assertTrue(allows("calculate", PromptMode.MINIMAL, local = true))
        assertFalse(allows("apk_toolchain_prepare", PromptMode.MINIMAL))
        assertTrue(allows("unlisted", PromptMode.GEEK))
        assertFalse(allows("unlisted", PromptMode.GEEK, local = true, engine = setOf("calculate")))
        assertFalse(allows("datetime", PromptMode.MINIMAL, local = true, engine = setOf("datetime")))
    }
}
