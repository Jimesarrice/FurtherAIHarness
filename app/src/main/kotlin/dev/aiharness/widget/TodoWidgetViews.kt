package dev.aiharness.widget

import android.content.Context
import android.text.format.DateFormat as AndroidDateFormat
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import dev.aiharness.R
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal fun renderTodoWidget(context: Context, state: TodoWidgetState): RemoteViews {
    // Use the app locale on older Android as well, rather than the launcher's locale.
    val localized = ContextCompat.getContextForLanguage(context)
    val click = TodoWidgetNavigation.pendingIntent(context)
    val views = RemoteViews(context.packageName, R.layout.todo_widget)
    views.setTextViewText(R.id.todo_widget_title, localized.getString(R.string.todo_widget_title))
    views.setOnClickPendingIntent(R.id.todo_widget_title, click)
    views.setOnClickPendingIntent(R.id.todo_widget_empty, click)
    views.removeAllViews(R.id.todo_widget_items)
    val loaded = state as? TodoWidgetState.Loaded
    val items = loaded?.items.orEmpty()
    views.setViewVisibility(R.id.todo_widget_empty, if (items.isEmpty()) View.VISIBLE else View.GONE)
    views.setViewVisibility(R.id.todo_widget_items, if (items.isEmpty()) View.GONE else View.VISIBLE)
    if (loaded == null || items.isEmpty()) {
        val message = if (loaded == null) R.string.todo_widget_error else R.string.todo_widget_empty
        views.setTextViewText(R.id.todo_widget_empty, localized.getString(message))
    } else {
        val timeZone = TimeZone.getTimeZone(loaded.zone)
        val locale = localized.resources.configuration.locales[0] ?: Locale.getDefault()
        val date = DateFormat.getDateInstance(DateFormat.SHORT, locale).apply { this.timeZone = timeZone }
        val time = AndroidDateFormat.getTimeFormat(localized).apply { this.timeZone = timeZone }
        for (item in items) {
            val row = RemoteViews(context.packageName, R.layout.todo_widget_item)
            row.setTextViewText(
                R.id.todo_widget_item_title,
                item.title.ifEmpty { localized.getString(R.string.todo_widget_untitled) },
            )
            val status = if (item.overdue) R.string.todo_widget_overdue_at else R.string.todo_widget_due_at
            val deadline = Date(item.dueAt)
            row.setTextViewText(
                R.id.todo_widget_item_deadline,
                localized.getString(status, date.format(deadline), time.format(deadline)),
            )
            row.setOnClickPendingIntent(R.id.todo_widget_item, click)
            views.addView(R.id.todo_widget_items, row)
        }
    }
    return views
}
