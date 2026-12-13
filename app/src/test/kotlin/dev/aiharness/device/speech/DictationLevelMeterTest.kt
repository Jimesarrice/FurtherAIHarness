package dev.aiharness.device.speech

import kotlin.test.Test
import kotlin.test.assertEquals

class DictationLevelMeterTest {
    @Test fun `reads only owned samples and saturates with bounded updates`() {
        var now = 0L
        val meter = DictationLevelMeter { now }
        val pcm = shortArrayOf(Short.MAX_VALUE, 4096, -4096, Short.MIN_VALUE)
        meter.pcm(pcm, 1, 2)
        assertEquals(0.5f, meter.level.value)
        meter.pcm(pcm, 3, 1)
        assertEquals(0.5f, meter.level.value)
        now += 50
        meter.pcm(pcm, 3, 1)
        assertEquals(1f, meter.level.value)
        meter.clear()
        assertEquals(0f, meter.level.value)
        meter.systemRms(4f)
        assertEquals(0.5f, meter.level.value)
    }
}
