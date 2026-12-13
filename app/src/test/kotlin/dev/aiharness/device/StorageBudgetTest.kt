package dev.aiharness.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageBudgetTest {

    private val mb = 1024L * 1024

    @Test
    fun enoughSpaceIncludesReserve() {
        val check = StorageBudget.check(availableBytes = 1000 * mb, neededBytes = 500 * mb)
        assertTrue(check.ok)
        assertEquals(0L, check.missingBytes)
        assertEquals(756 * mb, check.requiredBytes)
    }

    @Test
    fun reserveMakesTightSpaceFail() {
        val check = StorageBudget.check(availableBytes = 600 * mb, neededBytes = 500 * mb)
        assertFalse(check.ok)
        assertEquals(156 * mb, check.missingBytes)
    }

    @Test
    fun exactBoundaryIsOk() {
        val check = StorageBudget.check(
            availableBytes = 756 * mb,
            neededBytes = 500 * mb,
            reserveBytes = 256 * mb,
        )
        assertTrue(check.ok)
        assertEquals(0L, check.missingBytes)
    }

    @Test
    fun negativeInputsAreClamped() {
        val check = StorageBudget.check(availableBytes = -1, neededBytes = -1, reserveBytes = -1)
        assertEquals(0L, check.availableBytes)
        assertEquals(0L, check.neededBytes)
        assertEquals(0L, check.reserveBytes)
        assertTrue(check.ok)
    }

    @Test
    fun partialNamesRoundTrip() {
        assertEquals("model.gguf.part", StorageBudget.partialName("model.gguf"))
        assertEquals("model.gguf", StorageBudget.modelNameForPartial("model.gguf.part"))
    }
}
