package dev.aiharness.engine.cloud

/** A Developer API origin or versioned base, including any gateway path prefix. */
data class GeminiConfig(
    val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
    val apiKeyProvider: () -> String? = { null },
    val generation: CloudGenerationOptions = CloudGenerationOptions(),
) {
    internal val endpoint = requireNotNull(GeminiEndpoint.parse(baseUrl)) {
        "Gemini 需要 HTTPS 或明确的本地 HTTP 地址"
    }

    override fun toString(): String = "GeminiConfig(${endpoint.url.host})"
}
