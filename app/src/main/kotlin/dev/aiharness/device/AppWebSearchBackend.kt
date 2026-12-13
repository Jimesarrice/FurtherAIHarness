package dev.aiharness.device

import dev.aiharness.agent.BochaBackend
import dev.aiharness.agent.BraveBackend
import dev.aiharness.agent.LocalProxySearchBackend
import dev.aiharness.agent.SearchBackend
import dev.aiharness.agent.SearchOutcome
import dev.aiharness.agent.SearchResult
import dev.aiharness.agent.SearXNGBackend
import dev.aiharness.agent.TavilyBackend
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.OutboundRecipient
import dev.aiharness.core.engine.fingerprint
import kotlinx.coroutines.CancellationException
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.data.settings.WebSearchMode
import dev.aiharness.core.data.settings.WebSearchProvider
import dev.aiharness.engine.cloud.DeepSeekApi
import dev.aiharness.engine.cloud.DeepSeekSupport
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * 搜索链路：默认 DeepSeek 官方 API（复用已配置 Key），也可由用户选择其他 API；
 * API 未配置/失败/空结果时自动降级到本地代理（抓公开搜索页 + 正文），全程无需额外 Key。
 */
@Singleton
class AppWebSearchBackend @Inject constructor(
    private val providers: ProviderRepository,
    private val api: DeepSeekApi,
    private val settingsStore: SettingsStore,
    private val vault: SecretVault,
    pageFetcher: WebViewPageFetcher,
) : SearchBackend {

    override val id: String = "routing"

    private val local = LocalProxySearchBackend(
        pageTextFetcher = { url -> pageFetcher.fetchText(url) },
    )

    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> =
        searchWithOutcome(query, maxResults, timeRange).results

    override suspend fun searchWithOutcome(
        query: String,
        maxResults: Int,
        timeRange: String?,
    ): SearchOutcome {
        val settings = settingsStore.settings.first()
        val mode = WebSearchMode.fromStorage(settings.webSearchMode)

        if (mode == WebSearchMode.LOCAL_PROXY) {
            val started = System.currentTimeMillis()
            val results = local.search(query, maxResults, timeRange)
            android.util.Log.i(
                "AIH-SEARCH",
                "mode=local backend=${local.id} results=${results.size} ms=${System.currentTimeMillis() - started}",
            )
            return SearchOutcome(results, local.id)
        }

        val provider = WebSearchProvider.fromStorage(settings.webSearchProvider)
        val primary = try { build(provider, settings.webSearchEndpoint, settings.webSearchKeyRef) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        if (primary == null) {
            val results = local.search(query, maxResults, timeRange)
            android.util.Log.w("AIH-SEARCH", "mode=api provider=${provider.storageKey} configured=false backend=${local.id}")
            return SearchOutcome(results, local.id, "${provider.storageKey} API 未配置，已降级本地代理")
        }
        return try {
            val started = System.currentTimeMillis()
            val results = primary.search(query, maxResults, timeRange)
            if (results.isNotEmpty()) {
                android.util.Log.i(
                    "AIH-SEARCH",
                    "mode=api backend=${primary.id} results=${results.size} ms=${System.currentTimeMillis() - started}",
                )
                SearchOutcome(results, primary.id)
            } else {
                val fallback = local.search(query, maxResults, timeRange)
                android.util.Log.w("AIH-SEARCH", "mode=api backend=${primary.id} empty=true fallback=${local.id}")
                SearchOutcome(fallback, local.id, "${primary.id} 未返回结果，已降级本地代理")
            }
        } catch (e: OutboundPrivacyDenied) { throw e }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val fallback = local.search(query, maxResults, timeRange)
            android.util.Log.w(
                "AIH-SEARCH",
                "mode=api backend=${primary.id} error=${e.javaClass.simpleName} fallback=${local.id}",
            )
            SearchOutcome(
                fallback,
                local.id,
                "${primary.id} 不可用（${e.message ?: e.javaClass.simpleName}），已降级本地代理",
            )
        }
    }

    private suspend fun build(
        provider: WebSearchProvider,
        endpoint: String,
        keyRef: String,
    ): SearchBackend = when (provider) {
        WebSearchProvider.DEEPSEEK -> {
            val target = deepSeekTarget()
            DeepSeekSearchBackend(api, target.first.baseUrl, target.first.id, target.second)
        }

        WebSearchProvider.TAVILY -> {
            val key = vault.get(keyRef)?.takeIf { it.isNotBlank() }
                ?: error("Tavily Key 未配置")
            TavilyBackend({ key }, baseUrl = endpoint.ifBlank { "https://api.tavily.com" })
        }

        WebSearchProvider.BRAVE -> {
            val key = vault.get(keyRef)?.takeIf { it.isNotBlank() }
                ?: error("Brave Key 未配置")
            BraveBackend({ key }, baseUrl = endpoint.ifBlank { "https://api.search.brave.com" })
        }

        WebSearchProvider.BOCHA -> {
            val key = vault.get(keyRef)?.takeIf { it.isNotBlank() }
                ?: error("博查 Key 未配置")
            BochaBackend({ key }, baseUrl = endpoint.ifBlank { "https://api.bochaai.com" })
        }

        WebSearchProvider.SEARXNG -> {
            require(endpoint.startsWith("http")) { "SearXNG 实例地址未配置" }
            SearXNGBackend(endpoint)
        }
    }

    private suspend fun deepSeekTarget(): Pair<dev.aiharness.core.data.db.ProviderEntity, String> {
        val all = providers.observeProviders().first()
        for (provider in all) {
            if (!DeepSeekSupport.isDeepSeek(provider.baseUrl)) continue
            val key = providers.apiKeyFor(provider)?.takeIf { it.isNotBlank() } ?: continue
            return provider to key
        }
        error("DeepSeek 官方 Key 不可用")
    }
}

/** DeepSeek 搜索 API → 统一搜索结果。 */
private class DeepSeekSearchBackend(
    private val api: DeepSeekApi,
    private val baseUrl: String,
    private val accountId: String,
    private val key: String,
) : SearchBackend {
    override val id = "deepseek"

    override suspend fun search(query: String, maxResults: Int, timeRange: String?): List<SearchResult> {
        OutboundPrivacy.check(OutboundRecipient.endpoint("DeepSeek", baseUrl, accountId, key), fingerprint(query))
        return api.search(baseUrl, key, query, maxResults.coerceIn(1, 50), needContent = false).map { item ->
            SearchResult(
                title = item.title.ifBlank { item.url },
                url = item.url,
                snippet = item.summary.ifBlank { item.snippet },
                publishedDate = item.date,
            )
        }
    }
}
