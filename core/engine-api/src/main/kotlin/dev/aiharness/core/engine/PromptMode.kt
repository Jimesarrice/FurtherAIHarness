package dev.aiharness.core.engine

/** 提示词模式；AUTO 由调用方按引擎类型解析。 */
enum class PromptMode(val storageKey: String) {
    AUTO("auto"),
    STANDARD("standard"),
    MINIMAL("minimal"),
    GEEK("geek"),
    ;

    companion object {
        fun fromStorage(key: String?): PromptMode =
            entries.firstOrNull { it.storageKey == key } ?: AUTO
    }
}
