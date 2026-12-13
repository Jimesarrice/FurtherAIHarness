package dev.aiharness.device

import android.app.Application
import android.app.job.JobInfo
import android.content.ComponentName
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.device.MeetingDeferredTrigger.Charging
import dev.aiharness.device.MeetingDeferredTrigger.DeviceIdle
import java.util.UUID
import kotlin.test.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Only builds JobInfo and parses callback metadata; never calls Android's scheduler. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidMeetingDeferredRegistrationTest {
    private val nonce = UUID.fromString("90123456-0123-4567-89ab-012345678900")
    private val service get() = ComponentName(
        ApplicationProvider.getApplicationContext<Application>(), "SyntheticDeferredJobService",
    )

    @Test fun `two reserved one-shot jobs express OR and carry only the nonce`() {
        val charging = AndroidMeetingDeferredRegistration.jobInfo(service, Charging, nonce)
        val idle = AndroidMeetingDeferredRegistration.jobInfo(service, DeviceIdle, nonce)
        assertNotEquals(charging.id, idle.id)
        assertNotEquals(30130, charging.id)
        assertNotEquals(30130, idle.id)
        assertTrue(charging.isRequireCharging)
        assertFalse(charging.isRequireDeviceIdle)
        assertTrue(idle.isRequireDeviceIdle)
        assertFalse(idle.isRequireCharging)
        for ((job, trigger) in listOf(charging to Charging, idle to DeviceIdle)) {
            assertFalse(job.isPeriodic)
            assertFalse(job.isPersisted)
            assertEquals(service, job.service)
            assertNull(job.requiredNetwork)
            assertEquals(setOf("nonce"), job.extras.keySet())
            assertEquals(nonce.toString(), job.extras.getString("nonce"))
            assertEquals(AndroidMeetingDeferredRegistration.Delivery(trigger, nonce), delivery(job))
        }
    }

    @Test fun `ignores unrelated jobs and malformed or additional delivery extras`() {
        val job = AndroidMeetingDeferredRegistration.jobInfo(service, DeviceIdle, nonce)
        assertNull(AndroidMeetingDeferredRegistration.delivery(30130, job.extras))
        assertNull(AndroidMeetingDeferredRegistration.delivery(job.id, PersistableBundle()))
        assertNull(AndroidMeetingDeferredRegistration.delivery(job.id, PersistableBundle().apply { putInt("nonce", 1) }))
        assertNull(AndroidMeetingDeferredRegistration.delivery(job.id, PersistableBundle().apply {
            putString("nonce", "0-0-0-0-0")
        }))
        assertNull(AndroidMeetingDeferredRegistration.delivery(job.id, PersistableBundle(job.extras).apply {
            putString("extra", "not allowed")
        }))
    }

    private fun delivery(job: JobInfo) = AndroidMeetingDeferredRegistration.delivery(job.id, job.extras)
}
