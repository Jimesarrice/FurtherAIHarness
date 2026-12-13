package dev.aiharness.feature.interpret

import dev.aiharness.core.engine.OnlineAudioService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SegmentedTranslateTransportTest {
    @Test fun requiresAdmissionAndDeliversOnlyCurrentUtterance() = runTest {
        var active = true
        val calls = mutableListOf<String>()
        val speech = object : OnlineAudioService {
            override suspend fun transcribe(audio: ByteArray, fileName: String, mimeType: String): String {
                calls += "asr"; assertEquals("audio/wav", mimeType); return "source"
            }
            override suspend fun isAvailable() = true
            override suspend fun synthesize(text: String, voice: String?): ByteArray = error("not used")
        }
        val transport = SegmentedTranslateTransport(speech, Translator {
            assertEquals(InterpretLanguage.EN, it.direction.source); calls += "translate"; "目标"
        },
            InterpretationPair.ZH_EN)
        val link = transport.open { active }
        val events = mutableListOf<CloudEvent>()
        backgroundScope.launch { link.events.collect { events += it } }; runCurrent()
        assertEquals(listOf(CloudEvent.Ready), events)
        assertTrue(link.trySend(ByteArray(48)))
        assertFalse(link.trySend(ByteArray(48))) // One in flight; not retained for later replay.
        runCurrent()
        assertEquals(listOf("asr", "translate"), calls)
        assertEquals(listOf(false, true), events.filterIsInstance<CloudEvent.Caption>().map { it.final })
        active = false
        assertFalse(link.trySend(ByteArray(48)))
        link.abort(); runCurrent()
        assertEquals(2, calls.size)
    }
}
