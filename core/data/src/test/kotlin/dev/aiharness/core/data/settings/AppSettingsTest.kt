package dev.aiharness.core.data.settings

import dev.aiharness.core.engine.ThinkingLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 设置快照的默认值与回落规则。
 *
 * 重点验「旧库/手改数据里的非法值不会让应用崩，而是回落到全局默认」——
 * 这是前向兼容的底线（计划书 §5 迁移策略的配套行为）。
 */
class AppSettingsTest {

    @Test
    fun `默认值符合计划书口径`() {
        val d = AppSettings.DEFAULT
        assertEquals("system", d.themeMode)
        assertEquals(false, d.dynamicColor) // 动态取色默认关：会破坏双主题截图可复现性
        assertEquals(Language.SYSTEM, d.languageEnum)
        assertEquals(8192, d.contextLimit)
        assertEquals(ThinkingLevel.DEFAULT, d.thinkingLevelEnum) // 默认交给供应商
    }

    @Test
    fun `语言存储键稳定且互异`() {
        val keys = Language.entries.map { it.storageKey }
        assertEquals(keys.size, keys.toSet().size)
        assertEquals(listOf("zh", "en", "system"), keys)
    }

    @Test
    fun `语言 locale 标签只有 SYSTEM 为空`() {
        assertEquals("zh-CN", Language.ZH.localeTag)
        assertEquals("en", Language.EN.localeTag)
        assertEquals(null, Language.SYSTEM.localeTag)
    }

    @Test
    fun `语言未知键回落 SYSTEM`() {
        listOf(null, "", "ZH", "fr", "zh-CN", "system ").forEach {
            assertEquals(Language.SYSTEM, Language.fromStorage(it), "输入 [$it] 应回落 SYSTEM")
        }
    }

    @Test
    fun `语言存储键往返一致`() {
        Language.entries.forEach { assertEquals(it, Language.fromStorage(it.storageKey)) }
    }

    @Test
    fun `思考档位线上键是 xhigh 而不是 very_high`() {
        // Kotlin 常量名与线上键刻意不同：枚举名要可读，线上键要跟供应商/05 分册一致。
        assertEquals("xhigh", ThinkingLevel.VERY_HIGH.wireKey)
        assertNotEquals("very_high", ThinkingLevel.VERY_HIGH.wireKey)
        assertEquals(
            listOf("default", "off", "low", "medium", "high", "xhigh", "max"),
            ThinkingLevel.entries.map { it.wireKey },
        )
    }

    @Test
    fun `思考档位未知键回落 DEFAULT`() {
        listOf(null, "", "MEDIUM", "ultra", "medium ").forEach {
            assertEquals(ThinkingLevel.DEFAULT, ThinkingLevel.fromWire(it), "输入 [$it] 应回落 DEFAULT")
        }
    }

    @Test
    fun `设置快照里的非法枚举值不抛异常`() {
        val s = AppSettings(themeMode = "???", language = "klingon", defaultThinkingLevel = "ultra")
        assertEquals(Language.SYSTEM, s.languageEnum)
        assertEquals(ThinkingLevel.DEFAULT, s.thinkingLevelEnum)
        // themeMode 是裸字符串，由 UI 层的 ThemeMode.fromStorage 负责回落；这里只确认不崩。
        assertTrue(s.themeMode == "???")
    }
}