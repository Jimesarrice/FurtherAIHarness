package dev.aiharness.feature.providers

import dev.aiharness.core.data.repo.ProviderRepository.Companion.API_ANTHROPIC
import dev.aiharness.core.data.repo.ProviderRepository.Companion.API_GEMINI
import dev.aiharness.core.data.repo.ProviderRepository.Companion.API_OPENAI
import dev.aiharness.core.data.repo.ProviderRepository.Companion.API_OPENAI_CHAT_COMPLETIONS
import dev.aiharness.core.data.repo.ProviderRepository.Companion.API_OPENAI_RESPONSES
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import dev.aiharness.engine.cloud.DeepSeekSupport
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class GenerationField(val integer: Boolean = false) {
    TEMPERATURE,
    TOP_P,
    TOP_K(integer = true),
    MAX_OUTPUT_TOKENS(integer = true),
    PRESENCE_PENALTY,
    FREQUENCY_PENALTY,
    SEED(integer = true),
    ;

    internal fun rangeFor(apiType: String, baseUrl: String): IntRange = when (this) {
        TEMPERATURE -> 0..(if (apiType == API_ANTHROPIC) 1 else 2)
        TOP_P -> 0..1
        TOP_K -> 1..Int.MAX_VALUE
        MAX_OUTPUT_TOKENS -> minimumOutputTokens(apiType, baseUrl)..Int.MAX_VALUE
        PRESENCE_PENALTY, FREQUENCY_PENALTY -> -2..2
        SEED -> Int.MIN_VALUE..Int.MAX_VALUE
    }

    internal fun isValid(text: String?, range: IntRange): Boolean {
        if (text.isNullOrBlank()) return true
        if (integer) return text.trim().toIntOrNull()?.let { it in range } == true
        val value = text.toDecimalOrNull() ?: return false
        return value.isFinite() && value >= range.first.toFloat() && value <= range.last.toFloat()
    }
}

private fun minimumOutputTokens(apiType: String, baseUrl: String): Int = when (apiType) {
    API_OPENAI_RESPONSES -> 16
    API_OPENAI -> if (DeepSeekSupport.isDeepSeek(baseUrl) || baseUrl.toHttpUrlOrNull()?.host in autoChatHosts) 1 else 16
    else -> 1
}

// Keep the editor's Auto minimum aligned with OpenAiCompatAdapter.usesDedicatedChatRoute.
private val autoChatHosts = setOf(
    "api.moonshot.cn", "open.bigmodel.cn", "api.modelarts-maas.com",
    "maas.qianwenaiapi.com", "ark.cn-beijing.volces.com",
)

internal fun generationFields(apiType: String): List<GenerationField> = buildList {
    add(GenerationField.TEMPERATURE)
    add(GenerationField.TOP_P)
    if (apiType == API_ANTHROPIC || apiType == API_GEMINI) add(GenerationField.TOP_K)
    add(GenerationField.MAX_OUTPUT_TOKENS)
    if (apiType == API_OPENAI_CHAT_COMPLETIONS || apiType == API_GEMINI) {
        add(GenerationField.PRESENCE_PENALTY)
        add(GenerationField.FREQUENCY_PENALTY)
        add(GenerationField.SEED)
    }
}

internal fun ProviderGenerationOptions.withEditedFields(
    apiType: String,
    edited: ProviderGenerationOptions,
): ProviderGenerationOptions {
    val fields = generationFields(apiType)
    return edited.copy(
        topK = if (GenerationField.TOP_K in fields) edited.topK else topK,
        presencePenalty = if (GenerationField.PRESENCE_PENALTY in fields) edited.presencePenalty else presencePenalty,
        frequencyPenalty = if (GenerationField.FREQUENCY_PENALTY in fields) edited.frequencyPenalty else frequencyPenalty,
        seed = if (GenerationField.SEED in fields) edited.seed else seed,
    )
}

internal fun ProviderGenerationOptions.toDraft(): Map<GenerationField, String> = buildMap {
    temperature?.let { put(GenerationField.TEMPERATURE, it.toString()) }
    topP?.let { put(GenerationField.TOP_P, it.toString()) }
    topK?.let { put(GenerationField.TOP_K, it.toString()) }
    maxOutputTokens?.let { put(GenerationField.MAX_OUTPUT_TOKENS, it.toString()) }
    presencePenalty?.let { put(GenerationField.PRESENCE_PENALTY, it.toString()) }
    frequencyPenalty?.let { put(GenerationField.FREQUENCY_PENALTY, it.toString()) }
    seed?.let { put(GenerationField.SEED, it.toString()) }
}

internal fun Map<GenerationField, String>.parseGeneration(apiType: String, baseUrl: String): ProviderGenerationOptions? {
    val fields = generationFields(apiType)
    if (fields.any { !it.isValid(this[it], it.rangeFor(apiType, baseUrl)) }) return null
    val active = filterKeys { it in fields }
    fun decimal(field: GenerationField) = active[field]?.toDecimalOrNull()
    fun integer(field: GenerationField) = active[field]?.trim()?.toIntOrNull()
    return ProviderGenerationOptions(
        temperature = decimal(GenerationField.TEMPERATURE),
        topP = decimal(GenerationField.TOP_P),
        topK = integer(GenerationField.TOP_K),
        maxOutputTokens = integer(GenerationField.MAX_OUTPUT_TOKENS),
        presencePenalty = decimal(GenerationField.PRESENCE_PENALTY),
        frequencyPenalty = decimal(GenerationField.FREQUENCY_PENALTY),
        seed = integer(GenerationField.SEED),
    )
}

private fun String.toDecimalOrNull(): Float? = trim().replace(',', '.').toFloatOrNull()
