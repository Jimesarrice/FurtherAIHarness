package dev.aiharness.feature.providers

import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.repo.ProviderRepository as Providers
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.engine.cloud.AnthropicAdapter
import dev.aiharness.engine.cloud.AnthropicConfig
import dev.aiharness.engine.cloud.CloudGenerationOptions
import dev.aiharness.engine.cloud.GeminiAdapter
import dev.aiharness.engine.cloud.GeminiConfig
import dev.aiharness.engine.cloud.OpenAiCompatAdapter
import dev.aiharness.engine.cloud.OpenAiCompatConfig
import dev.aiharness.engine.cloud.ThinkingProfile
import okhttp3.OkHttpClient
import java.net.URI
import java.util.concurrent.TimeUnit

/** Shared by chat and workspace text generation. */
object ProviderCompletionEngines {
    fun create(provider: ProviderEntity, apiKey: String?): CompletionEngine =
        create(provider, apiKey, clientPolicy = null)

    /** A consent-bound request uses one client exchange; legacy auto keeps its existing Chat route here. */
    fun createSingleRequest(
        provider: ProviderEntity,
        apiKey: String?,
        clientPolicy: (OkHttpClient) -> OkHttpClient,
    ): CompletionEngine = create(provider, apiKey, clientPolicy)

    private fun create(
        provider: ProviderEntity,
        apiKey: String?,
        clientPolicy: ((OkHttpClient) -> OkHttpClient)?,
    ): CompletionEngine {
        val key = { apiKey }
        val active = ProviderGenerationOptions().withEditedFields(provider.apiType, provider.generationOptions)
        val generation = CloudGenerationOptions(
            temperature = active.temperature,
            topP = active.topP,
            topK = active.topK,
            maxOutputTokens = active.maxOutputTokens,
            presencePenalty = active.presencePenalty,
            frequencyPenalty = active.frequencyPenalty,
            seed = active.seed,
        )
        return when (provider.apiType) {
            Providers.API_ANTHROPIC -> {
                val config = AnthropicConfig(baseUrl = provider.baseUrl, apiKeyProvider = key, generation = generation)
                val client = AnthropicAdapter.buildClient(config).newBuilder()
                    .followRedirects(false).followSslRedirects(false).build()
                AnthropicAdapter(config, clientPolicy?.invoke(client) ?: client)
            }
            Providers.API_GEMINI -> {
                val config = GeminiConfig(baseUrl = provider.baseUrl, apiKeyProvider = key, generation = generation)
                if (clientPolicy == null) GeminiAdapter(config)
                else {
                    val client = OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(180, TimeUnit.SECONDS)
                        .build()
                    GeminiAdapter(config, clientPolicy(client))
                }
            }
            else -> {
                val address = runCatching { URI(provider.baseUrl) }.getOrNull()
                val ollama = address?.port == 11434 && address.host in setOf("localhost", "127.0.0.1")
                val config = OpenAiCompatConfig(
                    baseUrl = provider.baseUrl,
                    apiKeyProvider = key,
                    thinkingProfile = if (ollama) ThinkingProfile.OLLAMA else ThinkingProfile.OPENAI_STANDARD,
                    generation = generation,
                    chatCompletionsOnly = provider.apiType == Providers.API_OPENAI_CHAT_COMPLETIONS ||
                        (clientPolicy != null && provider.apiType == Providers.API_OPENAI),
                    responsesOnly = provider.apiType == Providers.API_OPENAI_RESPONSES,
                )
                if (clientPolicy == null) OpenAiCompatAdapter(config)
                else OpenAiCompatAdapter(config, clientPolicy(OpenAiCompatAdapter.buildClient(config)))
            }
        }
    }
}
