package dev.aiharness.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.BuildConfig
import dev.aiharness.agent.*
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

@Singleton
class DevelopmentInstaller @Inject constructor(@ApplicationContext private val context:Context,private val capabilities:CapabilityBroker,val client:ApkToolchainClient,private val termux:TermuxBridge){
    private val _progress=MutableStateFlow("");val progress=_progress.asStateFlow()
    fun definitions()=listOf(
        prepareTool("apk_toolchain_prepare",false),prepareTool("termux_prepare",true),
        ToolDefinition(ToolSchema("apk_development_guide","读取APP内置端侧APK完整开发Skill、预设下载/源码/校验链接及当前环境状态。只读，不下载或授权。","{\"type\":\"object\",\"properties\":{}}"),true,false,ToolExecutor{client.developmentRejection() ?: ToolResult(guide())},preflight={client.developmentRejection()})
    )
    private fun prepareTool(name:String,isTermux:Boolean)=ToolDefinition(ToolSchema(name,
        if(isTermux)"准备Termux：缺失时优先官方GitHub，失败使用发布者备用直链；验固定SHA256。action=install/download/status/open/settings，系统确认仍由用户完成。" else "D工具链已内置主APP，无需下载或安装独立应用。status/install/download/settings 返回当前启用与实际自检状态；open在用户已加载后解包内置数据。不会自动授权，自检另用apk_toolchain_check。",PARAMS),false,false,
        ToolExecutor{raw->prepare(isTermux,Json.parseToJsonElement(raw).jsonObject.s("action","install"))},
        approvalLevel={raw->val action=Json.parseToJsonElement(raw).jsonObject.s("action","install");if(!isTermux)if(action=="open")3 else 0 else when(action){"status"->0;"download","settings"->2;else->3}},
        approvalSummary={raw->if(isTermux)"Termux官方安装准备\n$raw\n固定哈希验证；系统确认仍由用户完成。" else "APP内置D工具链准备\n$raw\n不联网、不安装独立应用、不自动启用。"},preflight={if(isTermux)null else client.compatibility().rejection()?.let{DevelopmentDiagnostics.localizeError(context,it)}})
    private fun installed(isTermux:Boolean)=if(isTermux)termux.installed() else true
    fun status(isTermux:Boolean):String=buildJsonObject{
        val environment=if(isTermux)Json.parseToJsonElement(termux.diagnostics()).jsonObject else client.statusJson()
        put("state",if(!isTermux)"BUNDLED" else if(installed(true))"INSTALLED" else "NOT_INSTALLED")
        put("package",if(isTermux)"com.termux" else client.packageName)
        put("environment",environment)
        put("code",environment.s("code",environment.s("state")))
        put("message",environment.s("message"));put("action",environment.s("action"))
        if(isTermux){put("download_url",DevelopmentDownloads.TERMUX_URL);put("fallback_url",DevelopmentDownloads.TERMUX_MIRROR_URL);put("checksums_url",DevelopmentDownloads.TERMUX_CHECKSUMS_URL);put("sha256",DevelopmentDownloads.TERMUX_SHA256)}
        else {put("deployment","embedded");put("download_required",false);put("companion_required",false);put("runtime_state",environment.getValue("state"));put("runtime_verified",environment.getValue("runtime_verified"))}
        put("progress",_progress.value);put("next_step",if(isTermux)JsonPrimitive(environment.s("action")) else environment.getValue("next_step"))
    }.toString()
    fun guide()=buildString{
        append(ApkDevelopmentSkill.skill.instructions);append("\n\n当前内置工具链：").append(client.status());append("\nTermux：").append(termux.diagnostics())
        append("\n本分支D工具链随主APP安装，不使用外部工具链下载地址。对应源码在私有GitHub集成分支及发布资产中。")
        append("\nTermux官方来源：").append(DevelopmentDownloads.TERMUX_PAGE).append("\nTermux备用下载：").append(DevelopmentDownloads.TERMUX_MIRROR_URL).append("\nTermux校验：").append(DevelopmentDownloads.TERMUX_CHECKSUMS_URL)
    }
    @Suppress("DEPRECATION") private fun verifyTermux(file:File){val flags=if(android.os.Build.VERSION.SDK_INT>=28)PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES;val archive=context.packageManager.getPackageArchiveInfo(file.path,flags)?:error("TERMUX_APK_INVALID");require(archive.packageName=="com.termux" && archive.versionCode>=1002){"TERMUX_PACKAGE_INVALID"}}
    suspend fun downloadTermux():File{check(BuildConfig.SIDELOAD){"D_TOOLCHAIN_UNAVAILABLE_IN_DISTRIBUTION"};return DevelopmentDownloads.fetch(DevelopmentDownloads.termux,File(context.cacheDir,"outgoing"),{_progress.value=it},::verifyTermux)}
    internal suspend fun verifyTermuxFallback():File{
        check(BuildConfig.SIDELOAD)
        val directory=File(context.cacheDir,"outgoing/termux-mirror-acceptance-${java.util.UUID.randomUUID()}")
        return DevelopmentDownloads.fetch(DevelopmentDownloads.termux,directory,{_progress.value=it},::verifyTermux){url->
            if(url.host=="github.com")throw java.net.UnknownHostException("ACCEPTANCE_SIMULATED_GITHUB_UNREACHABLE")
            url.openConnection() as java.net.HttpURLConnection
        }
    }
    suspend fun prepare(isTermux:Boolean,action:String):ToolResult=withContext(Dispatchers.IO){
        try { prepareChecked(isTermux,action) } catch(e:Exception) { DevelopmentDiagnostics.failure(context,e) }
    }
    private suspend fun prepareChecked(isTermux:Boolean,action:String):ToolResult=withContext(Dispatchers.IO){
        require(action in setOf("status","download","install","open","settings")){"DEVELOPMENT_PREPARE_ACTION_INVALID"}
        if(!isTermux)client.compatibility().rejection()?.let{return@withContext DevelopmentDiagnostics.localizeError(context,it)}
        if(!isTermux){
            if(action=="open") {
                val result=client.initialize()
                if(result["ok"]?.jsonPrimitive?.booleanOrNull==false) return@withContext DevelopmentDiagnostics.asError(result)
            }
            return@withContext ToolResult(status(false))
        }
        if(action=="status")return@withContext ToolResult(status(true))
        check(BuildConfig.SIDELOAD){"D_TOOLCHAIN_UNAVAILABLE_IN_DISTRIBUTION"}
        val pkg=if(isTermux)"com.termux" else client.packageName
        if(action in setOf("open","settings")){
            val intent=if(action=="settings")Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$pkg"))else context.packageManager.getLaunchIntentForPackage(pkg)?:return@withContext DevelopmentDiagnostics.failure(context,"NOT_INSTALLED")
            capabilities.ensureForeground();withContext(Dispatchers.Main){capabilities.launchVisible(intent)};return@withContext ToolResult(buildJsonObject{put("state",if(action=="open")"INITIALIZATION_REQUESTED" else "SYSTEM_SETTINGS_REQUESTED");put("package",pkg);put("authorized_by_install",false)}.toString())
        }
        if(action=="install" && installed(isTermux))return@withContext ToolResult(status(isTermux))
        val apk=downloadTermux()
        if(action=="install")client.requestInstall(apk)
        ToolResult(buildJsonObject{put("state",if(action=="install")"INSTALL_REQUESTED" else "DOWNLOADED");put("package",pkg);put("apk_path",apk.path);put("sha256",DevelopmentDownloads.sha256(apk));put("bytes",apk.length());put("installed",installed(isTermux));put("execution_authorized",if(isTermux)termux.access.termuxAuthorized else client.enabled);put("next_step","系统确认/指纹验证后再次action=status核实；随后action=open初始化。安装不会自动启用D或Termux桥接。")}.toString())
    }
    companion object{const val PARAMS="""{"type":"object","properties":{"action":{"type":"string","enum":["status","download","install","open","settings"]}}}"""}
}
