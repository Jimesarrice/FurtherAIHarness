package dev.aiharness.ui.settings

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.aiharness.BuildConfig
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.navigation.DIAGNOSTICS_CATEGORY
import dev.aiharness.navigation.Destination
import dev.aiharness.ui.createRobolectricComposeRule
import dev.aiharness.ui.guardedSettingsPage
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w600dp-h2100dp-mdpi")
class SettingsDiagnosticsVisibilityTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    fun releaseSettingsHideDiagnosticsAndKeepModelAndPermissionRows() {
        compose.setContent {
            AiHarnessTheme {
                SettingsHome({}, sideload = true, deepSeekConfigured = false, pendingLabel = "0", debug = false)
            }
        }
        compose.onNodeWithTag("settings-diagnostics").assertDoesNotExist()
        compose.onNodeWithTag("settings-local-models").assertExists()
        compose.onNodeWithTag("settings-permissions").assertExists()
        compose.onNodeWithTag("settings-development").assertExists()
        val search = compose.onNodeWithTag("settings-search")
        search.performTextReplacement("component gallery")
        compose.onNodeWithTag("setting-gallery").assertDoesNotExist()
        search.performTextReplacement("model lab")
        compose.onNodeWithTag("setting-lab").assertDoesNotExist()
        search.performTextReplacement("import")
        compose.onNodeWithTag("setting-import-chat").assertExists()
        search.performTextReplacement("notification access")
        compose.onNodeWithTag("setting-notification-access").assertExists()
    }

    @Test
    fun diagnosticsSearchFollowsBuildTypeInBothEditions() {
        val diagnosticItems = SettingsIndex.items.filter { it.categoryId == DIAGNOSTICS_CATEGORY } +
            listOf("lab", "probe-model", "probe-run", "local-asr-test", "online-asr-test", "development-verify", "termux-check")
                .map { checkNotNull(SettingsIndex.item(it)) }
        for (sideload in listOf(false, true)) {
            for (item in diagnosticItems) {
                assertFalse(SettingsIndex.search(item.title, sideload, true, debug = false).contains(item), item.id)
                assertTrue(SettingsIndex.search(item.title, sideload, true, debug = true).contains(item), item.id)
                assertEquals(BuildConfig.DEBUG, SettingsIndex.search(item.title, sideload, true).contains(item), item.id)
            }
            val apkDemo = checkNotNull(SettingsIndex.item("apk-build"))
            assertFalse(SettingsIndex.search(apkDemo.title, sideload, true, debug = false).contains(apkDemo))
            assertEquals(sideload, SettingsIndex.search(apkDemo.title, sideload, true, debug = true).contains(apkDemo))
        }
    }

    @Test
    fun releaseDirectRoutesReturnWithoutComposingDiagnostics() {
        lateinit var controller: NavHostController
        val opened = mutableListOf<String>()
        compose.setContent {
            controller = rememberNavController()
            AiHarnessTheme {
                NavHost(controller, startDestination = Destination.SETTINGS.route) {
                    composable(Destination.SETTINGS.route) { Text("Settings home") }
                    for (destination in listOf(Destination.DEVICE, Destination.COMPONENT_GALLERY, Destination.LAB)) {
                        guardedSettingsPage(controller, destination, debug = false) { opened += destination.route }
                    }
                    guardedSettingsPage(
                        controller, Destination.SETTINGS_CATEGORY,
                        arguments = listOf(navArgument("category") { type = NavType.StringType }), debug = false,
                    ) { entry ->
                        val category = entry.arguments?.getString("category").orEmpty()
                        opened += category
                        Text(category)
                    }
                    guardedSettingsPage(
                        controller, Destination.SETTINGS_CHOICE,
                        arguments = listOf("category", "key").map { navArgument(it) { type = NavType.StringType } },
                        debug = false,
                    ) { entry ->
                        val key = entry.arguments?.getString("key").orEmpty()
                        opened += key
                        Text(key)
                    }
                }
            }
        }
        val blockedRoutes = listOf("device", "component-gallery", "lab", "settings/diagnostics", "settings/%64iagnostics",
            "settings/diagnostics/choice/anything", SettingsChoice.PROBE_MODEL.route)
        for (route in blockedRoutes) {
            compose.runOnIdle { controller.navigate(route) }
            compose.runOnIdle {
                assertEquals(Destination.SETTINGS.route, controller.currentDestination?.route, route)
                assertTrue(opened.isEmpty(), route)
            }
        }
        compose.runOnIdle { controller.navigate("settings/permissions") }
        compose.onNodeWithText("permissions").assertExists()
        compose.runOnIdle { controller.navigate(SettingsChoice.LOCAL_CONTEXT.route) }
        compose.onNodeWithText("local-context").assertExists()
    }
}
