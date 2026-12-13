package dev.aiharness.device.image

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dagger.hilt.android.AndroidEntryPoint
import dev.aiharness.core.ui.R
import dev.aiharness.engine.image.ImageJob
import javax.inject.Inject
import kotlinx.coroutines.*

@AndroidEntryPoint
class LocalImageService : Service() {
    @Inject lateinit var runtime: LocalImageRuntime
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager get() = getSystemService(NotificationManager::class.java)
    private var activeId: String? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val id = intent?.getStringExtra(JOB_ID)
        if (intent?.action == ACTION_CANCEL) {
            if (id == activeId && id != null) scope.launch(Dispatchers.IO) { runtime.jobs.cancel(id) }
            if (activeId == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (activeId != null) return START_NOT_STICKY
        if (id == null || !ID.matches(id)) { stopSelf(startId); return START_NOT_STICKY }
        try {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.local_image_title), NotificationManager.IMPORTANCE_LOW))
            val initialNotification = notification(id, null)
            // ServiceCompat 1.17.0 masks out MEDIA_PROCESSING; pass the type directly to Android.
            when {
                Build.VERSION.SDK_INT >= 35 -> startForeground(NOTIFICATION, initialNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
                Build.VERSION.SDK_INT >= 29 -> startForeground(NOTIFICATION, initialNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else -> startForeground(NOTIFICATION, initialNotification)
            }
        } catch (error: RuntimeException) {
            val code = ImageServiceStage.PROMOTE.report(error)
            scope.launch {
                withContext(NonCancellable + Dispatchers.IO) { runtime.jobs.failToStart(id, code) }
                stopSelf(lastStartId)
            }
            return START_NOT_STICKY
        }
        activeId = id
        scope.launch {
            val reporting = launch {
                runtime.jobs.jobs.collect { jobs ->
                    jobs.find { it.id == id && !it.state.terminal }?.let { manager.notify(NOTIFICATION, notification(id, it)) }
                }
            }
            try {
                withContext(Dispatchers.IO) { runtime.jobs.get(id)?.let { runtime.jobs.run(id) } }
            } finally {
                reporting.cancel()
                withContext(NonCancellable + Dispatchers.IO) { runtime.jobs.failToStart(id) }
                activeId = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(lastStartId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf(lastStartId) }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(id: String, job: ImageJob?): Notification {
        val cancel = PendingIntent.getService(this, 0, Intent(this, LocalImageService::class.java)
            .setAction(ACTION_CANCEL).setData(android.net.Uri.fromParts("local-image", id, null)).putExtra(JOB_ID, id),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle(getString(R.string.local_image_title))
            .setContentText(getString(if (job?.cancelRequested == true) R.string.local_image_cancelling else R.string.local_image_service))
            .setProgress(job?.steps ?: 0, job?.progress?.step ?: 0, (job?.progress?.step ?: 0) == 0)
            .setOngoing(true).setOnlyAlertOnce(true)
            .apply { if (job?.cancelRequested != true) addAction(Notification.Action.Builder(null, getString(R.string.local_image_cancel), cancel).build()) }
            .build()
    }

    companion object {
        const val JOB_ID = "image_job_id"
        private const val ACTION_CANCEL = "dev.aiharness.local_image.CANCEL"
        private const val CHANNEL = "local-image"
        private const val NOTIFICATION = 1911
        private val ID = Regex("[a-f0-9-]{36}")
    }
}
