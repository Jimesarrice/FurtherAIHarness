package dev.aiharness.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.engine.cloud.OnlineAudioApi
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppOnlineAudioServiceTest {
    @Test fun recordingSwitchAndGlobalPrivacyBothApply() {
        val selected = AppSettings(meetingCloudAudioEnabled = true, localContentPrivacyExplicit = true)
        assertEquals(true, selected.allowsMeetingAudio())
        assertEquals(false, selected.copy(meetingCloudAudioEnabled = false).allowsMeetingAudio())
        assertEquals(false, selected.copy(localContentPrivacyReadable = false).allowsMeetingAudio())
        assertEquals(false, selected.copy(localContentPrivacy = dev.aiharness.core.data.settings.LocalContentPrivacy.LOCAL_ONLY).allowsMeetingAudio())
    }

    @Test fun autoSpeechUsesCatalogMatchAndDoesNotGuessOrReplaceManualProvider() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        try {
            val repository = ProviderRepository(database.providerDao(), database.modelDao(), FixtureVault())
            val service = AppOnlineAudioService(repository, SettingsStore.create(context), OnlineAudioApi())
            val chat = repository.save("Chat", "openai", "https://chat.example/v1", "fixture-key")
            val disabled = repository.save("Disabled voice", "openai", "https://disabled.example/v1", "fixture-key")
            val wrongProtocol = repository.save("Messages only", "anthropic", "https://messages.example/v1", "fixture-key")
            val noKey = repository.save("No key", "openai", "https://no-key.example/v1")
            val compatible = repository.save("Speech", "openai", "https://speech.example/v1", "fixture-key")
            suspend fun model(provider: ProviderEntity, id: String, enabled: Boolean = true) {
                database.modelDao().insert(ModelEntity(provider.id, provider.id, id, id, enabled = enabled, addedAt = 1))
            }
            model(chat, "chat-model")
            model(disabled, "tts-1", enabled = false)
            model(wrongProtocol, "tts-1")
            model(noKey, "tts-1")
            assertNull(service.synthesisTarget(AppSettings.DEFAULT))
            model(compatible, "tts-1")
            val selected = checkNotNull(service.synthesisTarget(AppSettings.DEFAULT))
            assertEquals(compatible.id, selected.provider.id)
            assertEquals("configured_model", selected.source)
            assertNull(service.synthesisTarget(AppSettings.DEFAULT.copy(ttsModel = "tts-not-listed")))
            assertNull(service.synthesisTarget(AppSettings.DEFAULT.copy(audioProviderId = noKey.id)))
            val manual = checkNotNull(service.synthesisTarget(AppSettings.DEFAULT.copy(audioProviderId = chat.id)))
            assertEquals(chat.id, manual.provider.id)
            assertEquals("manual", manual.source)
        } finally {
            database.close()
        }
    }

    private class FixtureVault : SecretVault {
        private val values = mutableMapOf<String, String>()
        override suspend fun put(keyRef: String, secret: String) { values[keyRef] = secret }
        override suspend fun get(keyRef: String): String? = values[keyRef]
        override suspend fun delete(keyRef: String) { values.remove(keyRef) }
        override suspend fun contains(keyRef: String): Boolean = keyRef in values
    }
}
