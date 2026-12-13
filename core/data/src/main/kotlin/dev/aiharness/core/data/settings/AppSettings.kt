package dev.aiharness.core.data.settings

import dev.aiharness.core.engine.PromptMode
import dev.aiharness.core.engine.ThinkingLevel

/**
 * 界面语言三态（计划书 §2.2 / §4.10：中文默认 + 英文切换）。
 *
 * SYSTEM 与 ZH 的区别：SYSTEM 交给系统 locale 决定（系统非中文时回落中文默认），
 * ZH 是用户显式锁定中文。持久化用 [storageKey]，不用枚举序号。
 */
enum class Language(val storageKey: String, val localeTag: String?) {
    ZH("zh", "zh-CN"),
    EN("en", "en"),
    SYSTEM("system", null),
    ;

    companion object {
        fun fromStorage(key: String?): Language =
            entries.firstOrNull { it.storageKey == key } ?: SYSTEM
    }
}

/**
 * 上下文上限的合法区间与钳制（R7）。
 *
 * 上限是**用户值**，最终生效值还要再与模型窗口取 min（计划书 §4.4），
 * 那一步在 core-context 里做；这里只保证用户输入本身不越界。
 * 上界取 1M：覆盖当前主流长窗口模型，再大对端侧无意义且会让滑杆失去精度。
 */
object ContextLimit {
    const val MIN: Int = 1024
    const val MAX: Int = 1_048_576
    const val DEFAULT: Int = 8192

    fun clamp(value: Int): Int = value.coerceIn(MIN, MAX)

    /**
     * 滑杆档位阶梯（计划书 §4.4「滑杆 + 数值输入」）。
     *
     * 1K→1M 跨三个数量级，线性滑杆会把常用区间（4K–32K）挤成几像素，
     * 所以滑杆走 2 的幂阶梯，任意值由数值输入框给（仍受 clamp 约束）。
     */
    val LADDER: List<Int> = listOf(
        1024, 2048, 4096, 8192, 16384, 32768, 65536, 131072, 262144, 524288, 1_048_576,
    )

    /** 任意值 → 最近的滑杆档位下标（用于打开设置页时把已存值落到滑杆上）。 */
    fun ladderIndex(value: Int): Int {
        val v = clamp(value)
        return LADDER.indices.minByOrNull { kotlin.math.abs(LADDER[it] - v) } ?: 0
    }
}

/**
 * 应用设置快照（DataStore 持久化，计划书 §5「设置走 DataStore」）。
 *
 * 不可变数据类：UI 拿到的永远是一致快照，不会读到半更新状态。
 * 默认值即「中文默认 + 跟随系统主题 + 中档思考」，与计划书口径一致。
 */
