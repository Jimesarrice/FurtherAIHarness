package dev.aiharness.device.interpret

import dev.aiharness.feature.interpret.InterpretationPair
import dev.aiharness.feature.interpret.Phase
import org.junit.Assert.*
import org.junit.Test

class InterpretMemoryBudgetTest {
    @Test fun translationGateIncludesSelectedRecognizerAndMargin() {
        assertFalse(InterpretMemoryBudget.plan(2_599).translate)
        assertTrue(InterpretMemoryBudget.plan(2_600).translate)
        assertFalse(InterpretMemoryBudget.plan(2_799, InterpretationPair.EN_JA).translate)
        assertTrue(InterpretMemoryBudget.plan(2_800, InterpretationPair.EN_JA).translate)
    }

    @Test fun speechGateUsesTheLiveMemorySampleAndReservesRoomForUpcomingModelLoads() {
        assertFalse(InterpretMemoryBudget.canSpeak(3_999, Phase.LISTENING, true))
        assertTrue(InterpretMemoryBudget.canSpeak(4_000, Phase.LISTENING, true))
        assertFalse(InterpretMemoryBudget.canSpeak(4_399, Phase.LISTENING, true, InterpretationPair.ZH_EN))
        assertTrue(InterpretMemoryBudget.canSpeak(4_400, Phase.LISTENING, true, InterpretationPair.ZH_EN))
        assertFalse(InterpretMemoryBudget.canSpeak(4_599, Phase.LISTENING, true, InterpretationPair.ZH_JA))
        assertTrue(InterpretMemoryBudget.canSpeak(4_600, Phase.LISTENING, true, InterpretationPair.ZH_JA))
        assertFalse(InterpretMemoryBudget.canSpeak(2_299, Phase.PAUSED, true))
        assertTrue(InterpretMemoryBudget.canSpeak(2_300, Phase.PAUSED, true))
        assertTrue(InterpretMemoryBudget.canSpeak(2_300, Phase.ENDED, true))
    }
}
