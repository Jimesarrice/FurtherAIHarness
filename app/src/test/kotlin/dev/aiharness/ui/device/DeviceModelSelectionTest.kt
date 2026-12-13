package dev.aiharness.ui.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceModelSelectionTest {
    private val pair = ModelUi("qwen4-first.gguf", "24.8 GB", ready = false)
    private val legacy = ModelUi("legacy.gguf", "18.4 GB")

    @Test fun brokenPairIsNeitherDefaultNorRetainedSelection() {
        assertNull(readyModelSelection(listOf(pair), null))
        assertNull(readyModelSelection(listOf(pair), pair.name))
        assertEquals(legacy.name, readyModelSelection(listOf(pair, legacy), null))
        assertEquals(legacy.name, readyModelSelection(listOf(pair, legacy), pair.name))
    }

    @Test fun readyPairCanBeSelectedButDoesNotReplaceAnotherReadySelection() {
        val restored = pair.copy(ready = true)
        assertEquals(restored.name, readyModelSelection(listOf(restored), null))
        assertEquals(legacy.name, readyModelSelection(listOf(restored, legacy), legacy.name))
        assertEquals(restored.name, readyModelSelection(listOf(legacy, restored), restored.name))
    }
}
