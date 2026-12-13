package dev.aiharness.device

import android.content.Context
import android.os.Build
import android.os.Environment
import android.system.Os
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.BuildConfig
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.*

/** Read-only probes run under the app UID, independently of the tool path policy. Never list names or read contents. */
@Singleton
class StorageDiagnostics @Inject constructor(@ApplicationContext private val context:Context,private val capabilities:CapabilityBroker){
    fun report():String {
        val root=Environment.getExternalStorageDirectory()
        val granted=capabilities.granted("files")
        val result=buildJsonObject{
            put("time",System.currentTimeMillis());put("api",Build.VERSION.SDK_INT);put("uid",android.os.Process.myUid());put("package",context.packageName);put("distribution",if(BuildConfig.SIDELOAD)"sideload" else "play");put("all_files",granted)
            put("mode",if(granted)"shared_storage" else "private_only");put("workspace",File(context.filesDir,"agent-files").path)
            put("storage_breakdown",Json.parseToJsonElement(AppStorageUsage(context).report()))
            put("own_storage",buildJsonObject{
                put("free_bytes",context.filesDir.usableSpace)
                try{
                    val manager=context.getSystemService(android.app.usage.StorageStatsManager::class.java)
                    val stats=manager.queryStatsForPackage(android.os.storage.StorageManager.UUID_DEFAULT,context.packageName,android.os.Process.myUserHandle())
                    put("app_bytes",stats.appBytes);put("data_bytes",stats.dataBytes);put("cache_bytes",stats.cacheBytes)
                    put("note","系统对本包的当前统计；data_bytes包含cache_bytes，不能重复相加。无历史基线时不能归因全盘空间变化。")
                }catch(e:Exception){put("unavailable",e.javaClass.simpleName)}
            })
            put("note",if(granted)"仅对这些目录本身stat/opendir，不读取其他应用内容；应用工具仍拒绝Android/data和obb" else "尚未授予所有文件访问；不能据此推断授予后的Android/data/obb可达性")
            put("probes",buildJsonArray{listOf(root,File(root,"Download"),File(root,"Android/data"),File(root,"Android/obb")).forEach{dir->add(buildJsonObject{
                put("path",dir.path);put("tool_policy",if(dir.path.contains("/Android/"))"denied" else if(granted)"allowed" else "denied_without_grant")
                try{val stat=Os.stat(dir.path);put("stat","ok");put("mode_bits",stat.st_mode)}catch(e:Exception){put("stat","${e.javaClass.simpleName}: ${e.message}")}
                try{val stream=java.nio.file.Files.newDirectoryStream(dir.toPath());stream.use{it.iterator().hasNext()};put("opendir","ok")}catch(e:Exception){put("opendir","${e.javaClass.simpleName}: ${e.message}")}
            })}})
        }.toString()
        File(context.filesDir,"storage-diagnostic.json").writeText(result)
        return result
    }
}
