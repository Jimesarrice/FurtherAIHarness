package dev.aiharness.core.context

import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Token 计量（07 分册 §1.1）：字符启发式（英 4/中 1.5）× 安全 1.2、消息估算、usage 回填校准、图片估算。
 */
class TokenMeterTest {

    private val meter = TokenMeter()

    // ── 启发式估算 ──────────────────────────────────────────────────────────

    @Test
    fun emptyIsZero() {
        assertEquals(0, meter.estimate(""))
        assertEquals(0, meter.estimateMessages(emptyList()))
    }

    @Test
    fun englishHeuristic() {
        // "hello world" = 11 latin → 11/4=2.75 ×1.2=3.3 → ceil 4
        assertEquals(4, meter.estimate("hello world"))
        assertEquals(1, meter.estimate("a"))
    }

    @Test
    fun chineseHeuristic() {
        // "你好世界" = 4 CJK → 4/1.5=2.667 ×1.2=3.2 → ceil 4
        assertEquals(4, meter.estimate("你好世界"))
    }

    @Test
    fun chineseDenserThanEnglishPerChar() {
        // 同样 40 字符：中文 token 远多于英文（密度差异，禁止一刀切）
        val en = meter.estimate("a".repeat(40))
        val zh = meter.estimate("中".repeat(40))
        assertTrue(zh > en, "中文 40 字应比英文 40 字符 token 多：zh=$zh en=$en")
    }

    @Test
    fun cjkDetection() {
        assertTrue(TokenMeter.isCjk('中'))
        assertTrue(TokenMeter.isCjk('あ'))   // 平假名
        assertTrue(TokenMeter.isCjk('한'))   // 谚文
        assertFalse(TokenMeter.isCjk('a'))
        assertFalse(TokenMeter.isCjk(' '))
    }

    @Test
    fun messageEstimateIncludesOverhead() {
        val msgs = listOf(ChatMessage(Role.USER, "hello world"), ChatMessage(Role.ASSISTANT, "你好世界"))
        // raw = (2.75+4)+(2.6667+4)=13.4167 ×1.2=16.1 → ceil 17
        assertEquals(17, meter.estimateMessages(msgs))
        assertTrue(meter.estimateMessages(msgs) > meter.estimate("hello world") + meter.estimate("你好世界"))
    }

    // ── usage 回填校准 ──────────────────────────────────────────────────────

    @Test
    fun calibrationConvergesTowardRatio() {
        val m = TokenMeter()
        val msgs = listOf(ChatMessage(Role.USER, "hello world")) // raw = 2.75+4 = 6.75
        assertEquals(1.0, m.calibrationFactor)
        m.calibrate(msgs, actualInputTokens = 27) // ratio=4.0 → EMA 1.0×0.7+4.0×0.3=1.9
        assertEquals(1.9, m.calibrationFactor, 1e-9)
    }

    @Test
    fun calibrationIgnoresInvalidSamples() {
        val m = TokenMeter()
        m.calibrate(emptyList(), 100)            // raw=0 → 不更新
        assertEquals(1.0, m.calibrationFactor)
        m.calibrate(listOf(ChatMessage(Role.USER, "hi")), 0) // actual≤0 → 不更新
        assertEquals(1.0, m.calibrationFactor)
    }

    @Test
    fun calibrationClamped() {
        val m = TokenMeter()
        m.resetCalibration(5.0)
        assertEquals(2.0, m.calibrationFactor)
        m.resetCalibration(0.1)
        assertEquals(0.5, m.calibrationFactor)
    }

    @Test
    fun calibrationAffectsEstimate() {
        val m = TokenMeter()
        val before = m.estimate("hello world")
        m.resetCalibration(2.0)
        val after = m.estimate("hello world")
        assertTrue(after > before, "校准系数抬高应增估算：before=$before after=$after")
    }

    // ── 图片附件估算 ────────────────────────────────────────────────────────

    @Test
    fun imageOpenAiLowFlat() {
        assertEquals(85, TokenMeter.estimateImageTokens(100, 100, ImageTokenStyle.OPENAI_LOW))
        assertEquals(85, TokenMeter.estimateImageTokens(4096, 4096, ImageTokenStyle.OPENAI_LOW))
    }

    @Test
    fun imageAnthropicArea() {
        // 1000×1000 / 750 = 1333
        assertEquals(1333, TokenMeter.estimateImageTokens(1000, 1000, ImageTokenStyle.ANTHROPIC))
    }

    @Test
    fun imageOpenAiHighTiles() {
        // 512×512 → 1 tile → 170+85=255
        assertEquals(255, TokenMeter.estimateImageTokens(512, 512, ImageTokenStyle.OPENAI_HIGH))
        // 2048×2048 → 短边 768 → 2×2=4 tiles → 680+85=765
        assertEquals(765, TokenMeter.estimateImageTokens(2048, 2048, ImageTokenStyle.OPENAI_HIGH))
    }

    @Test
    fun imageInvalidZero() {
        assertEquals(0, TokenMeter.estimateImageTokens(0, 100, ImageTokenStyle.ANTHROPIC))
        assertEquals(0, TokenMeter.estimateImageTokens(-1, 100, ImageTokenStyle.OPENAI_HIGH))
    }
}