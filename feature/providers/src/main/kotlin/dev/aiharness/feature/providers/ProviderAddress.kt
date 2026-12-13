package dev.aiharness.feature.providers

import dev.aiharness.core.data.repo.ProviderRepository
import java.net.URI

internal fun suggestedBaseUrl(apiType: String): String = when (apiType) {
    ProviderRepository.API_ANTHROPIC -> "https://api.anthropic.com/v1"
    ProviderRepository.API_GEMINI -> "https://generativelanguage.googleapis.com/v1beta"
    else -> "https://api.openai.com/v1"
}

/** Complete only official API roots. Gateways keep their supplied path. */
internal fun matchOfficialBaseUrl(baseUrl: String, apiType: String): String {
    val suggested = suggestedBaseUrl(apiType)
    val url = runCatching { URI(baseUrl) }.getOrNull() ?: return baseUrl
    if (url.scheme == "https" && url.rawAuthority.equals(URI(suggested).rawAuthority, ignoreCase = true) &&
        (url.rawPath.isEmpty() || url.rawPath == "/") && url.rawQuery == null && url.rawFragment == null
    ) return suggested
    return baseUrl
}
