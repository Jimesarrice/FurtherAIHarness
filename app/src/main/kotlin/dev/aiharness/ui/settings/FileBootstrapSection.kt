package dev.aiharness.ui.settings

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.aiharness.core.ui.components.ActionRow
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.device.AndroidHostTools
import dev.aiharness.device.CapabilityBroker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.stringResource
import dev.aiharness.BuildConfig
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.core.ui.components.ValueRow
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.CancellationException

@Composable
internal fun ToolApprovalSection(host: AndroidHostTools, choose: (SettingsChoice) -> Unit) {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner){val observer=LifecycleEventObserver{_,e->if(e==Lifecycle.Event.ON_RESUME)revision++};owner.lifecycle.addObserver(observer);onDispose{owner.lifecycle.removeObserver(observer)}}
    val mode = remember(revision) { host.approvalMode() }
    GroupedSection(stringResource(R.string.settings_p1_approval),
        "全部手动：每次工具确认；自动审批：读与L1自动、L2/L3确认；全部权限：应用内工具直接执行。系统权限、路径边界和云配额仍生效。") {
        row { NavRow(stringResource(R.string.settings_p1_approval), approvalModeLabel(mode)) { choose(SettingsChoice.APPROVAL_MODE) } }
        row { InfoRow("当前应用：${context.packageName}", "${BuildConfig.VERSION_NAME} · ${if (BuildConfig.DEBUG) "调试版" else "正式版"}；权限与工作目录属于此包") }
    }
}

