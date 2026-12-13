package dev.aiharness.core.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 主题三态解析：唯一判定点 resolveDark 的边界全覆盖。 */
class ThemeModeTest {

    @Test
    fun explicitLightOverridesSystemDark() {
        assertFalse(resolveDark(ThemeMode.LIGHT, systemDark = true))
        assertFalse(resolveDark(ThemeMode.LIGHT, systemDark = false))
    }

    @Test
    fun explicitDarkOverridesSystemLight() {
        assertTrue(resolveDark(ThemeMode.DARK, systemDark = false))
        assertTrue(resolveDark(ThemeMode.DARK, systemDark = true))
    }

    @Test
    fun systemFollowsSystemValue() {
        assertTrue(resolveDark(ThemeMode.SYSTEM, systemDark = true))
        assertFalse(resolveDark(ThemeMode.SYSTEM, systemDark = false))
    }

    @Test
    fun storageKeysAreStableAndDistinct() {
        // 持久化键一旦发布就不能改：改了等于把用户已存的主题设置全部重置。
        assertEquals(listOf("light", "dark", "system"), ThemeMode.entries.map { it.storageKey })
        assertEquals(3, ThemeMode.entries.map { it.storageKey }.toSet().size)
    }

    @Test
    fun fromStorageRoundTripsEveryMode() {
        for (m in ThemeMode.entries) assertEquals(m, ThemeMode.fromStorage(m.storageKey))
    }

    @Test
    fun fromStorageFallsBackToSystemOnUnknownOrNull() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage(""))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage("LIGHT"))   // 大小写敏感，不猜测
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage("amoled"))
    }
}