package dev.aiharness.device

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.PersistableBundle
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface MeetingDeferredJobEntryPoint {
    fun deferredDelivery(): MeetingDeferredDelivery
}

/** No public Intent protocol. Only Android's JobService callbacks drive delivery. */
class MeetingDeferredJobService : JobService() {
    private val callbacks = MeetingDeferredJobCallbacks(owner = {
        EntryPointAccessors.fromApplication(applicationContext, MeetingDeferredJobEntryPoint::class.java)
            .deferredDelivery()
    })

    override fun onStartJob(params: JobParameters): Boolean = callbacks.start(params.jobId, params.extras) {
        jobFinished(params, false)
    }

    override fun onStopJob(params: JobParameters): Boolean = callbacks.stop(params.jobId, params.extras)

    override fun onDestroy() {
        callbacks.destroy()
        super.onDestroy()
    }
}

/** Main-thread callback state; the worker never decides whether to acknowledge Android. */
internal class MeetingDeferredJobCallbacks(
    private val owner: () -> MeetingDeferredDelivery,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
    private val worker: CoroutineDispatcher = Dispatchers.IO,
) {
    private class Callback(val running: MeetingDeferredDelivery.Running) {
        lateinit var job: Job
    }

    private var active: Callback? = null
    private var destroyed = false

    fun start(jobId: Int, extras: PersistableBundle, finished: () -> Unit): Boolean {
        if (destroyed || active != null) return false
        val delivery = decode(jobId, extras) ?: return false
        val running = owner().take(delivery) ?: return false
        val callback = Callback(running)
        active = callback
        // Enter the cleanup scope even if Android stops the job before its first IO dispatch.
        callback.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                running.run(coroutineContext.job, worker)
            } finally {
                try {
                    if (active === callback) {
                        active = null
                        finished()
                    }
                } finally {
                    running.release()
                }
            }
        }
        return true
    }

    fun stop(jobId: Int, extras: PersistableBundle): Boolean {
        val callback = active ?: return false
        // The stop transaction can carry a different JobParameters object. The reserved leg
        // and one-shot nonce identify the registration, even when Android reuses a job ID.
        if (decode(jobId, extras) == callback.running.delivery) cancel(callback)
        return false
    }

    fun destroy() {
        destroyed = true
        active?.let(::cancel)
    }

    private fun cancel(callback: Callback) {
        active = null // Suppress completion even if a worker result is already queued to Main.
        callback.job.cancel() // Also fences the exact bound dispatch during noncancellable cleanup.
    }

    private fun decode(jobId: Int, extras: PersistableBundle) = try {
        AndroidMeetingDeferredRegistration.delivery(jobId, extras)
    } catch (_: RuntimeException) {
        null
    }
}
