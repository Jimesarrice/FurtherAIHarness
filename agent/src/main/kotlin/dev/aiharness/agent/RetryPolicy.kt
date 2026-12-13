package dev.aiharness.agent

import dev.aiharness.core.engine.LlmFailure
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * 重试策略（计划书 §4.2，重试归循环层、适配器 0 重试）。
 *
 * 默认 maxRetries=5、initial 500ms、max 10s、jitter 0.1、指数退避尊重 Retry-After。
 * 重试意图先写事件日志再等待（Doze/杀进程后可恢复，见 AgentLoop 落库 LlmRetry）。
 * 400 参数类不重试（failure.retryable=false），走剥离参数降级（能力档案，后续）。
 */
data class RetryPolicy(
    val maxRetries: Int = 5,
    val initialDelayMs: Long = 500,
    val maxDelayMs: Long = 10_000,
    val jitter: Double = 0.1,
) {
    /** 是否可重试（由适配器归一化 retryable 决定：限流/瞬时网络/5xx）。 */
    fun isRetryable(failure: LlmFailure): Boolean = failure.retryable

    /**
     * 第 attempt 次重试的退避毫秒（attempt 0-based）：指数 initial×2^attempt，封顶 maxDelay，
     * 乘 jitter 因子 [1-jitter, 1+jitter]；若供应商给了 Retry-After 则取两者较大值（尊重之）。
     * random 可注入以便测试确定性。
     */
    fun backoffMs(attempt: Int, retryAfterMs: Long? = null, random: Random = Random.Default): Long {
        val exponential = initialDelayMs * 2.0.pow(attempt.toDouble())
        val capped = min(exponential, maxDelayMs.toDouble())
        val jitterFactor = 1.0 + (random.nextDouble() * 2 - 1) * jitter
        val base = (capped * jitterFactor).toLong().coerceAtLeast(0)
        return if (retryAfterMs != null) maxOf(base, retryAfterMs) else base
    }
}