@Composable
internal fun FileWorkspaceSettingsSection(broker: CapabilityBroker?, host: AndroidHostTools, onOpenTrash: () -> Unit) {
    val scope=rememberCoroutineScope();var revision by remember{mutableIntStateOf(0)};var diagnostic by remember{mutableStateOf("")}
    var busy by remember { mutableStateOf(false) }
    var confirmCleanup by remember{mutableStateOf(false)}
    var showIndex by remember{mutableStateOf(false)};var indexPath by remember{mutableStateOf(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).path)}
    val indexProgress by host.index.progress.collectAsState()
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    DisposableEffect(owner){val observer=LifecycleEventObserver{_,e->if(e==Lifecycle.Event.ON_RESUME)revision++};owner.lifecycle.addObserver(observer);onDispose{owner.lifecycle.removeObserver(observer)}}
    val granted = remember(revision, broker) { broker?.granted("files") == true }
    val sharedStorageNote = if (granted) "已授权。每次工具仍实时核对；Android/data、obb不进入归档" else "当前仅私有工作目录。整理Download等目录前需手动授权；拒绝后仍可导入/导出私有目录"
    val fileWorkspaceFooter = listOfNotNull(
        if (BuildConfig.SIDELOAD && broker != null) "共享存储授权：$sharedStorageNote" else null,
        "构建真实目录索引：选择目录后仅在本地解析；跳过不可读子目录并报告覆盖情况，最多10000个文件",
        "查看回收站：软删除仍占空间。支持逐项永久删除或一键清空；永久删除不可撤销",
        "回收站自动清理：开启后每日择机及启动时清理超过30天的回收/覆盖备份，不可恢复；默认关闭",
    ).joinToString("\n")
    GroupedSection("文件、索引与回收站", fileWorkspaceFooter) {
        if (BuildConfig.SIDELOAD && broker != null) {
        row { NavRow(title="共享存储授权",value=if(granted)"已授权" else "仅私有目录",onClick={scope.launch{broker.ask("files");revision++}}) }
        }
        row { InfoRow(title="索引进度",text=indexProgress) }
        row { NavRow(title="构建真实目录索引",onClick={if(!busy)showIndex=true}) }
        row { NavRow(title=stringResource(R.string.s7_trash_browse), tag="storage-trash", onClick=onOpenTrash) }
        row { GroupedSwitchRow(title="回收站自动清理",checked=dev.aiharness.device.TrashMaintenance.enabled(context),onCheckedChange={on->if(!on){dev.aiharness.device.TrashMaintenance.setEnabled(context,false);revision++}else confirmCleanup=true}) }
        if(diagnostic.isNotBlank())row { InfoRow(title="诊断结果",text=diagnostic) }
    }
    if (showIndex) SettingsTextEditor(
        title = "本地目录索引", initial = indexPath,
        hint = "只读扫描所选目录，不上传。Android/data、obb与隐藏目录不会进入索引。",
        confirmLabel = "开始索引", requireNonBlank = true, onDismiss = { showIndex = false },
    ) { path ->
        indexPath = path
        showIndex = false
        busy = true
        scope.launch {
            try {
                diagnostic = withContext(Dispatchers.IO) { host.index.build(host.fs, host.fs.resolve(path), dev.aiharness.device.LocalDocumentParser(context)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { diagnostic = "索引失败：${e.message}" }
            finally { busy = false }
        }
    }
    if(confirmCleanup)androidx.compose.material3.AlertDialog(onDismissRequest={confirmCleanup=false},title={androidx.compose.material3.Text("开启30天自动清理")},text={androidx.compose.material3.Text("超过30天的回收站文件和覆盖备份将在系统允许时自动永久删除，相关撤销token失效。现有隔离目录不属于回收站，不会自动清理。")},confirmButton={androidx.compose.material3.TextButton(onClick={dev.aiharness.device.TrashMaintenance.setEnabled(context,true);revision++;confirmCleanup=false}){androidx.compose.material3.Text("开启")}},dismissButton={androidx.compose.material3.TextButton(onClick={confirmCleanup=false}){androidx.compose.material3.Text("取消")}})
}

@Composable
internal fun DiagnosticsSettingsSection(host: AndroidHostTools) {
    val scope = rememberCoroutineScope()
    var diagnostic by remember { mutableStateOf("") }
    var confirmAcceptance by remember{mutableStateOf(false)};var busy by remember{mutableStateOf(false)}
    var showTimeline by remember{mutableStateOf(false)}
    var showStatistics by remember{mutableStateOf(false)}
    GroupedSection("诊断工具", "旧版本专用自检，仅在主动选择时运行；日常使用无需执行。") {
        row { ActionRow(title=if(busy)"新版本自检进行中…" else "运行1.6.0隔离回归",tag="regression-v160",onClick={if(!busy)scope.launch{busy=true;diagnostic=runCatching{withContext(Dispatchers.IO){host.v160Acceptance.run(host)}}.getOrElse{if(it is CancellationException)throw it;"1.6.0验收失败：${it.message}"};busy=false}}) }
        if(busy||diagnostic.contains("1.6.0"))row{InfoRow("1.6.0隔离回归","真实脚本解释器与子调用审批、跨卷复制撤销、选页路由、会话统计和本应用启动；仅自有临时文件，不联网，不授权Termux，不改线上配额。")}
        row { ActionRow(title="存储可达性诊断（只读）",onClick={scope.launch{diagnostic=withContext(Dispatchers.IO){host.storageDiagnostics.report()}}}) }
        if(diagnostic.contains("存储"))row{InfoRow("存储可达性诊断","使用本应用身份探测目录能否打开，不读取文件正文。")}
        row { ActionRow(title=if(busy)"归档自检进行中…" else "运行可撤销归档自检",tag="regression-archive",onClick={if(!busy)confirmAcceptance=true}) }
        if(busy||diagnostic.contains("归档"))row{InfoRow("可撤销归档自检","新建3个测试文件，按类型/月份归档，再重建实例并撤销、比对哈希；不移动现有文件。")}
        row { ActionRow(title="运行本地扫描PDF OCR自检",onClick={if(!busy){busy=true;scope.launch{try{diagnostic=withContext(Dispatchers.IO){host.fileAcceptance.pdfOcr()}}catch(e:CancellationException){throw e}catch(e:Exception){diagnostic="OCR自检失败：${e.message}"}finally{busy=false}}}}) }
        if(busy||diagnostic.contains("OCR"))row{InfoRow("PDF OCR自检","生成图片型PDF并本地识别；不上传，测试后删除临时文件。")}
        row { ActionRow(title="运行实用文件功能自检",onClick={if(!busy){busy=true;scope.launch{try{diagnostic=withContext(Dispatchers.IO){host.fileAcceptance.utilities(host)}}catch(e:CancellationException){throw e}catch(e:Exception){diagnostic="实用功能自检失败：${e.message}"}finally{busy=false}}}}) }
        if(busy||diagnostic.contains("实用"))row{InfoRow("实用文件功能自检","测试查重、文本diff、批量重命名与撤销、PDF提取与合并；仅新建本地测试文件。")}
        row { ActionRow(title="运行v0.4缺陷回归自检",onClick={if(!busy){busy=true;scope.launch{try{diagnostic=withContext(Dispatchers.IO){host.fileAcceptance.defects(host)}}catch(e:CancellationException){throw e}catch(e:Exception){diagnostic="缺陷自检失败：${e.message}"}finally{busy=false}}}}) }
        if(busy||diagnostic.contains("v0.4"))row{InfoRow("v0.4缺陷回归","仅新建测试文件：删除/回收/恢复、文档撤销审计、审批三档、敏感路由和真实目录索引。")}
        row { ActionRow(title="运行v0.6问题回归验收",onClick={if(!busy)scope.launch{busy=true;diagnostic=runCatching{withContext(Dispatchers.IO){host.v06Acceptance.run(host)}}.getOrElse{if(it is CancellationException)throw it;"v0.6验收失败：${it.message}"};busy=false}}) }
        if(busy||diagnostic.contains("v0.6"))row{InfoRow("v0.6问题回归","验证501页扫描PDF、现有12MB PDF选页、路由与配额提示和本包存储；仅清理内容完全匹配的旧v04/acceptance/utilities自检目录。")}
        row { ActionRow(title="运行v0.7问题回归验收",onClick={if(!busy)scope.launch{busy=true;diagnostic=runCatching{withContext(Dispatchers.IO){host.v07Acceptance.run(host)}}.getOrElse{if(it is CancellationException)throw it;"v0.7验收失败：${it.message}"};busy=false}}) }
        if(busy||diagnostic.contains("v0.7"))row{InfoRow("v0.7问题回归","验证PDF缺失提示、独立配额开启后的L3审批顺序和预期拦截；清理完全匹配的旧自检夹具，不联网、不改线上配额和已有会议。")}
        row { NavRow(title="会话统计演示（无网络）",onClick={showStatistics=true}) }
        if(showStatistics||diagnostic.contains("统计"))row{InfoRow("会话统计演示","实际统计组件与事件投影，使用固定数据；不调用模型，不改变会话或文件。")}
        row { NavRow(title="工具时序演示（无网络）",onClick={showTimeline=true}) }
        if(showTimeline||diagnostic.contains("时序"))row{InfoRow("工具时序演示","演示相邻工具合组、中间输出与完成后回放；不调用模型、不访问文件。")}
        row { ActionRow(title="本应用存储占用（只读）",onClick={if(!busy)scope.launch{diagnostic=withContext(Dispatchers.IO){host.appStorage.report()}}}) }
        if(diagnostic.contains("存储占用"))row{InfoRow("本应用存储占用","按聊天模型、语音模型、工作区、数据库和缓存统计，不读取私有文件正文。")}
        row { ActionRow(title="运行v0.5框架验收",onClick={if(!busy){busy=true;scope.launch{try{diagnostic=withContext(Dispatchers.IO){host.fileAcceptance.v05(host)}}catch(e:CancellationException){throw e}catch(e:Exception){diagnostic="v0.5验收失败：${e.message}"}finally{busy=false}}}}) }
        if(busy||diagnostic.contains("v0.5"))row{InfoRow("v0.5框架验收","核对会议工具、240份文档中文索引、3类敏感路由和专用测试备份永久清理；不改已有文件。")}
        if(diagnostic.isNotBlank())row { InfoRow(title="诊断结果",text=diagnostic) }
    }
    if(showStatistics)androidx.compose.ui.window.Dialog(onDismissRequest={showStatistics=false},properties=androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth=false)){
        androidx.compose.material3.Surface(Modifier.fillMaxSize()){
            Column(Modifier.fillMaxSize().padding(Tokens.spaceLg)){
                Row{androidx.compose.material3.Text("会话统计演示",modifier=Modifier.weight(1f));androidx.compose.material3.TextButton(onClick={showStatistics=false}){androidx.compose.material3.Text("关闭")}}
                dev.aiharness.feature.chat.SessionStatisticsPreview()
            }
        }
    }
    if(showTimeline)androidx.compose.ui.window.Dialog(onDismissRequest={showTimeline=false},properties=androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth=false)){
        androidx.compose.material3.Surface(Modifier.fillMaxSize()){
            Column(Modifier.fillMaxSize().padding(Tokens.spaceLg)){
                Row{androidx.compose.material3.Text("工具时序演示",modifier=Modifier.weight(1f));androidx.compose.material3.TextButton(onClick={showTimeline=false}){androidx.compose.material3.Text("关闭")}}
                Box(Modifier.weight(1f)){dev.aiharness.feature.chat.ToolTimelinePreview()}
            }
        }
    }
    if(confirmAcceptance)androidx.compose.material3.AlertDialog(onDismissRequest={confirmAcceptance=false},title={androidx.compose.material3.Text("归档自检")},text={androidx.compose.material3.Text("将在私有工作目录新建测试目录，创建、移动并恢复3个测试文件，保存审计与结果。不会操作你已有的文件。")},confirmButton={androidx.compose.material3.TextButton(onClick={confirmAcceptance=false;busy=true;scope.launch{try{diagnostic=withContext(Dispatchers.IO){host.fileAcceptance.run()}}catch(e:CancellationException){throw e}catch(e:Exception){diagnostic="自检失败：${e.message}"}finally{busy=false}}}){androidx.compose.material3.Text("运行")}},dismissButton={androidx.compose.material3.TextButton(onClick={confirmAcceptance=false}){androidx.compose.material3.Text("取消")}})
}
