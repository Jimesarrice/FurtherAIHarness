package dev.aiharness.agent

import dev.aiharness.core.session.TaskBudgetState
import dev.aiharness.core.session.TaskLimit

class TaskBudgetCommand private constructor(val limit: TaskLimit?, private val amount: Long?, private val absolute: Boolean) {
    internal fun target(state: TaskBudgetState) = limit ?: state.exhausted().firstOrNull() ?: TaskLimit.TOOLS

    internal fun raisedLimit(kind: TaskLimit, current: Int): Int {
        val maximum = when (kind) {
            TaskLimit.TOOLS -> 96
            TaskLimit.SEARCH -> 30
            TaskLimit.READ -> 50
            TaskLimit.CONTENT -> 32_000
        }
        val increment = when (kind) {
            TaskLimit.TOOLS -> 10L
            TaskLimit.SEARCH -> 3L
            TaskLimit.READ -> 5L
            TaskLimit.CONTENT -> 4_000L
        }
        val requested = if (absolute) amount ?: current.toLong() else current + (amount ?: increment).coerceAtMost(maximum.toLong())
        return maxOf(current, requested.coerceAtMost(maximum.toLong()).toInt())
    }

    companion object {
        private const val Kind = "工具轮次|工具|搜索|网页读取|读取|读网页|资料注入|注入|tools|search|read|content"
        private val prefix = Regex("^(?:请)?(?:把|将)?(?:(?<kind>$Kind)(?:的)?(?:次?数|限额|额度|预算|上限)?)(?<op>增加|提高|上调|追加)(?<to>到|至|为)?(?:\\+?(?<amount>\\d{1,9})(?:次|轮|个|tokens?|令牌)?)?$", RegexOption.IGNORE_CASE)
        private val leading = Regex("^(?:请)?(?:给本任务|为本任务|给我)?(?<op>增加|提高|上调|追加)(?<kind>$Kind)?(?:的)?(?:限额|额度|预算|上限)(?<to>到|至|为)?(?:\\+?(?<amount>\\d{1,9})(?:次|轮|个|tokens?|令牌)?)?$", RegexOption.IGNORE_CASE)
        private val leadingAmount = Regex("^(?:请)?(?:再)?(?:增加|追加)(?<amount>\\d{1,9})(?:次|轮|个|tokens?|令牌)(?<kind>$Kind)?(?:的)?(?:限额|额度|预算|上限)?$", RegexOption.IGNORE_CASE)
        private val slash = Regex("^/budget(?<kind>tools|search|read|content)(?<op>[+=])(?<amount>\\d{1,9})$", RegexOption.IGNORE_CASE)
        private val continuation = Regex("(?:[,，。；;]?然后继续(?:任务|执行)?|[,，。；;]继续(?:任务|执行)?)[。.!！]*$")

        fun parse(text: String): TaskBudgetCommand? {
            val command = text.trim().replace("\\s+".toRegex(), "").replace(continuation, "").trimEnd('。', '.', '!', '！')
            val slashMatch = slash.matchEntire(command)
            val match = slashMatch ?: prefix.matchEntire(command) ?: leading.matchEntire(command) ?: leadingAmount.matchEntire(command) ?: return null
            val kind = when (match.groups["kind"]?.value?.lowercase()) {
                "工具轮次", "工具", "tools" -> TaskLimit.TOOLS
                "搜索", "search" -> TaskLimit.SEARCH
                "网页读取", "读取", "读网页", "read" -> TaskLimit.READ
                "资料注入", "注入", "content" -> TaskLimit.CONTENT
                else -> null
            }
            val amount = match.groups["amount"]?.value?.toLongOrNull()
            if (amount == 0L) return null
            val absolute = if (slashMatch != null) match.groups["op"]?.value == "="
                else if (leadingAmount.matches(command)) false else match.groups["to"] != null
            if (absolute && amount == null) return null
            return TaskBudgetCommand(kind, amount, absolute)
        }
    }
}

internal fun TaskLimit.displayName(): String = when (this) {
    TaskLimit.TOOLS -> "工具轮次"
    TaskLimit.SEARCH -> "搜索"
    TaskLimit.READ -> "网页读取"
    TaskLimit.CONTENT -> "资料注入"
}
