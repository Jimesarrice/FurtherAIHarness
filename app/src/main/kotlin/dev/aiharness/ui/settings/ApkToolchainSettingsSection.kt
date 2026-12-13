package dev.aiharness.ui.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import dev.aiharness.BuildConfig
import dev.aiharness.core.ui.R
import dev.aiharness.device.DevelopmentDiagnostics
import dev.aiharness.core.ui.components.*
import dev.aiharness.device.s
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

@Composable fun ApkToolchainSettingsSection(tools:dev.aiharness.device.ApkDevelopmentTools){
    val client=tools.client;val compatibility=client.compatibility();val context=LocalContext.current;val scope=rememberCoroutineScope()
    val progress by client.progress.collectAsState()
    var enabled by remember{mutableStateOf(client.enabled)};var consent by remember{mutableStateOf(false)};var busy by remember{mutableStateOf(false)}
    var message by remember{mutableStateOf("")};var acceptanceName by remember{mutableStateOf("")};var migrationConsent by remember{mutableStateOf(false)}
    fun run(block:suspend()->String){if(!busy){busy=true;scope.launch{try{message=block()}catch(e:CancellationException){throw e}catch(e:Exception){message=DevelopmentDiagnostics.failure(context,e).content}finally{busy=false}}}}
    val status = client.statusJson()
    GroupedSection("D · APP内置 APK 工具链", "集成分支 · 工具链 ${client.installed()} 已随APP安装，无需单独下载或安装。\n编译/目标API36，生成APK最低API26。支持Java/XML与WebView，不自动解析任意Gradle/Compose/NDK依赖。内置构建子进程与Harness共享UID及权限；仅运行可信工程。\n准备内置运行时：首次使用从APP自身解包JDK和构建数据；不联网、不安装其他应用。\n检查工具链：实际运行javac、D8、aapt2、BusyBox和签名工具；安装APP并不代表自检成功。"+(if(BuildConfig.DEBUG)"\n构建示例并验收：在主APP内验证完整编译、失败测试、过期产物拒装和签名复用；不自动安装。" else "")+(if(acceptanceName.isNotBlank())"\n安装验收示例：打开系统安装确认，之后仍需实际运行验收。" else "")+"\n允许安装生成的APK：系统仅在你确认时安装。"+(if(client.legacyInstalled()!=null)"\n打开旧签名迁移助手：仅迁移旧密钥时使用。覆盖更新迁移助手后先打开一次，再返回本页；新工程无需此应用。\n迁移旧版开发签名：仅旧工程需要；从同签名旧工具链私有管道导入，保留原件且不覆盖不同密钥。旧工具链需先更新迁移助手；新工程无需独立应用。" else "")) {
        row { Column(Modifier.padding(16.dp)) {
            DiagnosticRow(stringResource(R.string.diag_toolchain), status.s("state"), status.s("state")=="READY")
            compatibility.reasons.forEach { reason ->
                Spacer(Modifier.height(8.dp))
                DiagnosticRow(reason, reason, false)
            }
            DiagnosticDetails(status.toString())
        } }
        row { GroupedSwitchRow(title="加载端侧APK开发工具",checked=enabled,onCheckedChange={if(it)consent=true else{client.enabled=false;enabled=false}},enabled=BuildConfig.SIDELOAD && compatibility.compatible && !busy) }
        if(progress.isNotBlank())row { Text(progress,style=MaterialTheme.typography.bodySmall) }
        row { ActionRow(title="准备内置运行时",onClick={if(!enabled)consent=true else run{val prepared=client.initialize();if(prepared["ok"]?.jsonPrimitive?.booleanOrNull==true)client.status() else prepared.toString()}}) }
        row { ActionRow(title=stringResource(R.string.diag_check_toolchain),onClick={if(!enabled)consent=true else run{client.request(buildJsonObject{put("op","status")}).toString()}}) }
        if (BuildConfig.DEBUG) row { ActionRow(title="构建示例并验收",onClick={if(!enabled)consent=true else run{val result=dev.aiharness.device.runApkDevelopmentAcceptance(context.applicationContext,tools);acceptanceName=result["name"]!!.jsonPrimitive.content;result.toString()}}) }
        if (BuildConfig.DEBUG && acceptanceName.isNotBlank()) row { ActionRow(title="安装验收示例",onClick={run{tools.definitions().first{it.name=="apk_install"}.executor.execute("{\"name\":\"$acceptanceName\"}").content}}) }
        row { NavRow(title="允许安装生成的APK",onClick={if(BuildConfig.SIDELOAD)context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:${context.packageName}")))}) }
        if(client.legacyInstalled()!=null){
        row { NavRow(title="打开旧签名迁移助手",onClick={val intent=context.packageManager.getLaunchIntentForPackage(client.legacyPackage);if(intent!=null)context.startActivity(intent)else message="未找到旧签名迁移助手"}) }
        row { ActionRow(title="迁移旧版开发签名",onClick={if(!enabled)consent=true else migrationConsent=true}) }
        }
    }
    if(consent)AlertDialog(onDismissRequest={consent=false},title={Text("加载内置D开发工具")},text={Text("此分支在主APP内运行编译器与生成的Java测试。子进程共享Harness的UID、私有目录和已授予权限，可能读取本APP数据或联网；请仅运行可信工程。首次解包会占用额外存储。启用只允许后续按L3审批构建/测试，不会自动安装生成APK。原分离版授权不自动沿用。")},confirmButton={TextButton(onClick={if(compatibility.compatible){client.enabled=true;enabled=true};consent=false}){Text("同意并加载")}},dismissButton={TextButton(onClick={consent=false}){Text("取消")}})
    if(migrationConsent)AlertDialog(onDismissRequest={migrationConsent=false},title={Text("迁移旧开发签名")},text={Text("将旧工具链的工程开发密钥复制到Harness私有目录。需同发布证书的迁移助手1.0.2-migration.1；原件保留，不导入生产签名，不在共享存储保存密钥。")},confirmButton={TextButton(onClick={migrationConsent=false;run{client.migrateLegacySigning().toString()}}){Text("迁移")}},dismissButton={TextButton(onClick={migrationConsent=false}){Text("取消")}})
    if(message.isNotBlank())AlertDialog(onDismissRequest={message=""},title={Text("内置工具链结果")},text={Column(Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){DevelopmentDiagnosticResult(message,stringResource(R.string.diag_toolchain))}},confirmButton={TextButton(onClick={message=""}){Text("关闭")}})
}
