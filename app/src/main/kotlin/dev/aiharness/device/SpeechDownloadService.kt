package dev.aiharness.device

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

@AndroidEntryPoint
class SpeechDownloadService:Service(){
    @Inject lateinit var assets:SpeechAssets
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    override fun onCreate(){super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("speech-downloads","语音模型下载",NotificationManager.IMPORTANCE_LOW))
        notify("准备下载")
        scope.launch{combine(assets.progress,assets.running){p,r->p to r}.collect{(p,r)->if(r)notify(p)else{stopForeground(STOP_FOREGROUND_REMOVE);stopSelf()}}}
    }
    private fun notify(text:String){
        val cancel=PendingIntent.getService(this,1,Intent(this,SpeechDownloadService::class.java).setAction("cancel"),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n=NotificationCompat.Builder(this,"speech-downloads").setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("语音模型下载").setContentText(text).setOngoing(true).addAction(0,"取消",cancel).build()
        ServiceCompat.startForeground(this,4302,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{if(intent?.action=="cancel")assets.cancel();return START_NOT_STICKY}
    override fun onTimeout(startId:Int,fgsType:Int){assets.cancel();stopSelf()}
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onDestroy(){scope.cancel();super.onDestroy()}
    companion object{fun start(context:Context){ContextCompat.startForegroundService(context,Intent(context,SpeechDownloadService::class.java))}}
}
