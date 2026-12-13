package dev.aiharness.device

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.aiharness.MainActivity
import dev.aiharness.ui.meetingStatus
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

@AndroidEntryPoint
class MeetingRecordingService : Service() {
    @Inject lateinit var recorder: MeetingRecorder
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val foreground = MeetingRecordingForeground()
    private var lastStartId = 0
    private var pendingCommands = 0

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("meetings", "会议录音", NotificationManager.IMPORTANCE_LOW),
        )
        scope.launch {
            combine(recorder.foregroundCapture, recorder.state) { command, state -> command to state }
                .collect { render() }
        }
    }

    private fun render() {
        if (lastStartId == 0 || !foreground.open) return
        val command = recorder.foregroundCapture.value?.takeIf(foreground::owns)
        val state = recorder.state.value
        when {
            command != null -> show("${meetingStatus(state.takeIf { it.sessionId == command.sessionId }?.status)} · 待转写 ${state.takeIf { it.sessionId == command.sessionId }?.pending ?: 0} 段", command)
            pendingCommands > 0 -> show("正在准备会议录音")
            else -> stopSelfResult(lastStartId)
        }
    }

    private fun show(text: String, command: MeetingRecordingForeground.Command? = null) {
        fun action(name: String, owner: MeetingRecordingForeground.Command): PendingIntent =
            PendingIntent.getService(this, 0, Intent(this, MeetingRecordingService::class.java)
                .setAction(name).setData(Uri.fromParts(ACTION_URI, owner.notificationToken, null)), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, "meetings")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("会议转写")
            .setContentText(text).setContentIntent(open).setOngoing(true)
        if (command != null) {
            notification.addAction(0, "暂停", action("pause", command))
                .addAction(0, "停止", action("stop", command))
        }
        ServiceCompat.startForeground(this, 4301, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val action = intent?.action
        if (action == "pause" || action == "stop") {
            val command = recorder.foregroundCapture.value
            val token = intent.data?.takeIf { it.scheme == ACTION_URI }?.schemeSpecificPart
            if (command != null && foreground.accepts(command, token)) {
                recorder.controlForeground(command, stop = action == "stop")
            }
        } else if (action == "start" || action == "retry") {
            intent.getStringExtra("id")?.let { id ->
                pendingCommands++
                render() // Meet the FGS deadline before invoking recorder work.
                val request = if (action == "retry") recorder.retry(id, foreground) else
                    recorder.start(id, intent.getBooleanExtra("local", false), intent.getBooleanExtra("retain", false), foreground,
                        senseVoice = intent.getBooleanExtra(MEETING_SENSEVOICE, false))
                scope.launch {
                    request.join()
                    pendingCommands--
                    render()
                }
            }
        }
        render()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        recorder.teardownForeground(foreground)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private companion object { const val ACTION_URI = "aiharness-meeting-command" }
}
