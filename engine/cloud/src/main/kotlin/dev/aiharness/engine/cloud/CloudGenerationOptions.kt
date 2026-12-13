package dev.aiharness.engine.cloud

/** Null values leave sampling to the provider. Each protocol sends only its supported fields. */
data class CloudGenerationOptions(
    val temperature: Float? = null,
    val topP: Float? = null,
    val topK: Int? = null,
    val maxOutputTokens: Int? = null,
    val presencePenalty: Float? = null,
    val frequencyPenalty: Float? = null,
    val seed: Int? = null,
) {
    /** The per-request cap can be smaller than the configured provider preference. */
    internal fun outputLimit(requestMaxTokens: Int): Int? = listOfNotNull(
        maxOutputTokens?.takeIf { it > 0 },
        requestMaxTokens.takeIf { it > 0 },
    ).minOrNull()
}
