package dev.aiharness.feature.chat

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.junit.Test

class LocalChatTranslationTest {
    @Test
    fun generateTranslationTextUsesGreedyDeterministicSampling() = runTest {
        var request: GenerateRequest? = null
        val engine = object : CompletionEngine {
            override val id = "fixture"
            override fun stream(value: GenerateRequest) = flow {
                request = value
                emit(StreamChunk.TextDelta(0, "translated"))
            }
            override suspend fun stop() = Unit
        }

        assertEquals(
            "translated",
            generateTranslationText(
                engine,
                "local-model",
                listOf(ChatMessage(Role.USER, "大家好")),
                limit = 4096,
                maxTokens = 64,
            ),
        )

        val sampling = assertNotNull(request).sampling
        assertEquals(0f, sampling.temperature)
        assertEquals(0, sampling.seed)
        assertEquals(1.03f, sampling.repeatPenalty)
        assertEquals(64, sampling.maxTokens)
    }
}
