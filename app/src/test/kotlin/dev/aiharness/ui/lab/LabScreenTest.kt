package dev.aiharness.ui.lab

import android.app.Application
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.ui.createRobolectricComposeRule
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LabScreenTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val lanPrefs get() = app.getSharedPreferences("bmoe_server", Context.MODE_PRIVATE)

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h480dp-mdpi")
    fun labShowsUnavailableSharingAndTextChatGuideWithoutStartingServiceOrCreatingKey() {
        assertFalse(lanPrefs.contains("api_key"))
        showLab()

        compose.onNodeWithText("Qwen4 局域网共享暂未开放").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.lab_lan_hint)).assertIsDisplayed()
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodes(hasText("://", substring = true), useUnmergedTree = true).assertCountEquals(0)
        assertFalse(lanPrefs.contains("api_key"))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun labKeepsSavedLanKeyStoredAndHidden() {
        val savedKey = "saved-lan-key-for-test"
        lanPrefs.edit().putString("api_key", savedKey).apply()
        showLab()

        compose.onNodeWithText("Qwen4 LAN sharing is not yet available").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.lab_lan_hint)).assertIsDisplayed()
        compose.onNodeWithText(savedKey, substring = true, useUnmergedTree = true).assertDoesNotExist()
        assertEquals(savedKey, lanPrefs.getString("api_key", null))
    }

    private fun showLab() {
        compose.setContent {
            AiHarnessTheme(mode = ThemeMode.LIGHT) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    LabScreen()
                }
            }
        }
    }
}
