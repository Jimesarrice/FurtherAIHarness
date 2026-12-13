package dev.aiharness.feature.chat

import dev.aiharness.core.data.db.ProviderEntity
import org.junit.Assert.assertSame
import org.junit.Test

class CloudChatEngineFactoryTest {

    @Test
    fun `local provider routes to local engine with model file`() {
        val localEngine = ScriptedEngine()
        val factory = CloudChatEngineFactory(
            FakeLocalChatModelSource(engine = localEngine),
        )
        val provider = ProviderEntity(
            id = LocalChatModelSource.PROVIDER_ID,
            name = LocalChatModelSource.PROVIDER_NAME,
            apiType = LocalChatModelSource.API_TYPE,
            baseUrl = "local://device",
            keyRef = null,
            createdAt = 0,
        )

        assertSame(
            localEngine,
            factory.create(provider, apiKey = null, modelId = "Qwen3.5-4B-Q4_K_M.gguf"),
        )
    }
}
