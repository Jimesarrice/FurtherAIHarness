package dev.aiharness.widget

import android.app.Application
import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.MainActivity
import dev.aiharness.R
import dev.aiharness.navigation.Destination
import java.time.ZoneOffset
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class TodoWidgetViewsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun `empty and unavailable views replace previous task text`() {
        val content = TodoWidgetState.Loaded(listOf(TodoWidgetItem("Synthetic task", 0, overdue = true)), ZoneOffset.UTC)
        val root = renderTodoWidget(app, content).apply(app, FrameLayout(app))
        val rows = root.findViewById<LinearLayout>(R.id.todo_widget_items)
        val message = root.findViewById<TextView>(R.id.todo_widget_empty)
        assertEquals(1, rows.childCount)
        assertTrue(rows.getChildAt(0).hasOnClickListeners())
        assertEquals("Synthetic task", rows.findViewById<TextView>(R.id.todo_widget_item_title).text.toString())
        assertEquals(View.GONE, message.visibility)

        renderTodoWidget(app, TodoWidgetState.Unavailable).reapply(app, root)
        assertEquals(0, rows.childCount)
        assertEquals(View.GONE, rows.visibility)
        assertEquals(View.VISIBLE, message.visibility)
        assertEquals(app.getString(R.string.todo_widget_error), message.text.toString())

        renderTodoWidget(app, TodoWidgetState.Loaded(emptyList(), ZoneOffset.UTC)).reapply(app, root)
        assertEquals(0, rows.childCount)
        assertEquals(View.VISIBLE, message.visibility)
        assertEquals(app.getString(R.string.todo_widget_empty), message.text.toString())
    }

    @Test fun `widget click only opens the installed flavor's existing todo destination`() {
        val pending = TodoWidgetNavigation.pendingIntent(app)
        val intent = shadowOf(pending).savedIntent
        assertTrue(pending.isActivity)
        assertTrue(pending.isImmutable)
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals(app.packageName, intent.component?.packageName)
        assertEquals(Destination.TODO, TodoWidgetNavigation.destination(intent))
        assertNull(intent.data)
        assertNull(intent.extras)
        assertNull(intent.clipData)
        assertNull(TodoWidgetNavigation.destination(Intent(Intent.ACTION_MAIN)))
    }
}
