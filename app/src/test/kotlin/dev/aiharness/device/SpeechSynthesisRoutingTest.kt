package dev.aiharness.device

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.device.AppSpeechSynthesisService.Route
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.Test

class SpeechSynthesisRoutingTest {
    @Test fun unselectedBackendUsesInstalledVoiceWithoutResolvingCloud() = runTest {
        val state = AppSettings.DEFAULT.copy(audioProviderId = "configured-for-asr")
        val route = selectSpeechSynthesisRoute(state, "vivian", { it == "vivian" }) {
            error("Implicit selection must not look up an online target")
        }
        assertEquals(Route.Local("vivian", fallback = true), route)
        assertNull(selectSpeechSynthesisRoute(state, "vivian", { false }) { error("Online target") })
    }

    @Test fun selectedLocalRouteKeepsVoiceAndReportsMissingAssetsWithoutCloud() = runTest {
        val state = AppSettings.DEFAULT.copy(ttsBackend = "qwen3-local", ttsBackendExplicit = true)
        suspend fun route(installed: Boolean) =
            selectSpeechSynthesisRoute(state, "vivian", { installed }) { error("Online target") }

        assertEquals(Route.Local("vivian", fallback = false), route(true))
        assertNull(route(false))
    }

    @Test fun explicitOnlineChoiceDoesNotSwitchToAnInstalledVoice() = runTest {
        val state = AppSettings.DEFAULT.copy(ttsBackendExplicit = true)
        val provider = ProviderEntity("speech", "Speech", "openai", "https://speech.example/v1", keyRef = null, createdAt = 1)
        val target = AppOnlineAudioService.SynthesisTarget(provider, "manual", "fixture-key")
        val selected = selectSpeechSynthesisRoute(state, "base", { error("Local lookup") }) { target }
        assertSame(target, (selected as Route.Online).target)
        assertNull(selectSpeechSynthesisRoute(state, "base", { error("Local lookup") }) { null })
    }
}
