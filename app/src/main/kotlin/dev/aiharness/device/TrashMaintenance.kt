package dev.aiharness.device

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import dev.aiharness.agent.SafeFileSystem
import java.io.File
import kotlinx.coroutines.*

/** Explicit opt-in only. Runs daily when Android allows; also checked on launch after reboot. */
object TrashMaintenance {
    private const val ID=30130
    fun enabled(context:Context)=context.getSharedPreferences("tool-policy",0).getBoolean("trash_auto_cleanup",false)
    fun setEnabled(context:Context,value:Boolean){check(context.getSharedPreferences("tool-policy",0).edit().putBoolean("trash_auto_cleanup",value).commit());schedule(context)}
    fun schedule(context:Context){
        val scheduler=context.getSystemService(JobScheduler::class.java)
        if(!enabled(context)){scheduler.cancel(ID);return}
        check(scheduler.schedule(JobInfo.Builder(ID,ComponentName(context,TrashCleanupService::class.java)).setPeriodic(24L*60*60*1000).setRequiresBatteryNotLow(true).build())==JobScheduler.RESULT_SUCCESS)
    }
    fun cleanup(context:Context):String {
        if(!enabled(context))return "disabled"
        val result=androidFileOperations(SafeFileSystem(File(context.filesDir,"agent-files"))).purgeExpiredTrash()
        ToolAuditStore(context).use{it.record("trash_auto_cleanup","{}",result)}
        context.getSharedPreferences("tool-policy",0).edit().putString("trash_cleanup_result",result).apply();return result
    }
}
class TrashCleanupService:JobService(){
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    override fun onStartJob(params:JobParameters):Boolean {scope.launch{runCatching{TrashMaintenance.cleanup(this@TrashCleanupService)};jobFinished(params,false)};return true}
    override fun onStopJob(params:JobParameters):Boolean {scope.coroutineContext.cancelChildren();return true}
    override fun onDestroy(){scope.cancel();super.onDestroy()}
}
