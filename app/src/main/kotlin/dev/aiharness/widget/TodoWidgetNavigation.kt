package dev.aiharness.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.aiharness.MainActivity
import dev.aiharness.navigation.Destination

internal object TodoWidgetNavigation {
    private const val OPEN_TODO = "dev.aiharness.widget.OPEN_TODO"

    // All rows open the same existing page. No task ID, URI, extras or write actions.
    fun pendingIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).setAction(OPEN_TODO)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    fun destination(intent: Intent?): Destination? =
        Destination.TODO.takeIf { intent?.action == OPEN_TODO }
}
