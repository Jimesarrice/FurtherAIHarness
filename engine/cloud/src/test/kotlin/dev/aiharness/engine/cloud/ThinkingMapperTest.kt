package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ThinkingLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 映射表断言 = 05 分册 §2.1 主列 + 降级链，以及 Ollama 实证口径
 * （2026-11-12，Ollama 0.40.11：七值全 200；none 关思考；minimal 仍思考）。
 */
class ThinkingMapperTest {

    @Test
    fun openAiStandardPrimaries() {
        val expected = mapOf(
            ThinkingLevel.OFF to "none",
            ThinkingLevel.LOW to "low",
            ThinkingLevel.MEDIUM to "medium",
            ThinkingLevel.HIGH to "high",
            ThinkingLevel.VERY_HIGH to "xhigh",
            ThinkingLevel.MAX to "max",
        )
        for ((level, value) in expected) {
            assertEquals(value, ThinkingMapper.map(level, ThinkingProfile.OPENAI_STANDARD)?.primary, "level=$level")
        }
    }

    @Test
    fun openAiStandardFallbackChains() {
        assertEquals(listOf("minimal"), ThinkingMapper.map(ThinkingLevel.OFF, ThinkingProfile.OPENAI_STANDARD)?.fallbacks)
        assertEquals(listOf("minimal"), ThinkingMapper.map(ThinkingLevel.LOW, ThinkingProfile.OPENAI_STANDARD)?.fallbacks)
        assertEquals(listOf("low"), ThinkingMapper.map(ThinkingLevel.MEDIUM, ThinkingProfile.OPENAI_STANDARD)?.fallbacks)
        assertEquals(emptyList(), ThinkingMapper.map(ThinkingLevel.HIGH, ThinkingProfile.OPENAI_STANDARD)?.fallbacks)
        assertEquals(listOf("high"), ThinkingMapper.map(ThinkingLevel.VERY_HIGH, ThinkingProfile.OPENAI_STANDARD)?.fallbacks)
        assertEquals(listOf("xhigh", "high"), ThinkingMapper.map(ThinkingLevel.MAX, ThinkingProfile.OPENAI_STANDARD)?.fallbacks)
    }

    @Test
    fun ollamaAllSixLevels() {
        val expected = mapOf(
            ThinkingLevel.OFF to "none",
            ThinkingLevel.LOW to "low",
            ThinkingLevel.MEDIUM to "medium",
            ThinkingLevel.HIGH to "high",
            ThinkingLevel.VERY_HIGH to "xhigh",
            ThinkingLevel.MAX to "max",
        )
        for ((level, value) in expected) {
            val m = ThinkingMapper.map(level, ThinkingProfile.OLLAMA)
            assertEquals(value, m?.primary, "level=$level")
            assertEquals(emptyList(), m?.fallbacks, "Ollama 实证全收，无降级链 level=$level")
        }
    }

    @Test
    fun stripProfileAlwaysNull() {
        for (level in ThinkingLevel.entries) {
            assertNull(ThinkingMapper.map(level, ThinkingProfile.STRIP), "level=$level")
        }
    }
}