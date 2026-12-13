package dev.aiharness.feature.chat

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.LocalModelWork
import dev.aiharness.core.engine.SamplingParams
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.ThinkingLevel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Shared local-only translation lease. Never resolves a provider or falls back online. */
suspend fun LocalChatModelSource.withLocalTranslationEngine(
    model: LocalChatModel,
    limit: Int,
    generate: suspend (CompletionEngine) -> String?,
): String? = LocalModelWork.mutex.withLock {
    LocalInferenceGuard.prepare(local = true)
    val engine = createEngine(model.fileName, limit)
    try { generate(engine) } finally { withContext(NonCancellable) { releaseEngine(engine) } }
}

/** Stateless, no tool dispatch, thought output, or reasoning capture. */
suspend fun generateTranslationText(engine: CompletionEngine, modelId: String, messages: List<ChatMessage>,
    limit: Int, maxTokens: Int = 4096): String? {
    // llama_sampler_init_temp treats non-positive temperatures as greedy; a fixed seed
    // keeps this deterministic even if the native sampler changes its tie handling.
    val request = GenerateRequest(model = modelId, messages = messages,
        sampling = SamplingParams(temperature = 0f, seed = 0, maxTokens = maxTokens),
        thinkingLevel = ThinkingLevel.OFF, contextLimit = limit, tools = emptyList())
    val text = StringBuilder()
    var failed = false
    engine.stream(request).collect { chunk ->
        when (chunk) {
            is StreamChunk.TextDelta -> if (text.length + chunk.text.length <= 131_072) text.append(chunk.text) else failed = true
            is StreamChunk.Error -> failed = true
            else -> Unit
        }
    }
    return if (failed) null else text.toString().takeIf { it.isNotBlank() }
}
