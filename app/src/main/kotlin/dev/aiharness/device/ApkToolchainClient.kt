package dev.aiharness.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.BuildConfig
import dev.aiharness.toolchain.embedded.ApkPipeline
import dev.aiharness.toolchain.embedded.ProjectSigningStore
import dev.aiharness.toolchain.embedded.ToolRuntime
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.json.JSONObject

/** This branch invokes the bundled runtime directly. A companion is used only for optional old-key import. */
@Singleton
class ApkToolchainClient @Inject constructor(@ApplicationContext private val context:Context,private val capabilities:CapabilityBroker){
    // Separate consent: generated JVM code now shares the host UID and permission set.
    private val prefs=context.getSharedPreferences("apk-toolchain-integrated",0)
    var enabled:Boolean get()=prefs.getBoolean("enabled",false);set(v){check(prefs.edit().putBoolean("enabled",v).commit())}
    private val _progress=MutableStateFlow("");val progress=_progress.asStateFlow()
    val packageName get()=context.packageName
    val legacyPackage="com.jimes.aiharness.toolchain"
    fun installed()="1.0.1-integrated.1"
    fun compatibility()=ApkHostCompatibility.current(BuildConfig.SIDELOAD)
    @Suppress("DEPRECATION") private fun runtimeStamp():String {
        val info=context.packageManager.getPackageInfo(context.packageName,0)
        return "embedded:${installed()}:${info.lastUpdateTime}:${info.versionCode}:${Build.VERSION.SDK_INT}"
    }
    private fun runtimeFailure(stamp: String, values: Map<String, *>): JsonObject? {
        if (values["runtime_stamp"] != stamp) return null
        val saved = values["runtime_failure"] as? String ?: return null
        return runCatching { Json.parseToJsonElement(saved).jsonObject }.getOrNull()
    }
    fun runtimeFailure(): JsonObject? = runtimeFailure(runtimeStamp(), prefs.all)
    fun runtimeVerified() = compatibility().compatible && prefs.getString("verified_stamp", null) == runtimeStamp()
    internal fun hostRejection() = compatibility().rejection()?.let { DevelopmentDiagnostics.localizeError(context,it) }
    fun developmentRejection():dev.aiharness.agent.ToolResult?=hostRejection() ?: runtimeFailure()?.let { DevelopmentDiagnostics.asError(DevelopmentDiagnostics.decorate(context,it)) }
    internal fun recordRuntimeResult(result:JsonObject,isProbe:Boolean):JsonObject {
        val classified=ApkRuntimeCompatibility.classify(result)
        val failure=(classified ?: result.takeIf {
            it["ok"]?.jsonPrimitive?.booleanOrNull == false && (isProbe || it.s("stage")=="prepare")
        })?.let { DevelopmentDiagnostics.decorate(context,it) }
        if(failure!=null){check(prefs.edit().putString("runtime_stamp",runtimeStamp()).putString("runtime_failure",failure.toString()).remove("verified_stamp").commit());return failure}
        if(isProbe && result["ok"]?.jsonPrimitive?.booleanOrNull==true && result["runtime_verified"]?.jsonPrimitive?.booleanOrNull==true)
            check(prefs.edit().remove("runtime_stamp").remove("runtime_failure").putString("verified_stamp",runtimeStamp()).commit())
        return result
    }
    fun status(): String = statusJson().toString()

