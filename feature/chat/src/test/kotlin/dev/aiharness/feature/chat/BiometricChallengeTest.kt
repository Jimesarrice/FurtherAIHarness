package dev.aiharness.feature.chat

import org.junit.Test
import kotlin.test.assertEquals

class BiometricChallengeTest {
    @Test fun cancelledChallengeIgnoresLateSuccess() {
        val replies = mutableListOf<Boolean>()
        val challenge = BiometricChallenge { replies += it }
        challenge.finish(false)
        challenge.finish(true)
        assertEquals(listOf(false), replies)
    }

    @Test fun successIsOneShot() {
        val replies = mutableListOf<Boolean>()
        val challenge = BiometricChallenge { replies += it }
        challenge.finish(true)
        challenge.finish(false)
        assertEquals(listOf(true), replies)
    }
}
