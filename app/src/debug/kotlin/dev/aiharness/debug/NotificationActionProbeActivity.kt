package dev.aiharness.debug

import android.app.Activity
import android.app.NotificationManager
import android.os.Bundle
import android.util.Log

/**
 * Debug-only probe: fire the first action of this app's own active notification.
 *
 * Exists because MIUI does not render the cancel action of the progress notification,
 * so the PendingIntent cannot be verified by tapping the shade. This sends the exact
 * PendingIntent stored in the posted notification; it does not widen any component export.
 */
class NotificationActionProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = getSystemService(NotificationManager::class.java)
        val posted = manager.activeNotifications.firstOrNull {
            it.notification.actions?.isNotEmpty() == true
        }
        val action = posted?.notification?.actions?.firstOrNull()
        if (action == null) {
            Log.i(TAG, "PROBE no active notification with action")
        } else {
            action.actionIntent.send()
            Log.i(TAG, "PROBE sent id=${posted.id} title=${action.title}")
        }
        finish()
    }

    private companion object {
        const val TAG = "AIH-NOTIFY-PROBE"
    }
}
