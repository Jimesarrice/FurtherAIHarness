package dev.aiharness.core.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException

@Serializable
data class ProviderGenerationOptions(
    val temperature: Float? = null,
    val topP: Float? = null,
    val topK: Int? = null,
    val maxOutputTokens: Int? = null,
    val presencePenalty: Float? = null,
    val frequencyPenalty: Float? = null,
    val seed: Int? = null,
)

private val Context.providerGenerationDataStore by preferencesDataStore(name = "aiharness_provider_generation")

/** Only generation options are stored here. Provider addresses and credentials keep their existing storage. */
class ProviderGenerationSettings(private val dataStore: DataStore<Preferences>) {
    private val json = Json { ignoreUnknownKeys = true }

    internal val byProviderId = dataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { prefs ->
            prefs.asMap().mapNotNull { (key, value) ->
                val options = (value as? String)?.let(::decode)
                options?.let { key.name to it }
            }.toMap()
        }.distinctUntilChanged()

    internal suspend fun read(id: String): ProviderGenerationOptions? =
        dataStore.data.first()[stringPreferencesKey(id)]?.let(::decode)

    internal suspend fun write(id: String, options: ProviderGenerationOptions?) {
        val key = stringPreferencesKey(id)
        dataStore.edit { prefs ->
            if (options == null || options == ProviderGenerationOptions()) prefs.remove(key)
            else prefs[key] = json.encodeToString(ProviderGenerationOptions.serializer(), options)
        }
    }

    private fun decode(value: String): ProviderGenerationOptions? = try {
        json.decodeFromString(ProviderGenerationOptions.serializer(), value)
    } catch (_: SerializationException) {
        null
    }

    companion object {
        fun create(context: Context): ProviderGenerationSettings =
            ProviderGenerationSettings(context.applicationContext.providerGenerationDataStore)
    }
}
