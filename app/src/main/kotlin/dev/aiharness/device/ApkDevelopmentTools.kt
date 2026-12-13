package dev.aiharness.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.*
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

@Singleton
class ApkDevelopmentTools @Inject constructor(@ApplicationContext private val context:Context,val client:ApkToolchainClient,private val capabilities:CapabilityBroker,val workspace:ApkProjectWorkspace=ApkProjectWorkspace(context,capabilities)){
    val projects get()=workspace.root()
    private fun project(name:String):File=workspace.project(name)
    private fun relative(root:File,path:String):File{require(path.isNotBlank() && path.length<=512 && !path.startsWith('/') && !File(path).isAbsolute && path.split('/').none{it==".."} && !path.contains('\\')){"PROJECT_PATH_INVALID"};val file=File(root,path).canonicalFile;require(file.path.startsWith(root.canonicalPath+File.separator) && !path.split('/').contains(".git")){"PROJECT_PATH_INVALID"};return file}
    fun definitions():List<ToolDefinition> = listOf(
        tool("apk_workspace_status","只读查看独立工程工作区路径、存储授权及工程列表。默认内部存储Project/工程名，用户在工作区→工程手动改目录；无权限时先请用户授权。",true){_->ToolResult(workspace.status())},
        tool("apk_toolchain_status","只读检查APP内置D工具链加载和实际自检状态，无需安装独立工具链。用户必须在设置→开发与手机控制手动开启。",true){_->ToolResult(client.status())},
        tool("apk_toolchain_check","实际运行javac/D8/aapt2/apksigner等离线环境自检；L3原生执行。写源码前必须自检成功，安装或初始化请求不代表运行时兼容。返回运行时不兼容则立即结束，不新建探针或反复重启。",false){_->val result=client.request(buildJsonObject{put("op","status")});if(result["ok"]?.jsonPrimitive?.booleanOrNull==true) ToolResult(result.toString()) else DevelopmentDiagnostics.asError(result)},
        tool("apk_project_create","创建离线Java/XML或WebView APK工程模板；name小写标识、package包名、title应用名、template=java或webview。自带可运行逻辑测试。后续用apk_project_file读写文件。",false){a->create(a)},
        tool("apk_project_file","读写D工程文件。op=list/read/write，name工程名、path相对路径、content文本。每文件≤512KiB。写入覆盖需审批。禁止路径越界；输出分页offset/limit。",false){a->file(a)},
        tool("apk_test","在主APP UID的独立JVM子进程运行工程tests/*.java指定test_main的逻辑测试，同时编译Android资源和源码；L3运行生成代码。无测试明确返回未测试，不代表Android UI通过。",false){a->build(a,true)},
        tool("apk_build","端侧离线编译Java17/XML、运行已有逻辑测试、D8、对齐打包、创建/复用工程开发签名并验证APK签名。返回真实阶段日志、哈希和产物路径。只支持本工具格式，不自动解析Gradle/Compose依赖。",false){a->build(a,false)},
        tool("apk_install","为已成功构建且哈希未变的工程APK打开系统安装界面；用户需确认。返回仅表示已请求，必须用apk_app_status确认安装。",false){a->install(a)},
        tool("apk_app_status","只读查询工程包是否安装、版本和启动入口；构建、安装请求、实际安装是不同状态。",true){a->appStatus(a)},
        tool("apk_run","启动工程已安装应用；会离开Harness到生成应用，后续工具自动恢复前台。成功表示启动请求送达，不代表UI验收通过。",false){a->run(a)}
    )
    private fun tool(name:String,desc:String,read:Boolean,action:suspend(JsonObject)->ToolResult)=ToolDefinition(ToolSchema(name,desc,PARAMS),read,false,ToolExecutor{raw->withContext(Dispatchers.IO){
        val rejection = if(name=="apk_toolchain_check" || name=="apk_toolchain_status") client.hostRejection() else client.developmentRejection()
        rejection?.let { return@withContext it }
        try {
            val result=workspace.mutex.withLock{if(!read && name!="apk_toolchain_check")check(client.enabled){"APK_TOOLCHAIN_DISABLED"};action(Json.parseToJsonElement(raw).jsonObject)}
            if(result.isError) DevelopmentDiagnostics.localizeError(context,result) else result
        } catch(e:Exception) { DevelopmentDiagnostics.failure(context,e) }
    }},approvalLevel={raw->if(read)0 else if(name=="apk_project_file" && Json.parseToJsonElement(raw).jsonObject.s("op") in setOf("list","read"))0 else if(name in setOf("apk_build","apk_test","apk_install","apk_run","apk_toolchain_check"))3 else 2},approvalSummary={raw->"端侧APK开发：$name\n$raw\n构建/测试运行生成代码；签名仅使用工程专用开发密钥。系统安装仍需用户确认。"},preflight={if(name=="apk_toolchain_check" || name=="apk_toolchain_status") client.hostRejection() else client.developmentRejection()})
    private fun create(a:JsonObject):ToolResult{
        val name=a.s("name");val root=project(name);require(!root.exists()){"PROJECT_EXISTS"};val pkg=a.s("package");require(Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+").matches(pkg) && !pkg.startsWith("com.jimes.aiharness") && !pkg.startsWith("com.ruijiewl.furtherharness")){"PACKAGE_INVALID_OR_RESERVED"}
        val title=a.s("title",name);require(title.length<=80);val web=a.s("template")=="webview";check(root.mkdirs())
        fun saveSource(path:String,text:String){val f=File(root,path);f.parentFile!!.mkdirs();f.writeText(text)}
        val escaped=title.replace("&","&amp;").replace("<","&lt;").replace("\"","&quot;").replace("'","&apos;")
        saveSource("project.json",buildJsonObject{put("package",pkg);put("test_main","$pkg.LogicTest");put("template",if(web)"webview" else "java")}.toString())
        saveSource("AndroidManifest.xml","""<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg" android:versionCode="1" android:versionName="1.0"><uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/><application android:label="$escaped" android:theme="@android:style/Theme.Material.Light.NoActionBar" android:allowBackup="false"><activity android:name=".MainActivity" android:exported="true"><intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity></application></manifest>""")
        val body=if(web)"""android.webkit.WebView view=new android.webkit.WebView(this);view.getSettings().setJavaScriptEnabled(true);view.getSettings().setAllowFileAccess(false);view.getSettings().setAllowContentAccess(false);view.loadUrl("file:///android_asset/index.html");setContentView(view);""" else """android.widget.TextView view=new android.widget.TextView(this);view.setText(getString(R.string.welcome));view.setTextSize(24);view.setGravity(android.view.Gravity.CENTER);setContentView(view);"""
        val extra=if(web)"""private String readAsset(String name){try(java.io.InputStream input=getAssets().open(name)){java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream();byte[] buffer=new byte[4096];int n;while((n=input.read(buffer))!=-1)output.write(buffer,0,n);return output.toString("UTF-8");}catch(Exception e){throw new RuntimeException(e);}}""" else ""
        saveSource("src/${pkg.replace('.','/')}/MainActivity.java","""package $pkg; public class MainActivity extends android.app.Activity { @Override public void onCreate(android.os.Bundle saved){super.onCreate(saved);$body} $extra }""")
        saveSource("src/${pkg.replace('.','/')}/AppLogic.java","""package $pkg; public final class AppLogic { public static String greeting(){return "Hello from Harness";} }""")
        saveSource("tests/${pkg.replace('.','/')}/LogicTest.java","""package $pkg; public final class LogicTest { public static void main(String[] args){if(!AppLogic.greeting().equals("Hello from Harness"))throw new AssertionError("Greeting failed");System.out.println("PASS greeting");} }""")
        saveSource("res/values/strings.xml","""<resources><string name="welcome">$escaped</string></resources>""")
        if(web)saveSource("assets/index.html","""<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><style>body{font-family:sans-serif;padding:32px;background:#f4f6fa;color:#182638}button{padding:16px;border:0;border-radius:12px;background:#245dcc;color:white}</style></head><body><h1>$escaped</h1><p>由 Harness 在手机上构建</p><button onclick="this.textContent='运行成功'">测试交互</button></body></html>""")
        return ToolResult("已创建工程 $name\n${root.path}\n接下来修改源码和测试→apk_test→apk_build→apk_install→apk_app_status→apk_run。每步依据真实结果，不能把安装请求当安装成功。")
    }
    private fun file(a:JsonObject):ToolResult{
        val root=project(a.s("name"));require(root.isDirectory);val op=a.s("op","list")
        if(op=="list")return ToolResult(root.walkTopDown().filter{it.isFile && !it.relativeTo(root).path.startsWith("build/")}.take(4096).joinToString("\n"){it.relativeTo(root).invariantSeparatorsPath+" (${it.length()} B)"})
        val target=relative(root,a.s("path"));require(!a.s("path").startsWith("build/")){"BUILD_OUTPUT_READ_ONLY"}
        return when(op){"read"->{require(target.isFile && target.length()<=512*1024);val text=target.readText();val offset=a.i("offset").coerceIn(0,text.length);ToolResult(text.substring(offset,(offset+a.i("limit",16000).coerceIn(1,32000)).coerceAtMost(text.length)))};"write"->{val text=a.s("content");require(text.toByteArray().size<=512*1024);target.parentFile!!.mkdirs();target.writeText(text);ToolResult("已保存 ${a.s("path")} (${target.length()} B)")};else->error("PROJECT_OP_INVALID")}
    }
    private fun sourceHash(root:File):String{val digest=java.security.MessageDigest.getInstance("SHA-256");root.walkTopDown().filter{it.isFile && !it.relativeTo(root).invariantSeparatorsPath.startsWith("build/")}.sortedBy{it.relativeTo(root).invariantSeparatorsPath}.forEach{f->digest.update(f.relativeTo(root).invariantSeparatorsPath.toByteArray());digest.update(0.toByte());digest.update(client.sha256(f).toByteArray())};return digest.digest().joinToString(""){"%02x".format(it)}}
    private suspend fun build(a:JsonObject,test:Boolean):ToolResult{
        val name=a.s("name");val root=project(name);require(root.isDirectory)
        if(!client.hasSigningKey(name)){
            val pkg=Json.parseToJsonElement(File(root,"project.json").readText()).jsonObject.s("package")
            val installed=runCatching{context.packageManager.getPackageInfo(pkg,0)}.isSuccess
            if(File(root,"build/app-signed.apk").isFile || File(root,"build/result.json").isFile || installed){
                val message="工程 $name 已有构建或安装记录，但内置版尚未取得原开发签名。请在D设置迁移旧版开发签名；不要卸载旧工具链或清数据。本次未生成新密钥、未覆盖旧APK。"
                return ToolResult(buildJsonObject{put("ok",false);put("error_code","APK_PROJECT_SIGNING_MIGRATION_REQUIRED");put("retryable",false);put("stop_development",true);put("message",message)}.toString(),true,terminalMessage=message)
            }
        }
        val snapshotHash=sourceHash(root);val zip=File(context.cacheDir,"outgoing/project-${UUID.randomUUID()}.zip").apply{parentFile!!.mkdirs()}
        try{
            var total=0L;ZipOutputStream(zip.outputStream()).use{out->root.walkTopDown().filter{it.isFile && !it.relativeTo(root).invariantSeparatorsPath.startsWith("build/")}.take(4097).forEachIndexed{i,f->require(i<4096){"PROJECT_SIZE_LIMIT"};total+=f.length();require(total<=64L*1024*1024){"PROJECT_SIZE_LIMIT"};require(f.canonicalPath.startsWith(root.canonicalPath+File.separator)){"PROJECT_PATH_INVALID"};out.putNextEntry(ZipEntry(f.relativeTo(root).invariantSeparatorsPath));f.inputStream().use{it.copyTo(out)};out.closeEntry()}}
            val result=client.build(name,zip,if(test)"test" else "build")
            client.developmentRejection()?.let{return it}
            val uri=result.s("artifact_uri");if(result["ok"]?.jsonPrimitive?.booleanOrNull==true && uri.isNotBlank()){
                val target=File(root,"build/app-signed.apk");val temp=File(root,"build/app-signed.tmp");client.retrieve(uri,temp);require(client.sha256(temp)==result.s("sha256")){"ARTIFACT_HASH_MISMATCH"};java.nio.file.Files.move(temp.toPath(),target.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                val local=JsonObject(result+mapOf("apk_path" to JsonPrimitive(target.path),"source_sha256" to JsonPrimitive(snapshotHash)));File(root,"build/result.json").writeText(local.toString());return ToolResult(local.toString())
            }
            return ToolResult(result.toString(),result["ok"]?.jsonPrimitive?.booleanOrNull!=true)
        }finally{zip.delete()}
    }
    private fun config(a:JsonObject)=Json.parseToJsonElement(File(project(a.s("name")),"project.json").readText()).jsonObject
    private suspend fun install(a:JsonObject):ToolResult{val root=project(a.s("name"));val result=Json.parseToJsonElement(File(root,"build/result.json").readText()).jsonObject;require(sourceHash(root)==result.s("source_sha256")){"SOURCE_CHANGED_REBUILD_REQUIRED"};val apk=File(root,"build/app-signed.apk");require(client.sha256(apk)==result.s("sha256")){"APK_CHANGED_REBUILD_REQUIRED"};val outgoing=File(context.cacheDir,"outgoing/${a.s("name")}-${UUID.randomUUID()}.apk");outgoing.parentFile!!.mkdirs();apk.copyTo(outgoing);client.requestInstall(outgoing);return ToolResult("INSTALL_REQUESTED：已打开系统安装界面，请用户确认。随后调用apk_app_status查询；尚不能报告安装成功。")}
    @Suppress("DEPRECATION") private fun appStatus(a:JsonObject):ToolResult{val pkg=config(a).s("package");val info=runCatching{context.packageManager.getPackageInfo(pkg,0)}.getOrNull();return ToolResult(buildJsonObject{put("package",pkg);put("installed",info!=null);info?.let{put("version",it.versionName);put("version_code",it.longVersionCodeCompat())};put("launchable",context.packageManager.getLaunchIntentForPackage(pkg)!=null)}.toString())}
    private suspend fun run(a:JsonObject):ToolResult{val pkg=config(a).s("package");val intent=context.packageManager.getLaunchIntentForPackage(pkg)?:error("GENERATED_APP_NOT_INSTALLED_OR_NOT_LAUNCHABLE");capabilities.ensureForeground();withContext(Dispatchers.Main){capabilities.launchVisible(intent)};return ToolResult("LAUNCH_REQUESTED：$pkg；请根据实际界面反馈验收，JVM测试不替代Android运行测试。")}
    private fun android.content.pm.PackageInfo.longVersionCodeCompat():Long=if(android.os.Build.VERSION.SDK_INT>=28)longVersionCode else @Suppress("DEPRECATION") versionCode.toLong()
    companion object{const val PARAMS="""{"type":"object","properties":{"name":{"type":"string"},"package":{"type":"string"},"title":{"type":"string"},"template":{"type":"string","enum":["java","webview"]},"op":{"type":"string","enum":["list","read","write"]},"path":{"type":"string"},"content":{"type":"string"},"offset":{"type":"integer"},"limit":{"type":"integer"}}}"""}
}
