package dev.aiharness.device.interpret

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R
import dev.aiharness.feature.interpret.Phase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InterpretNotificationTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun `notification fields contain only fixed resources`() {
        val stop = PendingIntent.getService(context, 0, Intent(context, InterpretService::class.java), PendingIntent.FLAG_IMMUTABLE)
        for ((phase, text) in listOf(Phase.PREPARING to R.string.interpret_preparing, Phase.LISTENING to R.string.interpret_listening)) {
            val notification = checkNotNull(interpretNotification(context, phase, stop))
            assertEquals(context.getString(R.string.interpret_title), notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(context.getString(text), notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertNull(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
            assertNull(notification.contentIntent)
            assertEquals(context.getString(R.string.interpret_stop), notification.actions.single().title.toString())
        }
        assertNull(interpretNotification(context, Phase.INTERRUPTED, stop))
        assertNull(interpretNotification(context, Phase.ENDED, stop))
    }

    @Test fun `merged manifest keeps microphone service private and stops it with the task`() {
        val info = context.packageManager.getServiceInfo(ComponentName(context, InterpretService::class.java), 0)
        assertFalse(info.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, info.foregroundServiceType)
        assertTrue(info.flags and ServiceInfo.FLAG_STOP_WITH_TASK != 0)
    }
}
