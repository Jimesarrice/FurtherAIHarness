package dev.aiharness.core.session

enum class TaskLimit { TOOLS, SEARCH, READ, CONTENT }

data class TaskBudgetState(
    val toolRounds: Int = 0,
    val toolLimit: Int = 25,
    val searches: Int = 0,
    val searchLimit: Int = 5,
    val reads: Int = 0,
    val readLimit: Int = 8,
    val contentTokens: Int = 0,
    val contentLimit: Int = 8_000,
    val contentBlocked: Boolean = false,
    val videoWorkflow: Boolean = false,
) {
    fun exhausted(): Set<TaskLimit> = buildSet {
        if (toolRounds >= toolLimit) add(TaskLimit.TOOLS)
        if (searches >= searchLimit) add(TaskLimit.SEARCH)
        if (reads >= readLimit) add(TaskLimit.READ)
        if (contentBlocked || contentTokens >= contentLimit) add(TaskLimit.CONTENT)
    }
}
