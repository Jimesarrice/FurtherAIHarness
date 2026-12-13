package dev.aiharness.agent

import dev.aiharness.core.engine.LlmErrorCode
import dev.aiharness.core.engine.LlmFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 重试策略（计划书 §4.2）：指数退避 / 封顶 / jitter / 尊重 Retry-After / retryable 判定。 */
class RetryPolicyTest {

    private val noJitter = RetryPolicy(jitter = 0.0)

    @Test
    fun exponentialBackoff() {
        assertEquals(500L, noJitter.backoffMs(0))
        assertEquals(1000L, noJitter.backoffMs(1))
        assertEquals(2000L, noJitter.backoffMs(2))
        assertEquals(4000L, noJitter.backoffMs(3))
        assertEquals(8000L, noJitter.backoffMs(4))
    }

    @Test
    fun cappedAtMaxDelay() {
        assertEquals(10_000L, noJitter.backoffMs(5))
        assertEquals(10_000L, noJitter.backoffMs(10))
    }

    @Test
    fun respectsRetryAfter() {
        // Retry-After 5000ms > 指数 500ms → 取 5000
        assertEquals(5000L, noJitter.backoffMs(0, retryAfterMs = 5000))
        // Retry-After 100ms < 指数 500ms → 取 500
        assertEquals(500L, noJitter.backoffMs(0, retryAfterMs = 100))
    }

    @Test
    fun jitterWithinBounds() {
        val policy = RetryPolicy(jitter = 0.1)
        repeat(50) {
            val b = policy.backoffMs(0)
            assertTrue(b in 450..550, "jitter 应在 ±10%：$b")
        }
    }

    @Test
    fun isRetryableFollowsFailureFlag() {
        val policy = RetryPolicy()
        assertTrue(policy.isRetryable(LlmFailure(LlmErrorCode.RATE_LIMIT, "限流", retryable = true)))
        assertTrue(policy.isRetryable(LlmFailure(LlmErrorCode.SERVER, "5xx", retryable = true)))
        assertFalse(policy.isRetryable(LlmFailure(LlmErrorCode.INVALID_REQUEST, "400", retryable = false)))
        assertFalse(policy.isRetryable(LlmFailure(LlmErrorCode.AUTH, "401", retryable = false)))
    }

    @Test
    fun defaults() {
        val p = RetryPolicy()
        assertEquals(5, p.maxRetries)
        assertEquals(500L, p.initialDelayMs)
        assertEquals(10_000L, p.maxDelayMs)
    }
}