package dev.aiharness.agent

/**
 * 搜索预算（计划书 §4.6、08 分册 §4，PocketPal searchBudget 同款）。
 *
 * 单次 agent 任务内：搜索次数上限（默认 5）、read_url 次数上限（默认 8）、总注入 token 上限。
 * 超限工具返回「预算用尽，请基于已有资料回答」。按渲染后文本计费；URL 宁丢不截。
 * 非线程安全（单任务循环内串行消费）；并行工具场景由循环层守卫。
 */
class SearchBudget(
    maxSearches: Int = 5,
    maxReads: Int = 8,
    maxInjectedTokens: Int = 8000,
    /** 注入文本 token 估算（默认 4 字符/token，与 core-context 启发式同口径起步）。 */
    private val tokenEstimator: (String) -> Int = { it.length / 4 },
) {
    var maxSearches: Int = maxSearches
        private set
    var maxReads: Int = maxReads
        private set
    var maxInjectedTokens: Int = maxInjectedTokens
        private set
    var contentBlocked: Boolean = false
        private set
    var searchesUsed: Int = 0
        private set
    var readsUsed: Int = 0
        private set
    var injectedTokens: Int = 0
        private set

    val searchExhausted: Boolean get() = searchesUsed >= maxSearches
    val readExhausted: Boolean get() = readsUsed >= maxReads

    /** 尝试消费一次搜索额度；超限返回 false（不消费）。 */
    fun tryConsumeSearch(): Boolean {
        if (searchExhausted) return false
        searchesUsed++
        return true
    }

    /** 尝试消费一次 read_url 额度；超限返回 false。 */
    fun tryConsumeRead(): Boolean {
        if (readExhausted) return false
        readsUsed++
        return true
    }

    internal fun refundUnsentSearch() { check(searchesUsed > 0); searchesUsed-- }
    internal fun refundUnsentRead() { check(readsUsed > 0); readsUsed-- }

    /** 尝试计入注入 token；超总上限返回 false（整条丢弃，URL 宁丢不截）。 */
    fun tryConsumeTokens(text: String): Boolean {
        val t = tokenEstimator(text)
        if (t > maxInjectedTokens - injectedTokens) {
            contentBlocked = true
            return false
        }
        injectedTokens += t
        return true
    }

    internal fun useState(state: dev.aiharness.core.session.TaskBudgetState) {
        maxSearches = state.searchLimit
        maxReads = state.readLimit
        maxInjectedTokens = state.contentLimit
        searchesUsed = state.searches
        readsUsed = state.reads
        injectedTokens = state.contentTokens
        contentBlocked = state.contentBlocked
    }

    internal fun snapshot(base: dev.aiharness.core.session.TaskBudgetState) = base.copy(
        searches = searchesUsed, searchLimit = maxSearches, reads = readsUsed, readLimit = maxReads,
        contentTokens = injectedTokens, contentLimit = maxInjectedTokens, contentBlocked = contentBlocked,
    )

    fun exhaustedMessage(): String = "任务预算用尽。需要更多额度时请提示用户在聊天里发出增加限额指令；不要自行提额或反复调用。"
}