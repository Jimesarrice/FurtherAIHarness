package dev.aiharness.locale

import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import dev.aiharness.core.data.settings.Language
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 语言切换的真实行为（不是只看映射表）。
 *
 * 两条落地路径分开测，因为 appcompat 的实现按 SDK 分叉（字节码实证）：
 * - **API 26–32（回移植）**：appcompat 自己存 sRequestedAppLocales 并同步刷活跃 delegate 的
 *   Resources 配置 → 可以在 JVM 上断言「文案真的变了」。本类默认 sdk 32 走这条。
 * - **API 33+（平台）**：set/get 都经 `getLocaleManagerForApplication()`，而它遍历
 *   **sActivityDelegates** 取任一 delegate 的 context 再 getSystemService("locale")。
 *   没有活着的 AppCompatActivity 时 set 是**静默 no-op**、get 返回空 —— 第一版测试没建
 *   Activity 就断言，四个用例全红正是这个原因（生产无此问题：MainActivity 先于 apply 存在）。
 *   Robolectric 的 ShadowLocaleManager 只存 per-package 列表、**不刷新 Resources 配置**，
 *   所以 33+ 只断言往返，不断言文案；文案在 32 路径与真机验收里覆盖。
 *
 * 关键断言保留：SYSTEM 必须落成**空** locale 列表（交回系统），而不是显式 zh-CN；
 * 重复 apply 同一语言不改变状态（否则触发无谓 Activity 重建）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = android.app.Application::class)
class LocaleControllerTest {

    private var activity: AppCompatActivity? = null

    private fun liveActivity(): AppCompatActivity =
        activity ?: Robolectric.buildActivity(AppCompatActivity::class.java).setup().get().also { activity = it }

    @After
    fun tearDown() {
        activity?.finish()
        activity = null
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
    }

    @Test
    fun `中文落成 zh-CN`() {
        liveActivity()
        LocaleController.apply(Language.ZH)
        assertEquals("zh-CN", AppCompatDelegate.getApplicationLocales().toLanguageTags())
    }

    @Test
    fun `英文落成 en`() {
        liveActivity()
        LocaleController.apply(Language.EN)
        assertEquals("en", AppCompatDelegate.getApplicationLocales().toLanguageTags())
    }

    @Test
    fun `SYSTEM 落成空列表而不是显式中文`() {
        liveActivity()
        LocaleController.apply(Language.ZH)
        LocaleController.apply(Language.SYSTEM)
        assertEquals("", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        assertEquals(0, AppCompatDelegate.getApplicationLocales().size())
    }

    @Test
    fun `重复 apply 同一语言是幂等的`() {
        liveActivity()
        LocaleController.apply(Language.EN)
        val before = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        LocaleController.apply(Language.EN)
        assertEquals(before, AppCompatDelegate.getApplicationLocales().toLanguageTags())
    }

    @Test
    fun `中英来回切换都生效`() {
        liveActivity()
        LocaleController.apply(Language.ZH)
        assertEquals("zh-CN", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        LocaleController.apply(Language.EN)
        assertEquals("en", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        LocaleController.apply(Language.ZH)
        assertEquals("zh-CN", AppCompatDelegate.getApplicationLocales().toLanguageTags())
    }

    @Test
    fun `回移植路径下 Activity 文案真的随语言切换`() {
        val a = liveActivity()
        // appcompat 把配置更新 post 到主线程；Robolectric 主 looper 默认 PAUSED，
        // 真机主循环常转不存在这一步。idle() 是忠实模拟，不是绕开断言。
        fun settled() = shadowOf(Looper.getMainLooper()).idle()
        LocaleController.apply(Language.ZH)
        settled()
        assertEquals("浅色", a.getString(dev.aiharness.core.ui.R.string.settings_theme_light))
        LocaleController.apply(Language.EN)
        settled()
        assertEquals("Light", a.getString(dev.aiharness.core.ui.R.string.settings_theme_light))
        LocaleController.apply(Language.ZH)
        settled()
        assertEquals("浅色", a.getString(dev.aiharness.core.ui.R.string.settings_theme_light))
    }

    @Test
    @Config(sdk = [34])
    fun `API33 以上经平台 LocaleManager 往返`() {
        liveActivity()
        LocaleController.apply(Language.ZH)
        assertEquals("zh-CN", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        LocaleController.apply(Language.EN)
        assertEquals("en", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        LocaleController.apply(Language.SYSTEM)
        assertEquals("", AppCompatDelegate.getApplicationLocales().toLanguageTags())
    }
}