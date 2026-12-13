package dev.aiharness.device

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.aiharness.MainActivity
import dev.aiharness.core.ui.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 模型下载前台服务：保持进程优先级并展示进度/取消动作。
 *
 * 下载本体在 ModelDownloadManager 的单例 scope；服务只观察其 StateFlow，
 * 因此 UI 退到后台/页面销毁时下载不中断（进程被杀仍靠 `.part` 续传）。
 */
@AndroidEntryPoint
class DownloadService : Service() {

    @Inject
    lateinit var manager: ModelDownloadManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat(buildNotification(manager.state.value))

        scope.launch {
            manager.state.collect { state ->
                if (state.status == DownloadStatus.IDLE && state.modelId.isBlank()) return@collect
                if (state.status.isTerminal()) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                        ContextCompat.checkSelfPermission(
                            this@DownloadService,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        runCatching {
                            NotificationManagerCompat.from(this@DownloadService)
                                .notify(NOTIFICATION_ID, buildNotification(state))
                        }
                    }
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                } else {
                    startForegroundCompat(buildNotification(state))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) manager.cancel()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(state: DownloadState): Notification {
        val active = !state.status.isTerminal() && state.status != DownloadStatus.IDLE
        val title = state.fileName.ifBlank { getString(R.string.download_channel_name) }
        val progress = when (state.status) {
            DownloadStatus.PREPARING, DownloadStatus.IDLE ->
                Triple(0, 0, true)
            DownloadStatus.VERIFYING ->
                Triple(100, 100, true)
            DownloadStatus.DOWNLOADING -> {
                val pct = if (state.totalBytes > 0) {
                    (state.downloadedBytes * 100 / state.totalBytes).toInt().coerceIn(0, 100)
                } else {
                    0
                }
                Triple(pct, 100, state.totalBytes <= 0)
            }
            else -> Triple(0, 0, false)
        }
        val text = when (state.status) {
            DownloadStatus.PREPARING, DownloadStatus.IDLE ->
                getString(R.string.download_notification_preparing)
            DownloadStatus.VERIFYING ->
                getString(R.string.download_notification_verifying)
            DownloadStatus.DOWNLOADING ->
                getString(
                    R.string.download_notification_progress,
                    progress.first,
                    formatBytes(state.downloadedBytes),
                    formatBytes(state.totalBytes),
                ) + state.mirror?.let { " · " + getString(R.string.download_notification_source, mirrorLabel(it)) }.orEmpty()
            DownloadStatus.COMPLETED ->
                getString(R.string.download_notification_completed)
            DownloadStatus.FAILED ->
                getString(R.string.download_notification_failed) + state.message?.let { "：$it" }.orEmpty()
            DownloadStatus.CANCELLED ->
                getString(R.string.download_notification_cancelled)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(active)
            .setAutoCancel(!active)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(progress.second, progress.first, progress.third)
            .setContentIntent(contentIntent())

        if (active) {
            builder.addAction(
                0,
                getString(R.string.download_notification_cancel),
                cancelIntent(),
            )
        }
        return builder.build()
    }

    private fun mirrorLabel(mirror: DownloadMirror): String = when (mirror) {
        DownloadMirror.MODELSCOPE -> getString(R.string.device_download_source_modelscope)
        DownloadMirror.HUGGINGFACE_MIRROR -> getString(R.string.device_download_source_huggingface_mirror)
        DownloadMirror.HUGGINGFACE -> getString(R.string.device_download_source_huggingface)
        DownloadMirror.SELF_HOSTED -> DownloadTransport.PUBLISHER
        DownloadMirror.OFFICIAL -> "GitHub"
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun cancelIntent(): PendingIntent = PendingIntent.getService(
        this,
        1,
        Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.download_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.download_channel_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun DownloadStatus.isTerminal(): Boolean =
        this == DownloadStatus.COMPLETED ||
            this == DownloadStatus.FAILED ||
            this == DownloadStatus.CANCELLED

    companion object {
        private const val CHANNEL_ID = "model_download"
        private const val NOTIFICATION_ID = 4101
        const val ACTION_CANCEL = "dev.aiharness.action.CANCEL_DOWNLOAD"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadService::class.java),
            )
        }
    }
}
