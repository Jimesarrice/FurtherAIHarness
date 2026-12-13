package dev.aiharness.device

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.os.PersistableBundle
import java.util.UUID

/** Backend used by the ordinary-process deferred delivery owner after explicit confirmation. */
internal class AndroidMeetingDeferredRegistration(
    private val scheduler: JobScheduler,
    private val service: ComponentName,
) : MeetingDeferredRegistration {
    override fun register(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean {
        // Never use schedule()'s implicit replace behavior, even for these reserved IDs.
        if (isSlotOccupied(trigger)) return false
        return scheduler.schedule(jobInfo(service, trigger, nonce)) == JobScheduler.RESULT_SUCCESS
    }

    override fun isSlotOccupied(trigger: MeetingDeferredTrigger): Boolean =
        scheduler.getPendingJob(trigger.jobId) != null

    override fun isRegistered(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean {
        val job = scheduler.getPendingJob(trigger.jobId) ?: return false
        return job.service == service && delivery(job.id, job.extras) == Delivery(trigger, nonce)
    }

    override fun cancel(trigger: MeetingDeferredTrigger, nonce: UUID) {
        if (!isRegistered(trigger, nonce)) return
        scheduler.cancel(trigger.jobId)
        check(!isRegistered(trigger, nonce)) { "Deferred job cancellation did not remove its registration" }
    }

    companion object {
        private const val NONCE_KEY = "nonce"
        // Reserved for deferred meeting tickets only; TrashMaintenance keeps 30130.
        private val MeetingDeferredTrigger.jobId: Int
            get() = when (this) {
                MeetingDeferredTrigger.Charging -> 30131
                MeetingDeferredTrigger.DeviceIdle -> 30132
            }

        fun jobInfo(service: ComponentName, trigger: MeetingDeferredTrigger, nonce: UUID): JobInfo =
            JobInfo.Builder(trigger.jobId, service)
                .setRequiresCharging(trigger == MeetingDeferredTrigger.Charging)
                .setRequiresDeviceIdle(trigger == MeetingDeferredTrigger.DeviceIdle)
                .setPersisted(false)
                .setExtras(PersistableBundle().apply { putString(NONCE_KEY, nonce.toString()) })
                .build()

        fun delivery(jobId: Int, extras: PersistableBundle): Delivery? {
            val trigger = MeetingDeferredTrigger.entries.firstOrNull { it.jobId == jobId } ?: return null
            if (extras.keySet() != setOf(NONCE_KEY)) return null
            val text = extras.getString(NONCE_KEY) ?: return null
            if (text.length != 36) return null
            val nonce = try { UUID.fromString(text) } catch (_: IllegalArgumentException) { return null }
            return if (nonce.toString() == text) Delivery(trigger, nonce) else null
        }
    }

    data class Delivery(val trigger: MeetingDeferredTrigger, val nonce: UUID)
}
