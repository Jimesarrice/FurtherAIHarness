package dev.aiharness.core.data.settings

/** 搜索链路：API 优先（默认），或用户强制本地代理。API 失败时自动降级本地代理。 */
enum class WebSearchMode(val storageKey: String) {
    API("api"),
    LOCAL_PROXY("local"),
    ;

    companion object {
        fun fromStorage(key: String?): WebSearchMode =
            entries.firstOrNull { it.storageKey == key } ?: API
    }
}

/** 搜索 API 提供方；DeepSeek 复用现有官方 Key，其余使用独立 Key。 */
enum class WebSearchProvider(val storageKey: String) {
    DEEPSEEK("deepseek"),
    TAVILY("tavily"),
    BRAVE("brave"),
    BOCHA("bocha"),
    SEARXNG("searxng"),
    ;

    companion object {
        fun fromStorage(key: String?): WebSearchProvider =
            entries.firstOrNull { it.storageKey == key } ?: DEEPSEEK
    }
}
