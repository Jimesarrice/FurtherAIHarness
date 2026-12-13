package dev.aiharness.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class TodoWidgetProvider : AppWidgetProvider() {
    @Inject lateinit var updates: TodoWidgetUpdates

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) = refresh()

    override fun onDisabled(context: Context) = refresh()

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> refresh()
        }
    }

    private fun refresh() {
        val pending = goAsync()
        updates.refreshAsync { pending?.finish() }
    }
}
