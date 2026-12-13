package dev.aiharness.device.interpret

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.aiharness.core.ui.R
import dev.aiharness.feature.interpret.Phase
import dev.aiharness.ui.interpret.interpretNotificationStatus
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@AndroidEntryPoint
class InterpretService : Service() {
    @Inject internal lateinit var coordinator: InterpretCoordinator
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val host get() = coordinator.host
    private var token: String? = null
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.interpret_title), NotificationManager.IMPORTANCE_LOW),
        )
        scope.launch {
            host.foreground.collect { run ->
                val owned = token ?: return@collect
                if (run?.token != owned) stopOwned()
                else notification(owned, run.phase)?.let {
                    // Updating status isn't a new microphone promotion (the app may now be backgrounded).
                    try { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, it) }
                    catch (_: SecurityException) { /* Notifications disabled; the microphone FGS is already up. */ }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START -> {
                val requested = intent.getStringExtra(EXTRA_TOKEN)
                if (requested != null && host.accepts(requested)) {
                    token = requested
                    // Do not call the session until the microphone FGS is actually promoted.
                    if (show(requested, Phase.PREPARING)) scope.launch {
                        if (!host.promote(requested) && token == requested) stopOwned()
                    } else {
                        host.foregroundLost(requested)
                        stopOwned()
                    }
                }
            }
            ACTION_STOP -> {
                val request = intent.data?.takeIf { it.scheme == STOP_SCHEME }?.schemeSpecificPart
                if (request != null && token == request) host.stopFromNotification(request)
            }
        }
        if (token == null) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    private fun show(owner: String, phase: Phase): Boolean {
        val notification = notification(owner, phase) ?: return false
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            true
        } catch (_: RuntimeException) { false }
    }

    private fun notification(owner: String, phase: Phase): Notification? {
        val stop = PendingIntent.getService(this, 0, Intent(this, InterpretService::class.java)
            .setAction(ACTION_STOP).setData(Uri.fromParts(STOP_SCHEME, owner, null)), PendingIntent.FLAG_IMMUTABLE)
        return interpretNotification(this, phase, stop)
    }

    private fun stopOwned() {
        token = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(lastStartId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        token?.let(host::foregroundLost)
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    internal companion object {
        const val ACTION_START = "dev.aiharness.interpret.START"
        const val EXTRA_TOKEN = "interpret_run_token"
        private const val ACTION_STOP = "dev.aiharness.interpret.STOP"
        private const val STOP_SCHEME = "aiharness-interpret-stop"
        private const val NOTIFICATION_ID = 4302
    }
}

private const val CHANNEL = "interpret"

/** Only this fixed localization and a scoped stop control can enter a notification. */
internal fun interpretNotification(context: Context, phase: Phase, stop: PendingIntent): Notification? {
    val status = interpretNotificationStatus(phase) ?: return null
    return NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle(context.getString(R.string.interpret_title))
        .setContentText(context.getString(status))
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .addAction(0, context.getString(R.string.interpret_stop), stop)
        .build()
}
