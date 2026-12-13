package dev.aiharness.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 搜索预算（08 分册 §4，PocketPal searchBudget）：search≤5 / read≤8 / 注入 token 上限。 */
class SearchBudgetTest {

    @Test
    fun searchLimit() {
        val b = SearchBudget(maxSearches = 5)
        repeat(5) { assertTrue(b.tryConsumeSearch()) }
        assertFalse(b.tryConsumeSearch(), "第 6 次搜索应超限")
        assertTrue(b.searchExhausted)
        assertEquals(5, b.searchesUsed)
    }

    @Test
    fun readLimit() {
        val b = SearchBudget(maxReads = 8)
        repeat(8) { assertTrue(b.tryConsumeRead()) }
        assertFalse(b.tryConsumeRead(), "第 9 次读取应超限")
        assertTrue(b.readExhausted)
        assertEquals(8, b.readsUsed)
    }

    @Test
    fun tokenCap() {
        val b = SearchBudget(maxInjectedTokens = 100, tokenEstimator = { it.length })
        assertTrue(b.tryConsumeTokens("a".repeat(60)))
        assertTrue(b.tryConsumeTokens("b".repeat(40)))
        assertFalse(b.tryConsumeTokens("c".repeat(1)), "超总上限应整条丢弃")
        assertEquals(100, b.injectedTokens)
    }

    @Test
    fun defaults() {
        val b = SearchBudget()
        assertEquals(5, b.maxSearches)
        assertEquals(8, b.maxReads)
        assertEquals(8000, b.maxInjectedTokens)
    }

    @Test
    fun exhaustedMessageNonBlank() {
        assertTrue(SearchBudget().exhaustedMessage().contains("预算用尽"))
    }

    @Test
    fun independentCounters() {
        val b = SearchBudget(maxSearches = 1, maxReads = 1)
        assertTrue(b.tryConsumeSearch())
        assertTrue(b.tryConsumeRead())
        assertFalse(b.tryConsumeSearch())
        assertFalse(b.tryConsumeRead())
    }
}