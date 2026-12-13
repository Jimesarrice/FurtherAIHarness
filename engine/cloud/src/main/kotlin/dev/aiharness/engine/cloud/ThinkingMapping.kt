package dev.aiharness.engine.cloud

import dev.aiharness.core.engine.ThinkingLevel

/**
 * 思考强度档位 → OpenAI 兼容 `reasoning_effort` 映射（05 分册 §2）。
 *
 * 本批只落「发送值」主映射 + 降级链数据；400 撞墙后的自动降级探测与
 * 能力档案回写属 M1 后续（05 分册 §3），缺口记录在交付报告。
 */
enum class ThinkingProfile {
    /** OpenAI 官方 Chat Completions（05 分册 §2.1 主列）。 */
    OPENAI_STANDARD,

    /**
     * 本地 Ollama OpenAI 兼容端点。
     * 实证（2026-11-12，Ollama 0.40.11 + Q3.5-9B:latest）：
     * low/medium/high/xhigh/max/none/minimal 七值全部 HTTP 200；
     * `none` 确实关闭思考（直接出正文）；`minimal` 仍思考 → 不用作 off 的降级值。
     */
    OLLAMA,

    /** 不支持思考的模型：剥离参数（05 分册 §3 兜底）。 */
    STRIP,
}

/** 一个档位的发送值与有序降级链（链上值仅在探测/手工覆盖后使用，本批不自动撞墙重试）。 */
data class EffortMapping(val primary: String, val fallbacks: List<String> = emptyList())

object ThinkingMapper {

    fun map(level: ThinkingLevel, profile: ThinkingProfile): EffortMapping? = when (profile) {
        ThinkingProfile.STRIP -> null
        ThinkingProfile.OPENAI_STANDARD -> when (level) {
            ThinkingLevel.DEFAULT -> null
            ThinkingLevel.OFF -> EffortMapping("none", listOf("minimal"))
            ThinkingLevel.LOW -> EffortMapping("low", listOf("minimal"))
            ThinkingLevel.MEDIUM -> EffortMapping("medium", listOf("low"))
            ThinkingLevel.HIGH -> EffortMapping("high")
            ThinkingLevel.VERY_HIGH -> EffortMapping("xhigh", listOf("high"))
            ThinkingLevel.MAX -> EffortMapping("max", listOf("xhigh", "high"))
        }
        ThinkingProfile.OLLAMA -> when (level) {
            ThinkingLevel.DEFAULT -> null
            ThinkingLevel.OFF -> EffortMapping("none")
            ThinkingLevel.LOW -> EffortMapping("low")
            ThinkingLevel.MEDIUM -> EffortMapping("medium")
            ThinkingLevel.HIGH -> EffortMapping("high")
            ThinkingLevel.VERY_HIGH -> EffortMapping("xhigh")
            ThinkingLevel.MAX -> EffortMapping("max")
        }
    }
}