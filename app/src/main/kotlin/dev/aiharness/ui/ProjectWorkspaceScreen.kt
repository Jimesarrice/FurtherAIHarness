package dev.aiharness.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.device.ApkProjectWorkspace
import dev.aiharness.device.CapabilityBroker
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class ProjectWorkspaceViewModel @Inject constructor(val workspace:ApkProjectWorkspace,private val capabilities:CapabilityBroker,private val acceptance:dev.aiharness.device.ProjectWorkspaceAcceptance):ViewModel(){
    data class State(val entries:List<ApkProjectWorkspace.ProjectEntry> = emptyList(),val trash:List<String> = emptyList(),val path:String="",val permitted:Boolean=false,val busy:Boolean=false,val message:String="")
    private val current=MutableStateFlow(State());val state=current.asStateFlow()
    fun refresh(){if(current.value.busy)return;execute{reload()}}
    private suspend fun reload(){val allowed=capabilities.granted("files");current.value=current.value.copy(path=workspace.configuredPath,permitted=allowed,entries=if(allowed)workspace.entries() else emptyList(),trash=if(allowed)workspace.trashed() else emptyList())}
    private fun execute(block:suspend()->Unit){if(current.value.busy)return;current.value=current.value.copy(busy=true,message="");viewModelScope.launch{try{block()}catch(e:kotlinx.coroutines.CancellationException){throw e}catch(e:Exception){current.value=current.value.copy(message=e.message?:"操作失败")}finally{current.value=current.value.copy(path=workspace.configuredPath,busy=false)}}}
    fun verify()=execute{val report=acceptance.run();reload();current.value=current.value.copy(message=report)}
    fun authorize()=execute{capabilities.ask("files");reload()}
    fun change(path:String)=execute{val message=workspace.changeRoot(path);reload();current.value=current.value.copy(message=message)}
    fun files(name:String)=execute{current.value=current.value.copy(message=workspace.files(name))}
    fun trash(name:String)=execute{workspace.trash(name);reload();current.value=current.value.copy(message="工程已移入当前工程目录的回收站，可恢复。工程开发签名仍由工具链保留。")}
}

@Composable
fun ProjectWorkspaceScreen(onOpenTrash: () -> Unit, viewModel:ProjectWorkspaceViewModel=hiltViewModel()){
    val state by viewModel.state.collectAsState();var change by remember{mutableStateOf(false)};var path by remember{mutableStateOf("")};var pending by remember{mutableStateOf<String?>(null)}
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME){viewModel.refresh()}
    LazyColumn(Modifier.fillMaxSize().padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
        item{Text("端侧应用工程",style=MaterialTheme.typography.titleLarge);Text("独立保存源码、测试、资源及构建产物；每个工程一个子目录。可用手机文件管理器编辑文件。")}
        item{Card{Column(Modifier.padding(12.dp)){
            Text("工程目录",style=MaterialTheme.typography.titleMedium);Text(state.path.ifBlank{viewModel.workspace.configuredPath})
            Text("默认：${viewModel.workspace.defaultPath}\n修改位置会复制校验当前工程，原目录保留；同名不同内容时拒绝覆盖。旧版私有工程在首次访问时自动导入。")
            Row{TextButton(enabled=!state.busy,onClick={path=viewModel.workspace.configuredPath;change=true}){Text("修改目录")};TextButton(enabled=!state.busy,onClick={viewModel.refresh()}){Text("刷新")}}
            if(!state.permitted){Text("需要文件访问权限以创建内部存储 Project 目录。授权后继续；可随时在系统设置撤销。");Button(enabled=!state.busy,onClick={viewModel.authorize()}){Text("授权文件访问")}}
        }}}
        if (dev.aiharness.BuildConfig.DEBUG) {
            item{TextButton(enabled=state.permitted&&!state.busy,onClick={viewModel.verify()}){Text("验证工程与会议回收")};Text("仅创建随机命名的测试工程和会议，验证回收/恢复后清理测试数据，不操作已有工程或对话。")}
        }
        if(state.busy)item{LinearProgressIndicator(Modifier.fillMaxWidth());Text("正在处理工程，请稍候")}
        if(state.message.isNotBlank())item{Text(state.message)}
        item{Row{Text("工程 · ${state.entries.size}",Modifier.weight(1f));TextButton(enabled=state.permitted&&!state.busy,onClick=onOpenTrash){Text("工程回收站 · ${state.trash.size}")}}}
        if(state.entries.isEmpty() && state.permitted && !state.busy)item{Text("暂无工程。向助手描述应用需求，助手会在此目录创建工程；也可将已有的本工具格式工程放入子目录后刷新。")}
        items(state.entries,key={it.name}){entry->Card{Column(Modifier.padding(12.dp)){Text(entry.name,style=MaterialTheme.typography.titleMedium);Text(entry.path);Text(if(entry.built)"已有构建产物，修改源文件后请重建" else "尚无构建产物");Row{TextButton(enabled=!state.busy,onClick={viewModel.files(entry.name)}){Text("查看文件")};TextButton(enabled=!state.busy,onClick={pending=entry.name}){Text("移入回收站")}}}}}
    }
    if(change)AlertDialog(onDismissRequest={change=false},title={Text("修改工程目录")},text={Column{Text("内部存储下的绝对目录，可填写新目录名。工程复制校验完成后才切换设置。切换期间请暂停外部编辑；原目录保留。");OutlinedTextField(value=path,onValueChange={path=it},label={Text("工程目录绝对路径")},singleLine=true);TextButton(onClick={path=viewModel.workspace.defaultPath}){Text("使用默认Project目录")}}},confirmButton={TextButton(enabled=path.isNotBlank()&&!state.busy,onClick={change=false;viewModel.change(path)}){Text("复制并切换")}},dismissButton={TextButton(onClick={change=false}){Text("取消")}})
    pending?.let{name->AlertDialog(onDismissRequest={pending=null},title={Text("工程移入回收站")},text={Text("将${name}的源码、测试和构建文件移入当前工程目录的回收站，之后可恢复。")},confirmButton={TextButton(onClick={pending=null;viewModel.trash(name)}){Text("移入回收站")}},dismissButton={TextButton(onClick={pending=null}){Text("取消")}})}
}
