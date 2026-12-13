package dev.aiharness.engine.cloud

/** Official standard API presets verified against linked vendor documentation on 2026-11-16.
 * No keys or account-specific endpoint IDs belong in this catalog. */
data class ProviderPreset(
    val id: String,
    val displayName: String,
    val englishName: String,
    val baseUrl: String,
    val modelIds: List<String>,
    val docsUrl: String,
    val keyUrl: String,
    val protocol: ProviderProtocol = ProviderProtocol.OPENAI,
) {
    val apiType: String get() = protocol.name.lowercase()
}

object ProviderPresets {
    val all: List<ProviderPreset> = listOf(
        ProviderPreset("deepseek", "DeepSeek", "DeepSeek", "https://api.deepseek.com",
            listOf("deepseek-flash", "deepseek-v4-pro"),
            "https://api-docs.deepseek.com/zh-cn/", "https://platform.deepseek.com/api_keys"),
        ProviderPreset("qianwen", "通义千问", "Qwen", "https://maas.qianwenaiapi.com/compatible-mode/v1",
            listOf("qwen4-max", "qwen3.7-plus"),
            "https://platform.qianwenai.com/docs/developer-guides/getting-started/introduction", "https://platform.qianwenai.com/home/api-keys"),
        ProviderPreset("ark", "火山方舟", "Volcengine Ark", "https://ark.cn-beijing.volces.com/api/v3",
            listOf("doubao-seed-2-1-pro-260915"),
            "https://docs.volcengine.com/docs/ark/product-overview?lang=zh", "https://ark.volcengine.com/region:cn-beijing/apiKey"),
        ProviderPreset("kimi", "月之暗面 Kimi", "Moonshot Kimi", "https://api.moonshot.cn/v1",
            listOf("kimi-k3.1-pro", "kimi-k3.1-pro-highspeed"),
            "https://platform.kimi.com/docs/get-api-key", "https://platform.kimi.com/console/api-keys"),
        ProviderPreset("zhipu", "智谱", "Zhipu", "https://open.bigmodel.cn/api/paas/v4",
            listOf("glm-5.3"),
            "https://docs.bigmodel.cn/cn/api/introduction", "https://bigmodel.cn/usercenter/proj-mgmt/apikeys"),
        ProviderPreset("huawei", "华为云 MaaS", "Huawei Cloud MaaS", "https://api.modelarts-maas.com/openai/v1",
            listOf("glm-5.3"),
            "https://support.huaweicloud.com/qs-maas/qs-maas-0001.html", "https://console.huaweicloud.com/maas/?#/model-studio/square"),
        ProviderPreset("gemini", "Google Gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta",
            listOf("gemini-3.5-flash", "gemini-3.1-pro-preview", "gemini-2.5-flash"),
            "https://ai.google.dev/gemini-api/docs", "https://aistudio.google.com/apikey", ProviderProtocol.GEMINI),
    )
    fun byId(id: String?): ProviderPreset? = all.firstOrNull { it.id == id }
}
