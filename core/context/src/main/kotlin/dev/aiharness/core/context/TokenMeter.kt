package dev.aiharness.core.context

import dev.aiharness.core.engine.ChatMessage
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Token 计量（计划书 §4.4、07 分册 §1.1）。
 *
 * 精度排序：供应商 count_tokens（精确）> usage 回填校准（事后精确）> 本地 tokenizer > 字符启发式（兜底）。
 * 本模块提供**所有后端通用的兜底启发式 + usage 回填校准**：
 * - 启发式：英文 ≈4 字符/token、中文 ≈1.5 汉字/token（07 分册 §1.1 二级参考值），× 安全系数 1.2 做预算；
 * - 校准：每次响应用真实 input tokens 回填，EMA 平滑收敛系数（DSH token-meter 同款起步）。
 *
 * 端侧精确计走 llama_tokenize（engine-local）、云端 Anthropic count_tokens（engine-cloud），
 * 不在本模块；本模块是纯 JVM 估算器，禁止只按字数一刀切（不同语言 token 密度差异巨大）。
 */
class TokenMeter(
    private val latinCharsPerToken: Double = 4.0,
    private val cjkCharsPerToken: Double = 1.5,
    /** 预算安全系数（启发式偏保守，宁多估勿少估）。 */
    val safetyFactor: Double = 1.2,
    /** 每条消息的角色/格式开销（OpenAI 经验值 ≈4 token/消息）。 */
    private val perMessageOverhead: Int = 4,
    /** 校准 EMA 平滑系数（0..1，越大越跟最新样本）。 */
    private val calibrationAlpha: Double = 0.3,
) {
    /** 校准系数（初始 1.0；usage 回填后收敛，钳制防 runaway）。 */
    @Volatile
    var calibrationFactor: Double = 1.0
        private set

    /** 原始启发式（不含安全系数/校准），用于校准比值。 */
    fun rawEstimate(text: String): Double {
        if (text.isEmpty()) return 0.0
        var cjk = 0
        var other = 0
        for (ch in text) {
            if (isCjk(ch)) cjk++ else other++
        }
        return cjk / cjkCharsPerToken + other / latinCharsPerToken
    }

    /** 估算单段文本 token（含安全系数 × 校准，向上取整，非空至少 1）。 */
    fun estimate(text: String): Int {
        if (text.isEmpty()) return 0
        return max(1, ceil(rawEstimate(text) * safetyFactor * calibrationFactor).toInt())
    }

    /** 原始消息估算（含每消息开销，不含安全/校准）。 */
    fun rawEstimateMessages(messages: List<ChatMessage>): Double =
        messages.sumOf { rawEstimate(it.content) + perMessageOverhead }

    /** 估算消息列表 token（含安全系数 × 校准）。 */
    fun estimateMessages(messages: List<ChatMessage>): Int {
        if (messages.isEmpty()) return 0
        return max(0, ceil(rawEstimateMessages(messages) * safetyFactor * calibrationFactor).toInt())
    }

    /**
     * usage 回填校准：用真实 input tokens 调整系数（EMA）。
     * 比值 = 真实 / 原始估算（不含安全系数），使后续 estimate ≈ 真实 × 安全系数（预算偏保守）。
     * 样本无效（估算 0 或真实 ≤0）时不更新。系数钳制 [0.5, 2.0]。
     */
    fun calibrate(messages: List<ChatMessage>, actualInputTokens: Int) {
        val raw = rawEstimateMessages(messages)
        if (raw <= 0.0 || actualInputTokens <= 0) return
        val ratio = actualInputTokens / raw
        val updated = calibrationFactor * (1 - calibrationAlpha) + ratio * calibrationAlpha
        calibrationFactor = min(2.0, max(0.5, updated))
    }

    /** 直接用比值重置校准（测试/冷启动用）。 */
    fun resetCalibration(factor: Double = 1.0) {
        calibrationFactor = min(2.0, max(0.5, factor))
    }

    companion object {
        /** CJK 表意文字 + 假名 + 谚文（中文/日文/韩文密度高，按 cjk 计）。 */
        fun isCjk(ch: Char): Boolean {
            val c = ch.code
            return (c in 0x4E00..0x9FFF) ||   // CJK 统一表意
                (c in 0x3400..0x4DBF) ||      // 扩展 A
                (c in 0x3040..0x30FF) ||      // 平假名/片假名
                (c in 0xAC00..0xD7AF)         // 谚文音节
        }

        /**
         * 图片附件 token 估算（07 分册 §1.2，计入固定开销）。
         * - OpenAI detail:high：缩放到 2048 内→短边 768→512px 块数 ×170 + 85；
         * - OpenAI detail:low：固定 85；
         * - Anthropic：≈ (w×h)/750。
         */
        fun estimateImageTokens(width: Int, height: Int, style: ImageTokenStyle): Int {
            if (width <= 0 || height <= 0) return 0
            return when (style) {
                ImageTokenStyle.OPENAI_LOW -> 85
                ImageTokenStyle.ANTHROPIC -> max(1, (width.toLong() * height.toLong() / 750L).toInt())
                ImageTokenStyle.OPENAI_HIGH -> {
                    // 1) 缩放到 2048×2048 内（保持比例）
                    var w = width.toDouble()
                    var h = height.toDouble()
                    val scaleToFit = min(1.0, 2048.0 / maxOf(w, h))
                    w *= scaleToFit; h *= scaleToFit
                    // 2) 短边缩到 768
                    val scaleShort = 768.0 / minOf(w, h)
                    if (scaleShort < 1.0) { w *= scaleShort; h *= scaleShort }
                    // 3) 512px 块数
                    val tiles = ceil(w / 512.0).toInt() * ceil(h / 512.0).toInt()
                    170 * tiles + 85
                }
            }
        }
    }
}

/** 图片 token 估算风格（按供应商规则）。 */
enum class ImageTokenStyle { OPENAI_HIGH, OPENAI_LOW, ANTHROPIC }