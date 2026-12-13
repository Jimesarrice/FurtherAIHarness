package dev.aiharness.device.image

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.aiharness.MainActivity
import dev.aiharness.core.ui.R
import dev.aiharness.device.DownloadState
import dev.aiharness.device.DownloadStatus
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps the process alive while the image model downloads and shows progress with a cancel action. */
@AndroidEntryPoint
class LocalImageDownloadService : Service() {
    @Inject lateinit var downloader: LocalImageDownloader
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.download_channel_name), NotificationManager.IMPORTANCE_LOW))
        promote(notification(downloader.state.value))
        scope.launch {
            downloader.state.collect { state ->
                if (!downloader.running && state.status in TERMINAL) {
                    ServiceCompat.stopForeground(this@LocalImageDownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else promote(notification(state))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) downloader.cancel()
        return START_NOT_STICKY
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null

    private fun promote(notification: Notification) =
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun notification(state: DownloadState): Notification {
        val percent = if (state.totalBytes > 0) (state.downloadedBytes * 100 / state.totalBytes).toInt() else 0
        val text = getString(R.string.local_image_download_progress,
            Formatter.formatShortFileSize(this, state.downloadedBytes), Formatter.formatShortFileSize(this, state.totalBytes))
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.local_image_download_title))
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent, state.status != DownloadStatus.DOWNLOADING)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, getString(R.string.local_image_cancel), PendingIntent.getService(this, 1,
                Intent(this, LocalImageDownloadService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    private companion object {
        const val CHANNEL = "model_download"
        const val NOTIFICATION_ID = 4103
        const val ACTION_CANCEL = "dev.aiharness.action.CANCEL_IMAGE_DOWNLOAD"
        val TERMINAL = setOf(DownloadStatus.COMPLETED, DownloadStatus.FAILED, DownloadStatus.CANCELLED, DownloadStatus.IDLE)
    }
}
