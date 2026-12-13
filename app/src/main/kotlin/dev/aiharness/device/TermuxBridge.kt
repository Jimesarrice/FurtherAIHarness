package dev.aiharness.device

import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.*
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** User settings only: no tool exists that can enable Termux access. */
@Singleton
class DevelopmentAccess @Inject constructor(@ApplicationContext context:Context){
    private val prefs=context.getSharedPreferences("development-access",Context.MODE_PRIVATE)
    var scriptsEnabled:Boolean get()=prefs.getBoolean("scripts",true);set(v){check(prefs.edit().putBoolean("scripts",v).commit())}
    val termuxAuthorized get()=prefs.getInt("termux_terms_version",0)==1
    fun authorizeTermux(){check(prefs.edit().putInt("termux_terms_version",1).putLong("termux_authorized_at",System.currentTimeMillis()).commit())}
    fun revokeTermux(){check(prefs.edit().remove("termux_terms_version").commit())}
}

/** Termux v0.109+ RUN_COMMAND protocol; results use one-shot mutable, explicit PendingIntents.
 * Timeout is enforced inside Termux by coreutils timeout. No claim of cancellation on lost callback.
 */
@Singleton
class TermuxBridge @Inject constructor(@ApplicationContext private val context:Context,val access:DevelopmentAccess,private val capabilities:CapabilityBroker){
    private val root get()=File(context.filesDir,"development/termux-runs").apply{mkdirs()}
    private val lock=Any()
    private fun record(id:String):File{require(Regex("[a-f0-9-]{36}").matches(id)){"TERMUX_RUN_ID_INVALID"};return File(root,"$id.json")}
    private fun save(id:String,value:JsonObject)=synchronized(lock){val target=record(id);val temp=File(root,"$id.tmp");java.io.FileOutputStream(temp).use{it.write(value.toString().toByteArray());it.fd.sync()};java.nio.file.Files.move(temp.toPath(),target.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE);check(target.readText()==value.toString()){"TERMUX_JOURNAL_VERIFY_FAILED：${target.path}"}}
    fun status(id:String):String=synchronized(lock){val f=record(id);require(f.isFile){"TERMUX_RUN_NOT_FOUND：$id"};f.readText()}
    fun installed():Boolean=runCatching{@Suppress("DEPRECATION") context.packageManager.getPackageInfo("com.termux",0)}.isSuccess
    fun permissionGranted()=ContextCompat.checkSelfPermission(context,PERMISSION)==PackageManager.PERMISSION_GRANTED
    fun diagnostics():String {
        val installed = installed()
        val authorized = access.termuxAuthorized
        val permission = permissionGranted()
        val checks = listOf(
            Triple("installation", installed, if(installed) "TERMUX_INSTALLED" else "TERMUX_NOT_INSTALLED"),
            Triple("authorization", authorized, if(authorized) "TERMUX_AUTHORIZED" else "TERMUX_NOT_AUTHORIZED"),
            Triple("permission", permission, if(permission) "TERMUX_PERMISSION_GRANTED" else "TERMUX_PERMISSION_REQUIRED"),
            Triple("external_apps", false, "TERMUX_BRIDGE_UNVERIFIED"),
        ).map { (name, ok, code) -> DevelopmentDiagnostics.decorate(context,buildJsonObject {
            put("name",name);put("ok",ok);put("code",code)
        }) }
        val next = checks.first { it["ok"]?.jsonPrimitive?.booleanOrNull != true }
        return buildJsonObject {
            put("code",next.s("code"));put("message",next.s("message"));put("action",next.s("action"))
            put("authorized",authorized);put("installed",installed);put("run_command_permission",permission)
            put("allow_external_apps","unknown_until_command_result");put("runtime_uid","Termux own UID; no implicit root/ADB/shell privileges")
            put("checks",JsonArray(checks))
        }.toString()
    }
    private suspend fun diagnosticResult(block: suspend () -> ToolResult): ToolResult = try {
        block()
    } catch(e:Exception) { DevelopmentDiagnostics.failure(context,e) }

