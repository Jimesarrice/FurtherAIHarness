package dev.aiharness.ui.settings

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.ThemeMode
import dev.aiharness.ui.createRobolectricComposeRule
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsNarrowScreenTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    fun `root rows and search results remain actionable with SVG icons at 360dp`() {
        val destinations = mutableListOf<String>()
        var mode by mutableStateOf(ThemeMode.LIGHT)
        var glass by mutableStateOf(false)
        lateinit var rootView: View
        compose.setContent {
            rootView = LocalView.current
            AiHarnessTheme(mode = mode, liquidGlassEnabled = glass) {
                SettingsHome({ destinations += it }, sideload = false, deepSeekConfigured = false, pendingLabel = "3")
            }
        }

        val setup = compose.onNodeWithTag("settings-setup").assertIsDisplayed()
        val setupIcon = compose.onNodeWithTag("settings-svg-Setup", useUnmergedTree = true).assertIsDisplayed()
            .fetchSemanticsNode()
        val rowBounds = setup.fetchSemanticsNode().boundsInRoot
        assertTrue(setupIcon.boundsInRoot.left >= rowBounds.left && setupIcon.boundsInRoot.right < rowBounds.right)
        assertTrue(rowBounds.height >= 48f)
        assertEquals(null, setupIcon.config.getOrNull(SemanticsProperties.ContentDescription))
        setup.performClick()
        compose.runOnIdle { assertEquals(listOf("settings/setup"), destinations) }
        saveScreenshot(rootView, "settings-root-light-360dp.png")

        compose.runOnIdle {
            mode = ThemeMode.DARK
            glass = true
        }
        val search = compose.onNodeWithTag("settings-search").assertIsDisplayed()
        search.performTextReplacement("temperature")
        compose.onNodeWithTag("settings-svg-Sliders", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("setting-provider-parameters").assertIsDisplayed().performClick()
        saveScreenshot(rootView, "settings-search-dark-glass-360dp.png")

        search.performTextReplacement("mode tools")
        for (mode in listOf("standard", "minimal", "geek")) {
            val rowTag = "setting-$mode-tools"
            compose.onNodeWithTag(rowTag).assertIsDisplayed()
            compose.onNode(hasTestTag("settings-svg-Tools") and hasAnyAncestor(hasTestTag(rowTag)), useUnmergedTree = true)
                .assertIsDisplayed()
        }
        compose.onNodeWithTag("setting-geek-tools").performClick()

        search.performTextReplacement("liquid glass")
        compose.onNodeWithTag("settings-svg-Glass", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("setting-liquid-glass").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf("settings/setup", "providers", "settings/advanced", "settings/appearance"), destinations)
        }
    }

    private fun saveScreenshot(rootView: View, name: String) {
        compose.runOnIdle {
            assertEquals(360, rootView.width)
            val output = File("build/reports/settings-visual", name)
            output.parentFile.mkdirs()
            val bitmap = Bitmap.createBitmap(rootView.width, rootView.height, Bitmap.Config.ARGB_8888)
            try {
                rootView.draw(Canvas(bitmap))
                output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
        }
    }
}
