package dev.aiharness.locale

import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import dev.aiharness.core.data.settings.Language

/**
 * 界面语言切换（计划书 §2.2 / §4.10：中文默认 + 英文切换）。
 *
 * 走 appcompat 1.7 的 per-app locale 而不是自己 recreate + 换 Configuration：
 * - API 33+ 直接用平台 LocaleManager，系统设置里的「应用语言」与本应用内选择自动同步；
 * - API 26–32 由 appcompat 回移植并持久化（见 AndroidManifest 的 autoStoreLocales）。
 * 自己造一套会导致「系统设置改了应用不认」或「重启后丢选择」。
 *
 * SYSTEM 对应**空** locale 列表（= 交回系统决定），不是显式设成 zh-CN。
 */
object LocaleController {

    fun apply(language: Language) {
        val target = when (language) {
            Language.SYSTEM -> LocaleListCompat.getEmptyLocaleList()
            Language.ZH, Language.EN -> LocaleListCompat.forLanguageTags(language.localeTag.orEmpty())
        }
        // 相同就不动：setApplicationLocales 会触发 Activity 重建，重复调用等于无谓闪屏。
        if (AppCompatDelegate.getApplicationLocales().toLanguageTags() != target.toLanguageTags()) {
            AppCompatDelegate.setApplicationLocales(target)
        }
    }
}