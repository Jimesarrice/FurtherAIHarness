package dev.aiharness.agent

import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.*

class SearchFilterTest {
    private class Backend:SearchBackend {
        override val id="local-test"
        var query=""
        override suspend fun search(query:String,maxResults:Int,timeRange:String?):List<SearchResult>{this.query=query;return listOf(
            SearchResult("中文资料","https://docs.example.com/a","官方中文说明"),SearchResult("English only","https://docs.example.com/b","English noise"),SearchResult("中文广告","https://ads.example.com/c","广告"),SearchResult("中文无关","https://example.com.evil.test/d","伪装域名"))}
    }
    @Test fun languageAndDomainFiltersRemoveNoiseAndSuffixSpoofing()=runTest{
        val backend=Backend();val result=WebSearchTool(backend,SearchBudget()).run("""{"query":"资料","language":"zh","domains":["example.com"],"exclude_domains":["ads.example.com"]}""")
        assertFalse(result.isError,result.content);assertTrue(result.content.contains("中文资料"));assertFalse(result.content.contains("English only"));assertFalse(result.content.contains("中文广告"));assertFalse(result.content.contains("evil.test"));assertTrue(backend.query.contains("site:example.com"))
    }
    @Test fun invalidDomainIsRejectedBeforeConsumingSearch()=runTest{
        val budget=SearchBudget();val result=WebSearchTool(Backend(),budget).run("""{"query":"test","domains":["https://example.com/path"]}""")
        assertTrue(result.isError);assertEquals(0,budget.searchesUsed)
    }
}
