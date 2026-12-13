package dev.aiharness.engine.local

import dev.aiharness.core.engine.SamplingParams

internal interface LocalGenerationNative {
    fun generate(
        handle: Long,
        prompt: String,
        imagePaths: List<String>,
        cachePrefix: String?,
        sessionId: String?,
        generationSuffix: String,
        sampling: SamplingParams,
        callback: LlamaBridge.TokenCallback,
    ): Int

    fun cancel(handle: Long)
    fun reset(handle: Long): Int
}

internal object LlamaGenerationNative : LocalGenerationNative {
    override fun generate(
        handle: Long,
        prompt: String,
        imagePaths: List<String>,
        cachePrefix: String?,
        sessionId: String?,
        generationSuffix: String,
        sampling: SamplingParams,
        callback: LlamaBridge.TokenCallback,
    ): Int {
        val maxTokens = sampling.maxTokens.takeIf { it > 0 } ?: Int.MAX_VALUE
        val temperature = sampling.temperature
        val topK = sampling.topK
        val topP = sampling.topP
        val repeatPenalty = sampling.repeatPenalty
        val seed = sampling.seed
        return when {
            imagePaths.isNotEmpty() -> try {
                LlamaBridge.nativeGenerateVision(
                    handle, prompt, imagePaths.toTypedArray(), maxTokens,
                    temperature, topK, topP, repeatPenalty, seed, callback,
                )
            } catch (_: UnsatisfiedLinkError) {
                LlamaBridge.GEN_VISION_UNAVAILABLE
            }
            cachePrefix != null && sessionId != null -> LlamaBridge.nativeGenerateChatCached(
                handle, sessionId, cachePrefix, prompt, generationSuffix, maxTokens,
                temperature, topK, topP, repeatPenalty, seed, callback,
            )
            cachePrefix != null -> LlamaBridge.nativeGenerateCached(
                handle, cachePrefix, prompt, maxTokens, temperature, topK, topP, repeatPenalty, seed, callback,
            )
            else -> LlamaBridge.nativeGenerate(
                handle, prompt, maxTokens, temperature, topK, topP, repeatPenalty, seed, callback,
            )
        }
    }

    override fun cancel(handle: Long) = LlamaBridge.nativeCancel(handle)
    override fun reset(handle: Long): Int = LlamaBridge.nativeReset(handle)
}
