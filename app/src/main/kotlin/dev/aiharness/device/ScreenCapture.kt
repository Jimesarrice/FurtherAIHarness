package dev.aiharness.device

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class ScreenCaptureRequest(val id:Long,val path:String)

/** A new system consent is requested for every single frame. Grants are never retained. */
@Singleton
class ScreenCaptureBroker @Inject constructor(@ApplicationContext private val context:Context,private val capabilities:CapabilityBroker){
    private val mutex=Mutex()
    private val state=MutableStateFlow<ScreenCaptureRequest?>(null)
    val request=state.asStateFlow()
    private var answer:CompletableDeferred<String>?=null
    suspend fun capture(file:File):String=mutex.withLock{
        require(capabilities.foreground){"截屏需要应用前台和每次系统授权"}
        require(!file.exists()){"截屏目标已存在"}
        val deferred=CompletableDeferred<String>();answer=deferred
        state.value=ScreenCaptureRequest(System.nanoTime(),file.path)
        try{withTimeoutOrNull(120_000){deferred.await()}?:error("截屏授权或采集超时")}
        finally{state.value=null;answer=null;context.stopService(Intent(context,ScreenCaptureService::class.java))}
    }
    fun consent(id:Long,result:Int,data:Intent?){
        val pending=state.value?.takeIf{it.id==id}?:return
        if(result!=Activity.RESULT_OK || data==null){complete(id,"ERROR 系统截屏授权被拒绝");return}
        try{val intent=Intent(context,ScreenCaptureService::class.java).putExtra("request",id).putExtra("path",pending.path).putExtra("result",result).putExtra("data",data)
            androidx.core.content.ContextCompat.startForegroundService(context,intent)
        }catch(e:Exception){complete(id,"ERROR ${e.message}")}
    }
    fun complete(id:Long,result:String){if(state.value?.id==id)answer?.complete(result)}
}

@AndroidEntryPoint
class ScreenCaptureService:Service(){
    @Inject lateinit var broker:ScreenCaptureBroker
    private val handler=Handler(Looper.getMainLooper())
    private var projection:MediaProjection?=null
    private var display:VirtualDisplay?=null
    private var reader:ImageReader?=null
    private var requestId=0L
    private var finished=false
    private val callback=object:MediaProjection.Callback(){override fun onStop(){finish("ERROR 截屏会话已停止")}}
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        if(projection!=null || finished)return START_NOT_STICKY
        requestId=intent?.getLongExtra("request",0)?:0
        try{
            val manager=getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("screen-capture","单次截屏",NotificationManager.IMPORTANCE_LOW))
            val notification=NotificationCompat.Builder(this,"screen-capture").setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle("Further AI Harness 单次截屏").setContentText("采集一帧后立即停止；不会自动上传").build()
            ServiceCompat.startForeground(this,18032,notification,if(Build.VERSION.SDK_INT>=29)ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
            @Suppress("DEPRECATION") val data=intent?.getParcelableExtra<Intent>("data")?:error("缺少系统授权")
            projection=getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra("result",Activity.RESULT_CANCELED),data)
            projection!!.registerCallback(callback,handler)
            val metrics=resources.displayMetrics
            val width=metrics.widthPixels.coerceAtLeast(1);val height=metrics.heightPixels.coerceAtLeast(1)
            require(width.toLong()*height<=20_000_000){"屏幕尺寸超限"}
            val target=File(intent.getStringExtra("path")?:error("缺少目标"));require(!target.exists());target.parentFile?.mkdirs()
            reader=ImageReader.newInstance(width,height,PixelFormat.RGBA_8888,2)
            reader!!.setOnImageAvailableListener({source->
                if(!finished)try{
                    source.acquireLatestImage()?.use{image->
                        val plane=image.planes[0];val paddedWidth=width+(plane.rowStride-plane.pixelStride*width)/plane.pixelStride
                        val bitmap=Bitmap.createBitmap(paddedWidth,height,Bitmap.Config.ARGB_8888)
                        val cropped:Bitmap
                        try{bitmap.copyPixelsFromBuffer(plane.buffer);cropped=Bitmap.createBitmap(bitmap,0,0,width,height)
                            var created=false
                            try{require(target.createNewFile()){"目标已存在"};created=true;target.outputStream().use{check(cropped.compress(Bitmap.CompressFormat.PNG,100,it))}}
                            catch(e:Exception){if(created)target.delete();throw e}
                            finally{if(cropped!==bitmap)cropped.recycle()}
                        }finally{bitmap.recycle()}
                        finish("已保存单次截屏 ${target.path}；未上传")
                    }
                }catch(e:Exception){finish("ERROR 截屏失败：${e.message}")}
            },handler)
            display=projection!!.createVirtualDisplay("AIHarness-single-frame",width,height,metrics.densityDpi,DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,reader!!.surface,null,handler)
            handler.postDelayed({finish("ERROR 截屏采集超时")},15_000)
        }catch(e:Exception){finish("ERROR 截屏失败：${e.message}")}
        return START_NOT_STICKY
    }
    private fun finish(result:String){if(finished)return;finished=true;broker.complete(requestId,result);stopSelf()}
    override fun onDestroy(){
        handler.removeCallbacksAndMessages(null);display?.release();reader?.close()
        projection?.unregisterCallback(callback);projection?.stop();projection=null
        if(!finished)broker.complete(requestId,"ERROR 截屏已取消")
        stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy()
    }
}
