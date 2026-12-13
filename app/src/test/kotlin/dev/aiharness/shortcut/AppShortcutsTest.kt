package dev.aiharness.shortcut

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.MainActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class AppShortcutsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `shortcuts open main activity with only an action and no data`() {
        val shortcuts = AppShortcuts.shortcuts(app)
        assertEquals(listOf("new_chat", "new_meeting"), shortcuts.map { it.id })
        assertEquals(listOf(AppShortcuts.ACTION_NEW_CHAT, AppShortcuts.ACTION_NEW_MEETING), shortcuts.map { it.intent.action })
        shortcuts.forEach {
            val intent = it.intent
            assertEquals(ComponentName(app, MainActivity::class.java), intent.component)
            assertNull(intent.data)
            assertNull(intent.extras)
            assertTrue(it.shortLabel.isNotBlank())
        }
    }

    @Test
    fun `install publishes both dynamic shortcuts`() {
        AppShortcuts.install(app)
        assertEquals(setOf("new_chat", "new_meeting"),
            ShortcutManagerCompat.getDynamicShortcuts(app).map { it.id }.toSet())
    }

    @Test
    fun `only known shortcut actions are routed`() {
        assertEquals(AppShortcuts.ACTION_NEW_CHAT, AppShortcuts.actionFrom(Intent(AppShortcuts.ACTION_NEW_CHAT)))
        assertEquals(AppShortcuts.ACTION_NEW_MEETING, AppShortcuts.actionFrom(Intent(AppShortcuts.ACTION_NEW_MEETING)))
        assertNull(AppShortcuts.actionFrom(Intent(Intent.ACTION_MAIN)))
        assertNull(AppShortcuts.actionFrom(Intent("dev.aiharness.shortcut.SCAN")))
        assertNull(AppShortcuts.actionFrom(null))
    }

    @Test
    fun `meeting tile is bound only by the system quick settings permission`() {
        val info = app.packageManager.getServiceInfo(ComponentName(app, MeetingTileService::class.java), 0)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", info.permission)
        assertTrue(info.exported)
        assertEquals(0, info.flags and ServiceInfo.FLAG_ISOLATED_PROCESS)
    }
}
