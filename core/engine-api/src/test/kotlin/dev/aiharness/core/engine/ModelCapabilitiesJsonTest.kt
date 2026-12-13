package dev.aiharness.core.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelCapabilitiesJsonTest {

    @Test
    fun `roundtrip full capabilities`() {
        val original = ModelCapabilities(
            contextWindow = 128_000,
            maxOutput = 8_192,
            vision = true,
            audioIn = true,
            fileIn = false,
            tools = true,
            thinking = ThinkingSpec(
                form = ThinkingForm.ADAPTIVE_EFFORT,
                levels = listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH),
                budgetMinTokens = 1024,
                budgetMaxTokens = 32_768,
                defaultLevel = ThinkingLevel.HIGH,
            ),
            source = CapabilitySource.USER_MANUAL,
        )

        val decoded = ModelCapabilitiesJson.decode(ModelCapabilitiesJson.encode(original))

        assertEquals(original, decoded)
    }

    @Test
    fun `empty and malformed input falls back to defaults`() {
        assertEquals(ModelCapabilities(), ModelCapabilitiesJson.decode(null))
        assertEquals(ModelCapabilities(), ModelCapabilitiesJson.decode(""))
        assertEquals(ModelCapabilities(), ModelCapabilitiesJson.decode("not-json"))
        assertEquals(ModelCapabilities(), ModelCapabilitiesJson.decode("[]"))
        assertEquals(ModelCapabilities(), ModelCapabilitiesJson.decode("{}"))
    }

    @Test
    fun `unknown enums and fields are ignored conservatively`() {
        val decoded = ModelCapabilitiesJson.decode(
            """
            {
              "contextWindow": 4096,
              "vision": true,
              "futureField": {"nested": 1},
              "thinking": {"form": "FUTURE_FORM", "levels": ["low", "ultra"], "defaultLevel": "ultra"},
              "source": "FUTURE_SOURCE"
            }
            """.trimIndent()
        )

        assertEquals(4096L, decoded.contextWindow)
        assertTrue(decoded.vision)
        assertFalse(decoded.audioIn)
        assertEquals(ThinkingForm.NONE, decoded.thinking.form)
        // "low" 是小写 wireKey，不是枚举名；只接受枚举名，避免两套名字混用。
        assertTrue(decoded.thinking.levels.isEmpty())
        assertEquals(ThinkingLevel.MEDIUM, decoded.thinking.defaultLevel)
        assertEquals(CapabilitySource.BUILTIN_RULE, decoded.source)
    }

    @Test
    fun `null numeric fields are omitted and decode as null`() {
        val json = ModelCapabilitiesJson.encode(ModelCapabilities())
        assertFalse(json.contains("contextWindow"))
        assertFalse(json.contains("maxOutput"))
        val decoded = ModelCapabilitiesJson.decode(json)
        assertNull(decoded.contextWindow)
        assertNull(decoded.maxOutput)
    }

    @Test
    fun `wire keys are not accepted as level names`() {
        val decoded = ModelCapabilitiesJson.decode(
            """{"thinking":{"form":"EFFORT","levels":["xhigh","max","LOW"],"defaultLevel":"xhigh"}}"""
        )
        assertEquals(listOf(ThinkingLevel.LOW), decoded.thinking.levels)
        assertEquals(ThinkingLevel.MEDIUM, decoded.thinking.defaultLevel)
    }
}
