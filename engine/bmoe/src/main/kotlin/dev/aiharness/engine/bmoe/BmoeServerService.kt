package dev.aiharness.engine.bmoe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Qwen4-35B 的局域网服务入口，由规划器校验模型身份与共享模式。
 *
 * 服务只负责进程保活与通知；引擎加载/停止都在 [BmoeServerManager] 内完成。
 */
@AndroidEntryPoint
class BmoeServerService : Service() {

    @Inject
    lateinit var manager: BmoeServerManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var stopRequested = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat(notification("准备启动局域网模型服务…"))
        scope.launch {
            manager.state.collect { state ->
                // A restart for LAN sharing passes through STOPPED for a moment; a stop that
                // stays stopped (chat/lab released the engine) ends the foreground service.
                if (state.status == BmoeStatus.STOPPED) {
                    if (stopRequested) {
                        finishService()
                    } else {
                        scope.launch {
                            delay(2_000)
                            if (!stopRequested && manager.state.value.status == BmoeStatus.STOPPED) {
                                finishService()
                            }
                        }
                    }
                    return@collect
                }
                if (state.status == BmoeStatus.ERROR) {
                    runCatching { notify(notification(state.message.ifBlank { "启动失败" })) }
                    finishService()
                    return@collect
                }
                runCatching { notify(notification(describe(state))) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> scope.launch {
                stopRequested = true
                manager.stop()
                finishService()
            }
            else -> {
                val path = intent?.getStringExtra(EXTRA_MODEL_PATH)
                if (path.isNullOrBlank()) {
                    Log.w(TAG, "start without model path")
                    finishService()
                    return START_NOT_STICKY
                }
                scope.launch {
                    runCatching {
                        manager.ensureSession(File(path), share = true, expectedProfile = BmoeProfile.QWEN4_35B)
                    }.onFailure {
                        Log.e(TAG, "start failed: ${it.message}")
                        manager.markError(it.message ?: "启动失败")
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        // 服务销毁通常意味着用户关闭了局域网服务：停掉子进程，释放 15GB 级内存。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { manager.stop() }
        super.onDestroy()
    }

    private fun describe(state: BmoeServerState): String = when (state.status) {
        BmoeStatus.STARTING -> "正在启动引擎…"
        BmoeStatus.LOADING -> "加载模型中（${state.loadElapsedSeconds.toInt()}s）"
        BmoeStatus.READY -> state.lanBaseUrl?.let { "局域网 API：$it" } ?: "引擎已就绪"
        BmoeStatus.ERROR -> state.message
        BmoeStatus.STOPPED -> "已停止"
    }

    private fun finishService() {
        stopRequested = true
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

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

    private fun notification(text: String): Notification {
        val stop = PendingIntent.getService(
            this,
            2,
            Intent(this, BmoeServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.bmoe_notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, getString(R.string.bmoe_notification_stop), stop)
            .build()
    }

    private fun notify(notification: Notification) {
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.bmoe_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.bmoe_channel_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "AIH-BMOE"
        private const val CHANNEL_ID = "bmoe_lan"
        private const val NOTIFICATION_ID = 4201
        private const val ACTION_STOP = "dev.aiharness.engine.bmoe.STOP"
        private const val EXTRA_MODEL_PATH = "model_path"

        fun start(context: Context, modelPath: String) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, BmoeServerService::class.java).putExtra(EXTRA_MODEL_PATH, modelPath),
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, BmoeServerService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
