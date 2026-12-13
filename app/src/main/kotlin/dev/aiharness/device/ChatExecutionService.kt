package dev.aiharness.device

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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.aiharness.feature.chat.ChatRuntimeRegistry
import javax.inject.Inject

/** Navigation does not own this service or the conversation jobs. No automatic paid retry after death. */
@AndroidEntryPoint
class ChatExecutionService:Service(){
    @Inject lateinit var registry:ChatRuntimeRegistry
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onCreate(){
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL,"对话后台任务",NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        val active=synchronized(tasks){tasks.toMap()}
        if(active.isEmpty()){stopSelf();return START_NOT_STICKY}
        val open=packageManager.getLaunchIntentForPackage(packageName)!!.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending=PendingIntent.getActivity(this,1901,open,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val approval=active.values.count{it.second}
        val notification=NotificationCompat.Builder(this,CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("${active.size}个对话任务运行中")
            .setContentText(if(approval>0)"${approval}个任务等待审批，打开应用继续" else active.values.joinToString(" · "){it.first}.take(120))
            .setContentIntent(pending).setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS).build()
        if(Build.VERSION.SDK_INT>=29)startForeground(ID,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID,notification)
        return START_NOT_STICKY
    }
    override fun onTimeout(startId:Int,fgsType:Int){
        registry.stopAll()
        synchronized(tasks){tasks.clear()}
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    companion object{
        private const val CHANNEL="chat-background"
        private const val ID=1901
        private val tasks=linkedMapOf<String,Pair<String,Boolean>>()
        fun update(context:Context,id:String,title:String,running:Boolean,approval:Boolean){
            val active=synchronized(tasks){if(running)tasks[id]=title to approval else tasks.remove(id);tasks.isNotEmpty()}
            val intent=Intent(context,ChatExecutionService::class.java)
            if(active)runCatching{ContextCompat.startForegroundService(context,intent)}.onFailure{android.util.Log.w("AIH-CHAT","Unable to start background task protection",it)} else context.stopService(intent)
        }
    }
}
