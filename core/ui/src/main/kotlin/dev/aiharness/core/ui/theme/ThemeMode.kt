package dev.aiharness.core.ui.theme

/**
 * 主题三态（R15：浅色/深色/跟随系统）。
 *
 * 纯数据 + 纯函数，不依赖 Android，可在桌面 JVM 单测。
 * 持久化用 [storageKey]（DataStore 存字符串，避免序号随枚举重排而错位）。
 */
enum class ThemeMode(val storageKey: String) {
    LIGHT("light"),
    DARK("dark"),
    SYSTEM("system"),
    ;

    companion object {
        /** 未知/缺失值一律回落 SYSTEM（跟随系统），不抛异常。 */
        fun fromStorage(key: String?): ThemeMode =
            entries.firstOrNull { it.storageKey == key } ?: SYSTEM
    }
}

/**
 * 解析成「当前是否深色」。
 *
 * SYSTEM 时完全交给系统值；LIGHT/DARK 是用户显式覆盖，忽略系统值。
 * 这个函数是主题切换的唯一判定点，UI 与单测都走它，避免两处逻辑漂移。
 */
fun resolveDark(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
    ThemeMode.SYSTEM -> systemDark
}