package dev.aiharness.feature.providers

import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.engine.ModelCapabilities
import dev.aiharness.engine.cloud.DiscoveredModel
import dev.aiharness.engine.cloud.DiscoveryResult
import dev.aiharness.engine.cloud.ModelDiscovery
import dev.aiharness.engine.cloud.ProviderProtocol

/** 把 engine/cloud 的发现逻辑收成可替换接口，ViewModel 测试无需真实网络。 */
interface ModelDiscoverer {
    suspend fun discover(baseUrl: String, apiType: String, apiKey: String?): DiscoveryResult
    fun capabilitiesFor(model: DiscoveredModel): ModelCapabilities
}

class CloudModelDiscoverer(
    private val discovery: ModelDiscovery = ModelDiscovery(
        ModelDiscovery.defaultClient().newBuilder().followRedirects(false).followSslRedirects(false).build(),
    ),
) : ModelDiscoverer {

    override suspend fun discover(
        baseUrl: String,
        apiType: String,
        apiKey: String?,
    ): DiscoveryResult = discovery.discover(
        baseUrl = baseUrl,
        protocol = protocolOf(apiType),
        apiKeyProvider = { apiKey },
    )

    override fun capabilitiesFor(model: DiscoveredModel): ModelCapabilities =
        discovery.capabilitiesFor(model)

    private fun protocolOf(apiType: String): ProviderProtocol = when (apiType) {
        ProviderRepository.API_ANTHROPIC -> ProviderProtocol.ANTHROPIC
        ProviderRepository.API_GEMINI -> ProviderProtocol.GEMINI
        else -> ProviderProtocol.OPENAI
    }
}
