package dev.aiharness.engine.cloud

import okhttp3.HttpUrl

internal class GeminiEndpoint private constructor(
    val transport: OpenAiEndpoint,
    val url: HttpUrl,
    val baseUrl: String,
) {
    companion object {
        private val version = Regex("v[0-9]+(?:alpha[0-9]*|beta[0-9]*)?")

        fun parse(baseUrl: String): GeminiEndpoint? {
            val transport = OpenAiUrlPolicy.parse(BaseUrlNormalizer.normalize(baseUrl)) ?: return null
            val path = transport.url.encodedPath.trimEnd('/')
            val hasVersion = version.matches(path.substringAfterLast('/'))
            val url = transport.url.newBuilder()
                .encodedPath(if (hasVersion) path else "$path/v1beta")
                .build()
            val base = if (hasVersion) transport.baseUrl else "${transport.baseUrl}/v1beta"
            return GeminiEndpoint(transport, url, base)
        }
    }
}
