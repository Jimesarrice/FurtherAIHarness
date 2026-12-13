package dev.aiharness.ui.settings

import androidx.annotation.StringRes
import dev.aiharness.core.data.settings.Language
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.ThemeMode

/**
 * 枚举 → 文案资源 的映射。
 *
 * 三个 when 都对枚举穷尽（无 else 分支）：将来加一档思考强度或一种语言，
 * 编译器会直接在这里报错，而不是运行时静默落到某个默认文案。
 */

@StringRes
fun ThemeMode.labelRes(): Int = when (this) {
    ThemeMode.LIGHT -> R.string.settings_theme_light
    ThemeMode.DARK -> R.string.settings_theme_dark
    ThemeMode.SYSTEM -> R.string.settings_theme_system
}

@StringRes
fun Language.labelRes(): Int = when (this) {
    Language.ZH -> R.string.settings_language_zh
    Language.EN -> R.string.settings_language_en
    Language.SYSTEM -> R.string.settings_language_system
}

@StringRes
fun ThinkingLevel.labelRes(): Int = when (this) {
    ThinkingLevel.DEFAULT -> R.string.settings_thinking_default
    ThinkingLevel.OFF -> R.string.settings_thinking_off
    ThinkingLevel.LOW -> R.string.settings_thinking_low
    ThinkingLevel.MEDIUM -> R.string.settings_thinking_medium
    ThinkingLevel.HIGH -> R.string.settings_thinking_high
    ThinkingLevel.VERY_HIGH -> R.string.settings_thinking_xhigh
    ThinkingLevel.MAX -> R.string.settings_thinking_max
}