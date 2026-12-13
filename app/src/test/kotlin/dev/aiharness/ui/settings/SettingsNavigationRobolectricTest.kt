package dev.aiharness.ui.settings

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.navigation.Destination
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w700dp-h2300dp-mdpi")
class SettingsNavigationRobolectricTest {
    @Test
    fun `root renders ordered groups organized by purpose`() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.setContent { AiHarnessTheme { SettingsHome({}, sideload = false, deepSeekConfigured = false, pendingLabel = "3") } }
            settle(activity)
            val headers = nodes(activity).filter { it.config.contains(SemanticsProperties.Heading) }
                .sortedBy { it.positionInRoot.y }.map { it.config[SemanticsProperties.Text].single().text }
            assertEquals(listOf(
                R.string.nav_settings, R.string.settings_group_ai_services, R.string.settings_group_chat_media,
                R.string.settings_group_display_language, R.string.settings_group_productivity,
                R.string.settings_p1_group_privacy, R.string.settings_group_files_storage,
                R.string.settings_group_developer, R.string.settings_about_group,
            ).map(activity::getString), headers)
        }
    }

    @Test
    fun `root search is a labelled editable field`() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.setContent { AiHarnessTheme { SettingsHome({}, sideload = false, deepSeekConfigured = false, pendingLabel = "3") } }
            settle(activity)
            val label = activity.getString(R.string.settings_p1_search)
            assertTrue(nodes(activity).any { it.config.contains(SemanticsActions.SetText) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true })
            val clearLabel = activity.getString(R.string.settings_p1_clear_search)
            assertTrue(nodes(activity).none { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(clearLabel) == true })
        }
    }

    @Test
    fun `choice page marks the current value and reports the tapped option`() {
        // Plain Robolectric (no compose test rule in :app) only drives the first composition,
        // so each test renders the page once; push/pop wiring is covered by DestinationTest.
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val picked = mutableListOf<String>()
            activity.setContent {
                AiHarnessTheme {
                    SettingsChoicePage("Theme", listOf("system", "light", "dark"), "system", { it }) { picked += it }
                }
            }
            settle(activity)
            assertTrue(node(activity, "choice-0").config[SemanticsProperties.Selected])
            assertEquals(false, node(activity, "choice-2").config[SemanticsProperties.Selected])
            click(activity, "choice-2")
            assertEquals(listOf("dark"), picked)
        }
    }

    @Test
    fun `choice page marks a different current value when reopened`() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.setContent {
                AiHarnessTheme {
                    SettingsChoicePage("Theme", listOf("system", "light", "dark"), "dark", { it }) { }
                }
            }
            settle(activity)
            assertTrue(node(activity, "choice-2").config[SemanticsProperties.Selected])
            assertEquals(false, node(activity, "choice-0").config[SemanticsProperties.Selected])
        }
    }

    @Test
    fun `choice routes resolve through the destination table`() {
        SettingsChoice.entries.forEach { choice ->
            assertEquals(Destination.SETTINGS_CHOICE, Destination.fromRoute(choice.route), choice.route)
        }
    }

    private fun click(activity: ComponentActivity, tag: String) {
        assertTrue(node(activity, tag).config[SemanticsActions.OnClick].action?.invoke() == true)
        settle(activity)
    }

    private fun node(activity: ComponentActivity, tag: String): SemanticsNode {
        val tagged = nodes(activity).mapNotNull { node -> node.config.getOrNull(SemanticsProperties.TestTag)?.let { it to node } }
        return checkNotNull(tagged.singleOrNull { it.first == tag }?.second) {
            "Expected $tag, found ${tagged.map { it.first }}"
        }
    }

    private fun nodes(activity: ComponentActivity): List<SemanticsNode> {
        fun root(view: View): RootForTest? = when (view) {
            is RootForTest -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { root(view.getChildAt(it)) }
            else -> null
        }
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        return flatten(checkNotNull(root(activity.window.decorView)).semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun settle(activity: ComponentActivity) {
        val view = activity.window.decorView
        repeat(4) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
            val density = activity.resources.displayMetrics.density
            val width = View.MeasureSpec.makeMeasureSpec((600 * density).toInt(), View.MeasureSpec.EXACTLY)
            val height = View.MeasureSpec.makeMeasureSpec((2100 * density).toInt(), View.MeasureSpec.EXACTLY)
            view.measure(width, height)
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        }
    }
}
