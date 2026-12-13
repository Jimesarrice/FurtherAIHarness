package dev.aiharness.ui.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.aiharness.BuildConfig
import dev.aiharness.core.ui.R
import dev.aiharness.device.DevelopmentDiagnostics
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.ui.icons.AppIcons
import kotlinx.coroutines.CancellationException
import dev.aiharness.core.ui.components.ActionRow
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.device.AndroidHostTools
import dev.aiharness.device.TermuxBridge
import dev.aiharness.navigation.Destination
import dev.aiharness.navigation.settingsRouteAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DevelopmentSettingsSection(host: AndroidHostTools, onNavigate: (String) -> Unit) {
    val context=LocalContext.current;val scope=rememberCoroutineScope()
    var revision by remember{mutableIntStateOf(0)};var round by remember{mutableIntStateOf(0)};var accepted by remember{mutableStateOf(false)}
    var details by remember{mutableStateOf("")};var diagnostic by remember{mutableStateOf(false)};var showGuide by remember{mutableStateOf(false)}
    val owner=LocalLifecycleOwner.current
    DisposableEffect(owner){val observer=LifecycleEventObserver{_,e->if(e==Lifecycle.Event.ON_RESUME)revision++};owner.lifecycle.addObserver(observer);onDispose{owner.lifecycle.removeObserver(observer)}}
    val scriptsEnabled=remember(revision){host.development.scriptsEnabled};val authorized=remember(revision){host.development.termuxAuthorized}
    val downloadProgress by host.developmentInstaller.progress.collectAsState()
    var preparing by remember{mutableStateOf(false)}
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){revision++}
    if (settingsRouteAvailable(Destination.LAB)) {
        GroupedSection {
            row { NavRow(stringResource(Destination.LAB.labelRes)) { onNavigate(Destination.LAB.route) } }
        }
    }
    if (BuildConfig.SIDELOAD) ApkToolchainSettingsSection(host.apkDevelopment)
    val skillFooter=listOfNotNull("开发流程：环境拉取 → 编写 → 测试 → 构建签名 → 系统安装 → 运行反馈；标准模式自动注入，极客模式可选。",if(BuildConfig.DEBUG)"验证内置Skill和Termux下载：D仅检查已内置状态，不联网。Termux实际下载及校验，含模拟GitHub不可达的备用源下载；不安装、不启用权限。" else null,if(BuildConfig.SIDELOAD)"内置工具链状态：编译器已随主APP安装。只读显示加载与自检状态，无需下载或安装独立APK。" else null,"Termux下载：${downloadProgress.ifBlank{"GitHub优先，失败自动切换发布者备用站，固定SHA-256；运行授权单独管理。"}}").joinToString("\n")
    GroupedSection(header="内置Skill · 端侧APK开发",footer=skillFooter){
        row { NavRow(title="查看完整开发流程",onClick={details=host.developmentInstaller.guide()}) }
        if (BuildConfig.DEBUG) row { ActionRow(title="验证内置Skill和Termux下载",onClick={if(!preparing){preparing=true;scope.launch{details=runCatching{dev.aiharness.device.runDevelopmentDownloadAcceptance(context.applicationContext,host.developmentInstaller,host.development)}.getOrElse{if(it is CancellationException)throw it;it.stackTraceToString()};preparing=false}}}) }
        if (BuildConfig.SIDELOAD) row { NavRow(title="查看内置工具链状态",onClick={diagnostic=true;details=host.apkDevelopment.client.status()}) }
        row { ActionRow(title="下载并验证Termux（不安装）",onClick={if(!preparing){preparing=true;scope.launch{diagnostic=true;details=runCatching{host.developmentInstaller.prepare(true,"download").content}.getOrElse{if(it is CancellationException)throw it;DevelopmentDiagnostics.failure(context,it as Exception).content};preparing=false}}}) }
    }
    GroupedSection(header="进程内脚本 · JavaScript", footer="Rhino解释器；脚本声明可调用工具，每个子调用沿用本次会话审批。无需Termux。\n已注册脚本：点击查看manifest、源代码与哈希。\n编写可调用脚本：manifest定义name / description / parameters / allowed_tools / source。入口function main(args)，tools.call返回{content,isError}。"){
        row { GroupedSwitchRow(title="允许脚本工具",checked=scriptsEnabled,onCheckedChange={host.development.scriptsEnabled=it;revision++}) }
        row { NavRow(title="已注册脚本",value="${host.scripts.list().size} 个",onClick={scope.launch{details=withContext(Dispatchers.IO){host.scripts.list().joinToString("\n\n"){"${it.name}\n${it.description}\nSHA-256=${it.hash}\n允许工具=${it.allowed.joinToString()}\n${it.source}"}.ifBlank{"尚未注册脚本。可在对话中要求模型使用script_register创建，然后在下一轮调用。"}}}}) }
        row { NavRow(title="编写可调用脚本",onClick={showGuide=true}) }
    }
    GroupedSection(header="Termux · 开发与手机控制", footer=(if(authorized) "已手动授权；termux_run / cancel按L3处理。关闭后阻止新命令，已运行命令需在Termux中停止。" else "默认关闭。必须在这里完成两次确认，模型无法开启。")+"\n自动下载并安装Termux：GitHub优先，失败自动用备用站；两源固定SHA-256。系统确认安装，已有版本不混装。\n系统命令权限：仅在你点击时申请RUN_COMMAND；若系统未弹窗，请到Harness应用信息的其他权限手动开启。\n应用权限设置：系统权限与Harness授权分别管理。\n环境准备与能力边界：allow-external-apps、开发工具链、共享目录与无线ADB的设置方法。" + (if (BuildConfig.DEBUG) "\n检查桥接状态：检查安装、手动授权和系统权限；不运行任何命令。" else "")){
        row { GroupedSwitchRow(title="授权Termux桥接",checked=authorized,onCheckedChange={if(it){round=1;accepted=false}else{host.development.revokeTermux();revision++}}) }
        row { ActionRow(title=if(host.termux.installed())"Termux已安装 · 打开初始化" else "自动下载并安装Termux",tag="termux-install",onClick={if(!preparing){preparing=true;scope.launch{diagnostic=true;details=runCatching{host.developmentInstaller.prepare(true,if(host.termux.installed())"open" else "install").content}.getOrElse{if(it is CancellationException)throw it;DevelopmentDiagnostics.failure(context,it as Exception).content};preparing=false}}}) }
        row { NavRow(title="系统命令权限",value=if(host.termux.permissionGranted())"已授权" else "未授权",onClick={if(authorized)permission.launch(TermuxBridge.PERMISSION)else{round=1;accepted=false}}) }
        row { NavRow(title="打开应用权限设置",onClick={context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:${context.packageName}")))}) }
        row { NavRow(title="环境准备与能力边界",onClick={showGuide=true}) }
        if (BuildConfig.DEBUG) row { ActionRow(title=stringResource(R.string.diag_termux_check_title),onClick={diagnostic=true;details=host.termux.diagnostics()}) }
    }
    if(round>0)AlertDialog(onDismissRequest={round=0;accepted=false},title={Text(if(round==1)"Termux授权 · 确认1/2" else "Termux授权 · 确认2/2")},text={Column(Modifier.heightIn(max=440.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(Tokens.spaceMd)){
        Text(if(round==1)"此桥接允许模型在Termux环境执行任意命令，包括联网、读写文件、安装开发依赖、编译产物，以及使用已配对ADB操控手机。命令输出会返回当前模型。系统权限与Termux配置仍需你手动授予。" else "风险与免责说明：AI可能误解指令并执行错误命令，造成数据删除或泄露、费用支出、应用或系统异常。任意命令的副作用可能无法撤销，Harness回收站不覆盖这些操作。本功能按现状提供，不承诺执行正确性或数据恢复；在适用法律允许范围内，开发者不对用户授权执行导致的损失承担责任，法定权利不受影响。\n\n端侧模型不适合用于手机控制：推理与指令遵循能力有限，请勿授权其进行重要数据、账号、支付或系统设置操作。启用后，当前审批模式仍适用；全部权限模式会跳过每次L3应用内确认。")
        if(round==2)Row(verticalAlignment=Alignment.Top){
            Box(Modifier.size(24.dp).clickable{accepted=!accepted},contentAlignment=Alignment.Center){
                if(accepted)Icon(AppIcons.Check,contentDescription=null,tint=MaterialTheme.colorScheme.primary,modifier=Modifier.size(16.dp))
                else Text("✓",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.outline,modifier=Modifier.alpha(0.5f))
            }
            Text("我已阅读并理解上述风险、免责条款和端侧模型提醒",Modifier.padding(start=8.dp,top=2.dp))
        }
    }},confirmButton={TextButton(enabled=round==1||accepted,onClick={if(round==1){round=2;accepted=false}else{host.development.authorizeTermux();revision++;round=0;accepted=false}}){Text(if(round==1)"继续阅读免责条款" else "同意并授权")}},dismissButton={TextButton(onClick={round=0;accepted=false}){Text("取消")}})
    if(details.isNotBlank())AlertDialog(onDismissRequest={details="";diagnostic=false},title={Text("开发工具详情")},text={Column(Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
        if(diagnostic) DevelopmentDiagnosticResult(details,stringResource(R.string.diag_check_toolchain))
        else Text(details,style=MaterialTheme.typography.bodySmall)
    }},confirmButton={TextButton(onClick={details="";diagnostic=false}){Text("关闭")}})
    if(showGuide)AlertDialog(onDismissRequest={showGuide=false},title={Text("开发接入指南")},text={Text("进程内脚本：\n定义function main(args){ return tools.call('file_list',{path:args.path}); }，并将file_list写入allowed_tools。用script_register保存，后续模型请求即可调用script_开头的名称。最多50个脚本、32KiB源、20个子调用，解释执行2秒（桥接等待除外）。禁用Java反射和隐式文件/网络访问。\n\nTermux：\n1. 安装并初始化官方Termux。\n2. 手动编辑 ~/.termux/termux.properties，设置 allow-external-apps=true，然后执行termux-reload-settings。\n3. 在本页完成两次确认，并授予Harness运行Termux命令的系统权限。\n4. 在Termux中按需要安装 git、python、nodejs、openjdk-21、aapt2、android-tools、coreutils 等包；具体包可用性取决于Termux源。D8、签名与Gradle依赖需按项目配置，未内置完整Android SDK。\n5. 共享目录需termux-setup-storage。跨应用私有目录不互通，请用双方授权的共享工程目录。\n6. 手机控制需要自行在开发者选项启用无线调试，并在Termux adb pair/connect；不会自动得到shell/root权限。\n\ntermux_run传executable绝对路径和arguments数组；返回run_id后用termux_status取退出码、stdout和stderr。超时依赖coreutils timeout；取消后以原运行结果为准。长时间无回调应在Termux检查，不能视为命令已停止。",Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState()),style=MaterialTheme.typography.bodySmall)},confirmButton={TextButton(onClick={showGuide=false}){Text("知道了")}})
}
