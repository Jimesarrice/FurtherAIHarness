package dev.aiharness.core.data.settings

import dev.aiharness.core.engine.PromptMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ContextPresetsTest {

    @Test
    fun presetsMatchProductRequirements() {
        assertEquals(1_048_576, ContextPresets.DEEPSEEK_DEFAULT)
        assertEquals(200_000, ContextPresets.ONLINE_DEFAULT)
        assertEquals(16_384, ContextPresets.LOCAL_DEFAULT)
        assertEquals(listOf(200_000, 400_000, 1_000_000), ContextPresets.ONLINE)
        assertEquals(listOf(8_192, 16_384, 32_768, 65_536, 120_000, 200_000), ContextPresets.LOCAL)
    }

    @Test
    fun nearestKeepsUserValueInsideBand() {
        assertEquals(400_000, ContextPresets.nearest(390_000, ContextPresets.ONLINE))
        assertEquals(65_536, ContextPresets.nearest(60_000, ContextPresets.LOCAL))
        assertTrue(ContextPresets.LOCAL.all { it <= 200_000 })
    }

    @Test
    fun promptModeParsingFallsBackToAuto() {
        assertEquals(PromptMode.AUTO, PromptMode.fromStorage(null))
        assertEquals(PromptMode.AUTO, PromptMode.fromStorage("bogus"))
        assertEquals(PromptMode.GEEK, PromptMode.fromStorage("geek"))
    }
}
