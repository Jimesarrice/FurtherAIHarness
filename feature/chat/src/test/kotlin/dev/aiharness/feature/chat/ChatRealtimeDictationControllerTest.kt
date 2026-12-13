package dev.aiharness.feature.chat

import dev.aiharness.core.engine.SpeechInputEngine
import dev.aiharness.core.engine.SpeechInputEvent
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD_REALTIME
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_SENSEVOICE
import dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE
import dev.aiharness.core.engine.SpeechInputSession.Phase
import dev.aiharness.feature.chat.ChatRealtimeDictationSource.Preparation
import dev.aiharness.feature.chat.ChatRealtimeDictationSource.Update
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRealtimeDictationControllerTest {
    @Test fun networkFailureShowsRouteBeforeFreshLocalCaptureAndKeepsRealtimeFinal() = runTest {
        val cloud = Realtime("realtime_network_error")
        val local = Local { assertTrue(cloud.revoked) }
        val controller = ChatDictationController(ChatDictationSource(local, realtimeSource = cloud) { it(); true }, backgroundScope)
        controller.selectRealtime()
        controller.start(CLOUD_REALTIME, autoSend = true)
        runCurrent()
        val consent = assertNotNull(controller.state.value.realtimeConsent)
        assertEquals(0, cloud.starts)
        assertEquals(0, local.starts)
        controller.confirmRealtime(consent)
        runCurrent()
        assertEquals(1, cloud.starts)
        assertEquals("cloud final", controller.state.value.realtimeFinal)
        assertEquals(SYSTEM_ON_DEVICE, controller.state.value.fallbackRoute)
        assertEquals("realtime_network_error", controller.state.value.fallbackReason)
        assertEquals(0, local.starts)
        controller.realtimeNoticeShown(SYSTEM_ON_DEVICE, "realtime_network_error")
        runCurrent()
        assertEquals(1, local.starts)
        assertEquals(Phase.COMPLETED, controller.state.value.phase)
        assertEquals("cloud final\nlocal final", controller.state.value.final)
        controller.autoSendToDraft { _, _, _ -> error("mixed transcript must never send automatically") }
        var saved = false
        controller.addToDraft { text, _, done ->
            assertEquals("cloud final\nlocal final", text)
            saved = true
            done(RecordingDraftResult.SAVED)
        }
        assertTrue(saved)
    }

    @Test fun serviceErrorSelectsRememberedLocalRouteAndBackgroundCancelsBeforeFallback() = runTest {
        val cloud = Realtime("realtime_service_error")
        val local = Local()
        val system = Local()
        val controller = ChatDictationController(ChatDictationSource(system, senseVoiceEngine = local, realtimeSource = cloud) { it(); true }, backgroundScope)
        controller.selectRealtime()
        controller.start(CLOUD_REALTIME, fallback = LOCAL_SENSEVOICE)
        runCurrent()
        controller.confirmRealtime(assertNotNull(controller.state.value.realtimeConsent))
        runCurrent()
        assertEquals(LOCAL_SENSEVOICE, controller.state.value.fallbackRoute)
        assertEquals("realtime_service_error", controller.state.value.fallbackReason)
        controller.invalidateCloud()
        controller.realtimeNoticeShown(LOCAL_SENSEVOICE, "realtime_service_error")
        runCurrent()
        assertEquals(0, local.starts)
        assertEquals(0, system.starts)
        assertEquals(Phase.IDLE, controller.state.value.phase)
    }

    @Test fun unavailableLocalModelsAndSystemExplainWhyWithoutNewRecording() = runTest {
        val cloud = Realtime("realtime_service_error")
        val local = Local()
        val system = Local()
        val checks = mutableListOf<dev.aiharness.core.engine.SpeechInputRoute>()
        val controller = ChatDictationController(ChatDictationSource(
            system, senseVoiceEngine = local, realtimeSource = cloud,
            isFallbackReady = { route, _ -> checks += route; false },
        ) { it(); true }, backgroundScope, CLOUD_REALTIME)
        controller.start(CLOUD_REALTIME, fallback = LOCAL_SENSEVOICE)
        runCurrent()
        controller.confirmRealtime(assertNotNull(controller.state.value.realtimeConsent))
        runCurrent()
        val result = controller.state.value
        assertEquals(listOf(LOCAL_SENSEVOICE, SYSTEM_ON_DEVICE), checks)
        assertEquals("realtime_service_error", result.fallbackReason)
        assertEquals("realtime_fallback_unavailable", result.failure)
        assertEquals(null, result.fallbackRoute)
        assertEquals(Phase.FAILED, result.phase)
        assertEquals("cloud final", result.final)
        assertTrue(result.canAdd)
        assertTrue(cloud.revoked)
        assertEquals(0, local.starts)
        assertEquals(0, system.starts)
    }

    @Test fun decliningConsentAndStoppingCaptureDoNotFallbackOrSend() = runTest {
        val cloud = Realtime(null)
        val local = Local()
        val controller = ChatDictationController(ChatDictationSource(local, realtimeSource = cloud) { it(); true }, backgroundScope, CLOUD_REALTIME)
        controller.start(CLOUD_REALTIME)
        runCurrent()
        val declined = assertNotNull(controller.state.value.realtimeConsent)
        controller.declineRealtime(declined)
        controller.confirmRealtime(declined)
        runCurrent()
        assertEquals("realtime_consent_declined", controller.state.value.failure)
        assertEquals(0, cloud.starts)
        controller.cancel()
        controller.start(CLOUD_REALTIME, autoSend = true)
        runCurrent()
        controller.confirmRealtime(assertNotNull(controller.state.value.realtimeConsent))
        runCurrent()
        controller.stop()
        assertTrue(cloud.revoked)
        runCurrent()
        assertEquals("realtime_stopped", controller.state.value.failure)
        assertEquals("cloud final", controller.state.value.final)
        assertTrue(controller.state.value.canAdd)
        assertFalse(controller.state.value.autoSendArmed)
        assertEquals(0, local.starts)
    }

    private class Realtime(private val failure: String?) : ChatRealtimeDictationSource {
        var starts = 0
        var revoked = false
        override fun begin(isCurrent: () -> Boolean): ChatRealtimeDictationSource.Attempt {
            revoked = false
            return object : ChatRealtimeDictationSource.Attempt {
                private val proposal = Preparation.Consent("wss://fixture.invalid", "fixture-realtime")
                override suspend fun prepare() = proposal
                override fun confirm(consent: Preparation.Consent) = flow {
                    check(isCurrent() && consent === proposal && !revoked)
                    starts++
                    emit(Update.Elapsed(20))
                    emit(Update.Speech(SpeechInputEvent.Final(0, "cloud final", CLOUD_REALTIME)))
                    if (failure == null) awaitCancellation() else emit(Update.Speech(SpeechInputEvent.Failed(failure)))
                }
                override fun revoke() { revoked = true }
            }
        }
    }

    private class Local(val starting: () -> Unit = {}) : SpeechInputEngine {
        var starts = 0
        override fun start(): SpeechInputEngine.Capture {
            starting()
            starts++
            return object : SpeechInputEngine.Capture {
                override val events = flowOf(SpeechInputEvent.Final(0, "local final", SYSTEM_ON_DEVICE), SpeechInputEvent.Completed)
                override suspend fun stop() = Unit
                override suspend fun cancel() = Unit
            }
        }
    }
}
