package dev.aiharness.device

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.BuildConfig
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class CapabilityRequest(val id: Long, val capability: String)

/** UI-only permission requests. No remembered grant is trusted by a tool. */
@Singleton
class CapabilityBroker @Inject constructor(@ApplicationContext private val context: Context) {
    private val mutex=Mutex()
    private val _request=MutableStateFlow<CapabilityRequest?>(null)
    val request=_request.asStateFlow()
    private var answer:CompletableDeferred<Boolean>?=null
    @Volatile var foreground=false
    private var activity=java.lang.ref.WeakReference<Activity>(null)
    fun attach(value:Activity){activity=java.lang.ref.WeakReference(value)}
    fun detach(value:Activity){if(activity.get()===value){activity.clear();foreground=false}}
    suspend fun ensureForeground(){
        if(foreground)return
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main){
            runCatching{context.getSystemService(android.app.ActivityManager::class.java).appTasks.firstOrNull()?.moveToFront()}
        }
        val restored=withTimeoutOrNull(2500){while(!foreground)kotlinx.coroutines.delay(50);true}==true
        check(restored){"FOREGROUND_REQUIRED：系统未允许恢复Harness前台。请点击Harness通知或手动切回后重试"}
    }
    fun launchVisible(intent:Intent){
        check(foreground){"FOREGROUND_REQUIRED：请切回Harness后重试"}
        val active=activity.get()
        if(active!=null && !active.isFinishing)active.startActivity(intent) else context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    /** Operations that need an Activity (not an application-context launch). Call on main. */
    internal fun requireForegroundActivity(): Activity = activity.get()?.takeIf { foreground && !it.isFinishing && !it.isDestroyed }
        ?: error("FOREGROUND_REQUIRED：请先切回 Harness 前台")

    fun permissions(capability:String):Array<String> = when(capability){
        "photos" -> if(Build.VERSION.SDK_INT>=34) arrayOf(Manifest.permission.READ_MEDIA_IMAGES,Manifest.permission.READ_MEDIA_VIDEO,Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) else if(Build.VERSION.SDK_INT>=33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES,Manifest.permission.READ_MEDIA_VIDEO) else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        "audio" -> if(Build.VERSION.SDK_INT>=33) arrayOf(Manifest.permission.READ_MEDIA_AUDIO) else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        "media_location" -> if(Build.VERSION.SDK_INT>=29)arrayOf(Manifest.permission.ACCESS_MEDIA_LOCATION) else emptyArray()
        "location" -> arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION)
        "notifications" -> if(Build.VERSION.SDK_INT>=33)arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        "calendar" -> arrayOf(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR)
        "contacts" -> arrayOf(Manifest.permission.READ_CONTACTS,Manifest.permission.WRITE_CONTACTS)
        "call_log" -> if(BuildConfig.SIDELOAD)arrayOf(Manifest.permission.READ_CALL_LOG) else emptyArray()
        "sms" -> if(BuildConfig.SIDELOAD)arrayOf(Manifest.permission.READ_SMS) else emptyArray()
        "files" -> if(Build.VERSION.SDK_INT<30 && BuildConfig.SIDELOAD)arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE,Manifest.permission.WRITE_EXTERNAL_STORAGE) else emptyArray()
        else -> emptyArray()
    }
    fun granted(capability:String):Boolean = when(capability){
        "files" -> BuildConfig.SIDELOAD && if(Build.VERSION.SDK_INT>=30)Environment.isExternalStorageManager() else permissions("files").all(::has)
        "overlay" -> BuildConfig.SIDELOAD && Settings.canDrawOverlays(context)
        "exact_alarm" -> BuildConfig.SIDELOAD && (Build.VERSION.SDK_INT<31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
        "photos" -> permissions(capability).any(::has)
        "audio","media_location","location","notifications","calendar","contacts" -> permissions(capability).all(::has)
        "call_log","sms" -> BuildConfig.SIDELOAD && permissions(capability).all(::has)
        "clipboard" -> foreground
        "apps" -> true
        else -> false
    }
    private fun has(permission:String)=ContextCompat.checkSelfPermission(context,permission)==PackageManager.PERMISSION_GRANTED
    suspend fun ask(capability:String):Boolean=mutex.withLock {
        if(granted(capability))return@withLock true
        if(!foreground)return@withLock false
        if(capability in setOf("files","overlay","exact_alarm","call_log","sms") && !BuildConfig.SIDELOAD)return@withLock false
        if(capability !in setOf("files","photos","audio","media_location","location","notifications","calendar","contacts","overlay","exact_alarm","call_log","sms"))return@withLock false
        val deferred=CompletableDeferred<Boolean>();answer=deferred
        _request.value=CapabilityRequest(System.nanoTime(),capability)
        try { withTimeoutOrNull(120_000){deferred.await()}==true && granted(capability) }
        finally {answer=null;_request.value=null}
    }
    fun complete(){answer?.complete(_request.value?.let { granted(it.capability) } ?: false)}
    fun specialIntent(capability:String):Intent? {
        val action=when(capability){
            "files" -> if(Build.VERSION.SDK_INT>=30 && BuildConfig.SIDELOAD)Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION else return null
            "overlay" -> if(BuildConfig.SIDELOAD)Settings.ACTION_MANAGE_OVERLAY_PERMISSION else return null
            "exact_alarm" -> if(Build.VERSION.SDK_INT>=31 && BuildConfig.SIDELOAD)Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM else return null
            else -> return null
        }
        return Intent(action,android.net.Uri.parse("package:${context.packageName}"))
    }
}
