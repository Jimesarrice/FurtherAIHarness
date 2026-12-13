package dev.aiharness.engine.cloud

/**
 * Anthropic 兼容供应商认证模式（04 分册 §1）。
 * 官方与大多数兼容端点用 x-api-key；部分网关同时接受 Bearer，可配置切换。
 */
enum class AnthropicAuthMode { X_API_KEY, BEARER }

/**
 * Anthropic 兼容供应商配置。
 *
 * 密钥纪律（计划书安全约束，与 [OpenAiCompatConfig] 同款）：
 * - 本模块**不持有**明文密钥，只持有取钥 lambda；Android 侧由 core-data 的 Keystore 引用实现，
 *   桌面测试注入假值或 null。
 * - [toString] 刻意排除 lambda 与一切可能携带密钥的字段，日志/导出永不出现明文。
 * - 适配器在错误消息回显前还会做一次密钥值替换（见 AnthropicAdapter.redact）。
 *
 * @property baseUrl 含版本前缀的基址，如 `https://api.anthropic.com/v1`、
 *           兼容网关 `https://gateway.example.com/anthropic/v1`；尾斜杠自动归一。
 *           适配器在其后拼 `/messages`、`/models`、`/messages/count_tokens`。
 * @property thinkingForm 思考形态（按模型家族选，见 [AnthropicThinkingForm]），默认新家族 ADAPTIVE。
 * @property anthropicVersion 必填请求头 anthropic-version 的值，官方稳定版 2023-06-01。
 */
data class AnthropicConfig(
    val baseUrl: String,
    val apiKeyProvider: () -> String? = { null },
    val thinkingForm: AnthropicThinkingForm = AnthropicThinkingForm.ADAPTIVE,
    val authMode: AnthropicAuthMode = AnthropicAuthMode.X_API_KEY,
    val anthropicVersion: String = "2023-06-01",
    val connectTimeoutMs: Long = 15_000,
    /** SSE 相邻数据块之间的读超时；思考模型长静默需要宽裕值。 */
    val readTimeoutMs: Long = 180_000,
    val extraHeaders: Map<String, String> = emptyMap(),
    /** Null preserves legacy request sampling. An empty object uses provider defaults. */
    val generation: CloudGenerationOptions? = null,
) {
    init {
        require(baseUrl.startsWith("http://") || baseUrl.startsWith("https://")) {
            "baseUrl 必须以 http:// 或 https:// 开头：$baseUrl"
        }
    }

    val normalizedBaseUrl: String = baseUrl.trimEnd('/')

    override fun toString(): String =
        "AnthropicConfig(baseUrl=$normalizedBaseUrl, thinkingForm=$thinkingForm, authMode=$authMode, anthropicVersion=$anthropicVersion)"
}