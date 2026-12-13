package dev.aiharness.feature.chat

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.engine.SpeechSynthesisService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class MessageTtsViewModelTest {
    @Test fun `synchronous availability failure clears loading on immediate main`() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val service = object : SpeechSynthesisService {
                override suspend fun isAvailable(): Boolean = error("synthetic availability failure")
                override suspend fun synthesize(text: String, voice: String?): ByteArray =
                    error("synthesis should not be reached")
            }
            val model = MessageTtsViewModel(ApplicationProvider.getApplicationContext<Application>(), service)
            try {
                model.speak(0, "fixture")
                assertEquals(MessageTtsUiState(error = MessageTtsError.FAILED), model.state.value)
            } finally {
                model.stop()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