data class AppSettings(
    val themeMode: String = "system",
    val dynamicColor: Boolean = false,
    val language: String = Language.SYSTEM.storageKey,
    val contextLimit: Int = ContextLimit.DEFAULT,
    val defaultThinkingLevel: String = ThinkingLevel.DEFAULT.wireKey,
    /** DeepSeek 官方工具（Search/Fetch/OCR/Files/余额/模型）总开关；有有效 Key 时默认开启。 */
    val deepSeekToolsEnabled: Boolean = true,
    /** 非 DeepSeek 官方模型（其他云端 / 本地模型）是否仍可调用 DeepSeek 工具；默认关闭。 */
    val deepSeekToolsForOtherModels: Boolean = false,
    /** 新会话默认绑定的助手 id；null = 使用内置通用助手。 */
    val defaultAssistantId: String? = null,
    /** auto / standard / minimal / geek。 */
    val promptMode: String = PromptMode.AUTO.storageKey,
    val deepSeekContextLimit: Int = ContextPresets.DEEPSEEK_DEFAULT,
    val onlineContextLimit: Int = ContextPresets.ONLINE_DEFAULT,
    val localContextLimit: Int = ContextPresets.LOCAL_DEFAULT,
    /** 在线模型的默认思考档；DEFAULT = 不发送参数。DeepSeek 另由模型自动取 HIGH。 */
    val onlineThinkingLevel: String = ThinkingLevel.DEFAULT.wireKey,
    /** Geek 系统提示词覆盖值；空值使用内置提示词。 */
    val geekSystemPrompt: String = "",
    /** Geek 模式启用的 Skill id。 */
    val geekSkills: String = "",
    /** 每种模式的工具覆盖值：空字符串使用默认，[] 显式关闭所有工具。 */
    val geekTools: String = "",
    val standardTools: String = "",
    val minimalTools: String = "",
    /** 用户自定义 Skill（JSON 数组）。 */
    val customSkillsJson: String = "[]",
    /** 用户配置的 MCP 服务器（JSON 数组）。 */
    val mcpServersJson: String = "[]",
    /** 禁用的 MCP 工具（暴露名，逗号分隔）；空 = 全部启用。 */
    val mcpDisabledTools: String = "",
    /** Web 搜索：api / local。API 失败自动降级本地代理。 */
    val webSearchMode: String = WebSearchMode.API.storageKey,
    /** deepseek / tavily / brave / bocha / searxng。 */
    val webSearchProvider: String = WebSearchProvider.DEEPSEEK.storageKey,
    /** 非 DeepSeek 供应商的可选 API 端点；SearXNG 必填。 */
    val webSearchEndpoint: String = "",
    /** 非 DeepSeek 搜索 API 的 Keystore 引用；明文不落 DataStore。 */
    val webSearchKeyRef: String = "",
    /** 在线语音供应商 ID；空表示按语音能力自动选择。 */
    val audioProviderId: String = "",
    val asrModel: String = "whisper-1",
    val ttsModel: String = "tts-1",
    val ttsVoice: String = "alloy",
    val ttsBackend: String = "online",
    val qwenTtsVoice: String = "base",
    val dictationStreamingOnly: Boolean = false,
    val dictationAutoSend: Boolean = false,
    val realtimeDictation: RealtimeDictationSettings = RealtimeDictationSettings(),
    val localDictationRoute: DictationRoutePreference = DictationRoutePreference.SYSTEM,
    val defaultDictationRoute: DictationRoutePreference = DictationRoutePreference.SYSTEM,
    val runGlowEnabled: Boolean = true,
    val runGlowIntensity: String = "medium",
    val homeTouchGlowEnabled: Boolean = true,
    val localContentPrivacy: LocalContentPrivacy = LocalContentPrivacy.ALLOW,
    // Older releases allowed choosing online meeting ASR when a provider was configured.
    val meetingCloudAudioEnabled: Boolean = true,
    val localContentPrivacyRevision: Long = 0L,
    val localContentPrivacyExplicit: Boolean = false,
    val localContentPrivacyReadable: Boolean = true,
    val chatPetEnabled: Boolean = false,
    val liquidGlassEnabled: Boolean = false,
    /** True when the user selected a synthesis backend, including the default-valued online option. */
    val ttsBackendExplicit: Boolean = false,
) {
    /** 解析后的语言；未知值回落 SYSTEM。 */
    val languageEnum: Language get() = Language.fromStorage(language)

    /** 解析后的档位；未知值回落 DEFAULT（供应商默认）。 */
    val thinkingLevelEnum: ThinkingLevel get() = ThinkingLevel.fromWire(defaultThinkingLevel)

    val promptModeEnum: PromptMode get() = PromptMode.fromStorage(promptMode)

    fun promptModeFor(local: Boolean): PromptMode = when (promptModeEnum) {
        PromptMode.AUTO -> if (local) PromptMode.MINIMAL else PromptMode.STANDARD
        else -> promptModeEnum
    }

    companion object {
        val DEFAULT: AppSettings = AppSettings()
    }
}