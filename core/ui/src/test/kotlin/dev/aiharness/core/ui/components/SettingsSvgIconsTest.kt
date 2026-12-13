package dev.aiharness.core.ui.components

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.test.assertEquals
import kotlin.test.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsSvgIconsTest {
    @Test
    fun `every settings icon loads its own vector and reuses it on subsequent reads`() {
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        for (icon in SettingsIcon.entries) {
            val vector = settingsSvgVector(resources, icon)
            assertEquals(icon.name, vector.name)
            assertEquals(24f, vector.viewportWidth)
            assertEquals(24f, vector.viewportHeight)
            assertSame(vector, settingsSvgVector(resources, icon))
        }
    }
}