    internal fun statusJson(): JsonObject {
        val host = compatibility()
        val stamp = runtimeStamp()
        val values = prefs.all
        val active = values["enabled"] == true
        val failure = runtimeFailure(stamp, values)
        val verified = host.compatible && failure == null && values["verified_stamp"] == stamp
        val state = when {
            !host.compatible -> "APK_DEVELOPMENT_INCOMPATIBLE"
            failure != null -> failure.s("code", failure.s("error_code"))
            !active -> "DISABLED"
            verified -> "READY"
            else -> "BUNDLED_NOT_RUNTIME_VERIFIED"
        }
        val copy = DevelopmentDiagnostics.copy(context,state)
        val action = if (host.compatible) copy.action else host.reasons.joinToString(" ") { DevelopmentDiagnostics.copy(context,it).action }
        return buildJsonObject {
            put("message",copy.message);put("action",action)
            put("compatibility", host.json(verified, failure));put("deployment","embedded");put("enabled",active);put("installed_version",installed())
            put("companion_required",false);put("download_required",false);put("package",packageName);put("runtime_verified",verified)
            put("runtime_failure",failure ?: JsonNull);put("state",state);put("next_step",action)
            put("capabilities","bundled offline Java17/XML/WebView; JVM tests; aapt2/D8/apksigner; per-project development keys; system-confirmed install/run")
            put("limits","No arbitrary Gradle/Compose/NDK dependency resolution; JVM children share Harness UID and permissions; explicit D consent required")
            put("state_detail",_progress.value)
        }
    }
    suspend fun initialize(): JsonObject = withContext(Dispatchers.IO) {
        compatibility().requireCompatible()
        MUTEX.withLock {
            check(enabled) { "APK_TOOLCHAIN_DISABLED" }
            _progress.value = "正在准备APP内置运行时"
            try {
                ToolRuntime(context).prepareResult()?.let {
                    recordRuntimeResult(Json.parseToJsonElement(it.toString()).jsonObject, false)
                } ?: buildJsonObject { put("ok",true); put("runtime_verified",runtimeVerified()) }
            } finally {
                _progress.value = ""
            }
        }
    }
    suspend fun request(json:JsonObject):JsonObject=withContext(Dispatchers.IO){
        hostRejection()?.let{return@withContext Json.parseToJsonElement(it.content).jsonObject}
        runtimeFailure()?.takeIf{json.s("op")!="status"}?.let{return@withContext it}
        // Do not let coroutine cancellation start a second pipeline while native children are still running.
        MUTEX.withLock{withContext(NonCancellable) runtime@{
            if (!enabled) return@runtime DevelopmentDiagnostics.decorate(context,buildJsonObject {
                put("ok",false);put("runtime_verified",false);put("stage","prepare");put("code","APK_TOOLCHAIN_DISABLED")
            })
            _progress.value="内置工具链运行中";try{
            val isProbe = json.s("op")=="status"
            val raw = try {
                Json.parseToJsonElement(ApkPipeline(context).perform(JSONObject(json.toString())).toString()).jsonObject
            } catch (e: Exception) {
                val error = Json.parseToJsonElement(DevelopmentDiagnostics.failure(context,e).content).jsonObject
                if (isProbe) JsonObject(error + buildJsonObject {
                    put("stage","probe");put("code","APK_TOOLCHAIN_PROBE_FAILED");put("runtime_verified",false)
                }) else error
            }
            val result = recordRuntimeResult(raw,isProbe)
            if (result["ok"]?.jsonPrimitive?.booleanOrNull == false) DevelopmentDiagnostics.decorate(context,result) else result
        }finally{_progress.value=""}}}
    }
    suspend fun build(project:String,zip:File,op:String):JsonObject=request(buildJsonObject{put("op",op);put("project",project);put("source_zip",zip.canonicalPath)})
    suspend fun requestInstall(file:File){check(BuildConfig.SIDELOAD);capabilities.ensureForeground();withContext(Dispatchers.Main){val uri=FileProvider.getUriForFile(context,context.packageName+".files",file);capabilities.launchVisible(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))}}
    internal fun artifactFile(uri:String):File {
        val parsed=Uri.parse(uri);val parts=parsed.pathSegments
        require(parsed.scheme=="embedded" && parsed.authority==context.packageName && parts.size==2 && Regex("[a-f0-9-]{36}").matches(parts[0]) && parts[1]=="app-signed.apk"){"EMBEDDED_ARTIFACT_URI_INVALID"}
        val root=File(context.filesDir,"embedded-toolchain/jobs").canonicalFile
        return File(root,"${parts[0]}/out/app-signed.apk").canonicalFile.also{require(it.path.startsWith(root.path+File.separator) && it.isFile && it.length()<=128L*1024*1024){"EMBEDDED_ARTIFACT_INVALID"}}
    }
    suspend fun retrieve(uri:String,target:File)=withContext(Dispatchers.IO){val source=artifactFile(uri);target.parentFile!!.mkdirs();source.inputStream().use{input->target.outputStream().use{input.copyTo(it)}}}
    fun hasSigningKey(project:String)=ProjectSigningStore(context).has(project)
    @Suppress("DEPRECATION") fun legacyInstalled()=runCatching{context.packageManager.getPackageInfo(legacyPackage,0).versionName}.getOrNull()
    @Suppress("DEPRECATION") suspend fun migrateLegacySigning():JsonObject=withContext(Dispatchers.IO){
        compatibility().requireCompatible();check(enabled){"APK_TOOLCHAIN_DISABLED"}
        val flags=if(Build.VERSION.SDK_INT>=28)PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        fun cert(name:String):ByteArray{val info=context.packageManager.getPackageInfo(name,flags);val signatures=if(Build.VERSION.SDK_INT>=28)info.signingInfo?.apkContentsSigners else info.signatures;require(signatures?.size==1);return signatures!![0].toByteArray()}
        require(cert(legacyPackage).contentEquals(cert(context.packageName))){"LEGACY_TOOLCHAIN_SIGNER_MISMATCH"}
        MUTEX.withLock {
            val runtime=ToolRuntime(context)
            runtime.prepareResult()?.let {
                return@withLock recordRuntimeResult(Json.parseToJsonElement(it.toString()).jsonObject, false)
            }
            val result=context.contentResolver.acquireContentProviderClient(Uri.parse("content://$legacyPackage.artifacts"))?.use{provider->runCatching{provider.call("export_signing_keys",null,null)}.getOrElse{error("旧工具链不支持签名迁移，请先覆盖更新同签名迁移助手1.0.2-migration.1；新工程无需此助手，不要卸载或清数据。")}} ?: error("旧签名迁移通道暂不可用。请先打开已覆盖更新的迁移助手一次，再返回本页重试；若系统限制后台关联启动，请在系统设置允许。本提示仅涉及旧密钥迁移，新工程无需助手。")
            require(result.getInt("protocol")==1)
            val descriptor=result.getParcelable<ParcelFileDescriptor>("keys") ?: error("SIGNING_EXPORT_PIPE_MISSING")
            val count=ParcelFileDescriptor.AutoCloseInputStream(descriptor).use{input->ProjectSigningStore(context).importArchive(input){key,password->
                val checked=runtime.java("sun.security.tools.keytool.Main",listOf("-list","-storetype","PKCS12","-keystore",key.path,"-storepass:file",password.path),timeout=30)
                check(checked.exit==0){"MIGRATION_KEY_VALIDATION_FAILED"}
            }}
            buildJsonObject{put("ok",true);put("imported_projects",count);put("source_preserved",true);put("private_pipe",true)}
        }
    }
    fun sha256(file:File):String {val digest=MessageDigest.getInstance("SHA-256");file.inputStream().use{input->val b=ByteArray(65536);while(true){val n=input.read(b);if(n<0)break;digest.update(b,0,n)}};return digest.digest().joinToString(""){"%02x".format(it)}}
    companion object {private val MUTEX=Mutex()}
}
