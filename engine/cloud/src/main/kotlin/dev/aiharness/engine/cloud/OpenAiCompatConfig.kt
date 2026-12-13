package dev.aiharness.engine.cloud

/**
 * OpenAI 兼容供应商配置。
 *
 * 密钥纪律（计划书安全约束）：
 * - 本模块**不持有**明文密钥，只持有取钥 lambda；Android 侧由 core-data 的
 *   Keystore 引用实现，桌面测试注入假值或 null（Ollama 无需密钥）。
 * - [toString] 刻意排除 lambda 与一切可能携带密钥的字段，日志/导出永不出现明文。
 * - 适配器在错误消息回显前还会做一次密钥值替换（见 OpenAiCompatAdapter.redact）。
 *
 * @property baseUrl 含版本前缀的基址，如 `http://127.0.0.1:11434/v1`、
 *           `https://api.openai.com/v1`；尾斜杠自动归一。
 */
data class OpenAiCompatConfig(
    val baseUrl: String,
    val apiKeyProvider: () -> String? = { null },
    val thinkingProfile: ThinkingProfile = ThinkingProfile.OPENAI_STANDARD,
    val connectTimeoutMs: Long = 15_000,
    /** SSE 相邻数据块之间的读超时；思考模型长静默需要宽裕值。 */
    val readTimeoutMs: Long = 180_000,
    val extraHeaders: Map<String, String> = emptyMap(),
    /**
     * true 时把思考开关作为 `chat_template_kwargs.enable_thinking` 发送
     * （llama.cpp 系服务端，如 BigMoeOnEdge / llama-server）。
     */
    val useChatTemplateThinking: Boolean = false,
    /** Explicit chat-only protocol, for integrations such as llama.cpp. */
    val chatCompletionsOnly: Boolean = false,
    /** Explicit Responses protocol. With both protocol flags false, routing is automatic. */
    val responsesOnly: Boolean = false,
    /** Null preserves legacy request sampling. An empty object uses provider defaults. */
    val generation: CloudGenerationOptions? = null,
) {
    init {
        require(!(chatCompletionsOnly && responsesOnly)) { "只能显式选择一种 OpenAI 协议" }
    }

    internal val endpoint = requireNotNull(OpenAiUrlPolicy.parse(baseUrl)) {
        "需要 HTTPS 或明确的本地 HTTP 地址（RFC1918 IPv4、IPv6 ULA 或本机地址）"
    }
    val normalizedBaseUrl: String = endpoint.baseUrl

    override fun toString(): String =
        "OpenAiCompatConfig(baseUrl=$normalizedBaseUrl, thinkingProfile=$thinkingProfile)"
}