    private fun runResult(id: String): ToolResult {
        val record = Json.parseToJsonElement(status(id)).jsonObject
        val exit = (record["exit_code"] as? JsonPrimitive)?.intOrNull
        val cancel = record.s("kind").startsWith("cancel:")
        val code = when {
            record.s("state") in setOf("dispatch_failed", "termux_error") -> "TERMUX_DISPATCH_FAILED"
            exit == null || exit == 0 -> null
            cancel && exit == 2 -> "TERMUX_CANCEL_UNKNOWN"
            cancel && exit == 4 -> "TERMUX_CANCEL_ID_MISMATCH"
            cancel -> "TERMUX_CANCEL_FAILED"
            exit == 124 -> "TERMUX_COMMAND_TIMEOUT"
            exit == 127 && record.s("stderr").startsWith("TERMUX_TIMEOUT_MISSING:") -> "TERMUX_TIMEOUT_MISSING"
            else -> "TERMUX_COMMAND_FAILED"
        }
        return if(code == null) ToolResult(record.toString()) else DevelopmentDiagnostics.asError(
            DevelopmentDiagnostics.decorate(context,JsonObject(record + mapOf("code" to JsonPrimitive(code), "ok" to JsonPrimitive(false))))
        )
    }
    fun definitions():List<ToolDefinition> = listOf(
        ToolDefinition(ToolSchema("termux_status","无参数时只读检查 Termux 安装、手动授权和系统 RUN_COMMAND 权限。可选 run_id 用于读取已有命令结果。",STATUS_PARAMS),true,false,ToolExecutor{a->val id=dev.aiharness.core.engine.ToolArguments.parseObject(a).s("run_id");diagnosticResult{if(id.isBlank()) ToolResult(diagnostics()) else runResult(id)}})
    )+if(!access.termuxAuthorized)emptyList() else listOf(
        ToolDefinition(ToolSchema("termux_run","在用户手动授权的Termux中运行executable及arguments数组；L3。默认cwd为Termux home，timeout_seconds=120（1..1800）。真实超时由Termux coreutils timeout实施。立即返回run_id，termux_status取结果。可用bash/python/java/构建和已授权ADB；权限等同Termux，不保证root/系统控制。输出或文件可能含隐私。",PARAMS),false,false,ToolExecutor{raw->diagnosticResult{run(Json.parseToJsonElement(raw).jsonObject)}},approvalLevel={3},approvalSummary={"Termux任意命令执行（L3）\n命令可读写Termux可访问文件、联网、安装构建依赖及驱动已配对ADB。撤销无法覆盖任意shell副作用；输出将返回当前模型。端侧模型不适合手机控制。\n$it"}),
        ToolDefinition(ToolSchema("termux_cancel","请求终止run_id对应的受管命令。校验/proc命令标识后发TERM；需等待原run结果确认终止，失联不会宣称已停止。",PARAMS),false,false,ToolExecutor{raw->diagnosticResult{cancel(Json.parseToJsonElement(raw).jsonObject.s("run_id"))}},approvalLevel={3}),
    )
    private fun checkAccess(){check(access.termuxAuthorized){"TERMUX_NOT_AUTHORIZED：请在设置 > 开发与手机控制手动完成两次确认"};check(installed()){"TERMUX_NOT_INSTALLED：请安装官方Termux并打开初始化"};check(permissionGranted()){"TERMUX_PERMISSION_REQUIRED：请在系统设置 > Harness > 权限 > 其他权限授予运行Termux命令"}}
    private suspend fun run(a:JsonObject):ToolResult {
        checkAccess();val executable=a.s("executable");validatePath(executable,true);val cwd=a.s("workdir",HOME);validatePath(cwd,false)
        val args=a["arguments"]?.jsonArray?.map{it.jsonPrimitive.content}.orEmpty();require(args.size<=128 && args.sumOf{it.toByteArray().size}+executable.length+cwd.length<=32768 && args.none{it.contains('\u0000')}){"TERMUX_ARGUMENT_LIMIT"}
        val timeout=a.i("timeout_seconds",120);require(timeout in 1..1800){"TERMUX_TIMEOUT_INVALID"}
        val id=UUID.randomUUID().toString()
        val script="""umask 077
mkdir -p '${HOME}/.aiharness-runs' || exit 125
marker='${HOME}/.aiharness-runs/$id.pid'
printf '%s' "${'$'}${'$'}" > "${'$'}marker" || exit 125
cleanup(){ rm -f -- "${'$'}marker"; }
trap cleanup EXIT
if [ ! -x '${BIN}/timeout' ]; then printf '%s\n' 'TERMUX_TIMEOUT_MISSING: pkg install coreutils' >&2; exit 127; fi
'${BIN}/timeout' --signal=TERM --kill-after=5s ${timeout}s "${'$'}@" &
child=${'$'}!
trap 'kill -TERM "${'$'}child" 2>/dev/null; wait "${'$'}child"; exit 143' TERM INT
wait "${'$'}child"
result=${'$'}?
exit "${'$'}result"
"""
        return dispatch(id,"${BIN}/bash",listOf("-c",script,"aiharness-$id",executable)+args,cwd,"run",timeout)
    }
    private suspend fun cancel(id:String):ToolResult {
        checkAccess();val original=Json.parseToJsonElement(status(id)).jsonObject
        require(original.s("kind")=="run" && original.s("state")=="submitted"){"TERMUX_NOT_RUNNING：任务已返回结果或不是可取消运行"}
        val script="""marker='$HOME/.aiharness-runs/$id.pid'
[ -r "${'$'}marker" ] || { echo 'TERMUX_CANCEL_UNKNOWN: marker missing; inspect original result'; exit 2; }
pid=${'$'}(cat "${'$'}marker")
case "${'$'}pid" in ''|*[!0-9]*) exit 3;; esac
[ "${'$'}pid" -gt 1 ] || exit 3
tr '\000' '\n' < "/proc/${'$'}pid/cmdline" | grep -Fx 'aiharness-$id' >/dev/null || { echo 'TERMUX_CANCEL_ID_MISMATCH'; exit 4; }
kill -TERM "${'$'}pid" || exit 5
echo 'Cancellation requested; check original run callback for final state'
"""
        return dispatch(UUID.randomUUID().toString(),"$BIN/bash",listOf("-c",script),HOME,"cancel:$id",30)
    }
    private suspend fun dispatch(id:String,executable:String,args:List<String>,cwd:String,kind:String,timeout:Int):ToolResult {
        checkAccess();capabilities.ensureForeground();checkAccess()
        synchronized(lock){val records=root.listFiles()?.filter{it.extension=="json"}.orEmpty();require(records.count{runCatching{Json.parseToJsonElement(it.readText()).jsonObject.s("state")=="submitted"}.getOrDefault(true)}<16){"TERMUX_TOO_MANY_PENDING：最多16个未完成运行"};records.sortedByDescending{it.lastModified()}.drop(50).filter{runCatching{Json.parseToJsonElement(it.readText()).jsonObject.s("state")!="submitted"}.getOrDefault(false)}.forEach{it.delete()}}
        val callback=Intent(context,TermuxResultReceiver::class.java).setAction("${context.packageName}.TERMUX_RESULT").setData(Uri.parse("aiharness-termux://result/$id"))
        val pending=PendingIntent.getBroadcast(context,0,callback,PendingIntent.FLAG_ONE_SHOT or if(Build.VERSION.SDK_INT>=31)PendingIntent.FLAG_MUTABLE else 0)
        val value=buildJsonObject{put("run_id",id);put("kind",kind);put("state","submitted");put("submitted_at",System.currentTimeMillis());put("timeout_seconds",timeout);put("workdir",cwd);put("callback_warning","若长时间无结果，可能是Termux未初始化、allow-external-apps未开启或系统杀进程；未知不等于已停止")}
        save(id,value)
        val intent=Intent("com.termux.RUN_COMMAND").setClassName("com.termux","com.termux.app.RunCommandService")
            .putExtra("com.termux.RUN_COMMAND_PATH",executable).putExtra("com.termux.RUN_COMMAND_ARGUMENTS",args.toTypedArray())
            .putExtra("com.termux.RUN_COMMAND_WORKDIR",cwd).putExtra("com.termux.RUN_COMMAND_BACKGROUND",true)
            .putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL","Harness $id").putExtra("com.termux.RUN_COMMAND_PENDING_INTENT",pending)
        try{withContext(Dispatchers.Main){checkNotNull(context.startService(intent)){"Termux service not resolved"}}}
        catch(e:Exception){if(e is CancellationException)throw e;pending.cancel();save(id,JsonObject(value+mapOf("state" to JsonPrimitive("dispatch_failed"),"error" to JsonPrimitive(e.message.orEmpty()))));return DevelopmentDiagnostics.failure(context,"TERMUX_DISPATCH_FAILED",e.message.orEmpty())}
        return ToolResult("run_id=$id\n已提交Termux；尚未确认执行成功。使用termux_status查询真实退出码/输出。timeout=${timeout}s\n副作用由Termux命令决定，Harness回收站不覆盖这些操作。")
    }
    fun receive(intent:Intent):String {
        val uri=intent.data?:return "missing_uri";if(uri.scheme!="aiharness-termux" || uri.host!="result")return "invalid_uri:$uri"
        val id=uri.lastPathSegment?:return "missing_id"
        synchronized(lock){val original=runCatching{Json.parseToJsonElement(status(id)).jsonObject}.getOrNull()?:return "unknown_id:$id"
            if(original.s("state")!="submitted")return "not_pending:${original.s("state")}" 
            val result=intent.getBundleExtra("result")?:return "missing_bundle"
            val error=result.getInt("err",-1);val exit=if(result.containsKey("exitCode"))result.getInt("exitCode") else null
            save(id,JsonObject(original+buildJsonObject{put("state",if(error==-1 && exit!=null)"completed" else "termux_error");put("received_at",System.currentTimeMillis());exit?.let{put("exit_code",it)};put("termux_error",error);put("error_message",result.getString("errmsg","").take(8192));put("stdout",result.getString("stdout","").takeLast(32768));put("stderr",result.getString("stderr","").takeLast(16384));put("stdout_original_length",result.getString("stdout_original_length")?:result.getString("stdout","").length.toString());put("stderr_original_length",result.getString("stderr_original_length")?:result.getString("stderr","").length.toString());put("output_is_untrusted",true)}))
        }
        return "stored"
    }
    companion object {
        const val PERMISSION="com.termux.permission.RUN_COMMAND"
        const val HOME="/data/data/com.termux/files/home"
        const val BIN="/data/data/com.termux/files/usr/bin"
        fun validatePath(path:String,executable:Boolean){require(path.startsWith("/") && path.length<=1024 && path.none{it=='\u0000'||it=='\n'||it=='\r'} && path.split('/').none{it==".."||it=="."}){"TERMUX_PATH_INVALID"};if(executable)require(path.startsWith("$BIN/") || path.startsWith("$HOME/")){"TERMUX_EXECUTABLE_PATH：使用Termux bin/home的绝对路径"}}
        private const val STATUS_PARAMS = """{"type":"object","properties":{"run_id":{"type":"string","description":"可选的已有命令 ID"}},"additionalProperties":false}"""
        const val PARAMS="""{"type":"object","properties":{"run_id":{"type":"string"},"executable":{"type":"string"},"arguments":{"type":"array","items":{"type":"string"}},"workdir":{"type":"string"},"timeout_seconds":{"type":"integer"}}}"""
    }
}

@dagger.hilt.android.AndroidEntryPoint
class TermuxResultReceiver:BroadcastReceiver(){
    @Inject lateinit var bridge:TermuxBridge
    override fun onReceive(context:Context,intent:Intent){runCatching{bridge.receive(intent)}}
}
