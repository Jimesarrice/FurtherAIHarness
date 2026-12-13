package dev.aiharness.ui.settings

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.R
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.device.MediaServiceStore
import dev.aiharness.device.MediaGenerationTools
import dev.aiharness.agent.media.MediaProtocol
import dev.aiharness.agent.media.MediaTemplate
import dev.aiharness.agent.media.MediaModel
import dev.aiharness.agent.media.MediaModelCatalog
import dev.aiharness.agent.media.MediaProviderProfiles
import dev.aiharness.device.MediaModelDiscovery
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppProgressBar
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.theme.Tokens
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

@HiltViewModel
class MediaSettingsViewModel @Inject constructor(
    val store:MediaServiceStore,
    private val tools:MediaGenerationTools,
    private val discovery:MediaModelDiscovery,
    private val privacy: dev.aiharness.feature.chat.SettingsOutboundPrivacy,
    internal val imageRuntime: dev.aiharness.device.image.LocalImageRuntime,
):ViewModel(){
    private val _catalog = MutableStateFlow(store.catalog())
    val catalog = _catalog.asStateFlow()
    val catalogMessage = MutableStateFlow("")
    val fetchingModels = MutableStateFlow(false)
    val hasSavedKey = MutableStateFlow(store.config().keyRef.isNotBlank())
    private var catalogJob: Job? = null
    private val _tasks=MutableStateFlow<List<JsonObject>>(emptyList());val tasks=_tasks.asStateFlow()
    val message=MutableStateFlow("")
    val busy=MutableStateFlow(false)
    init {
        reload()
        if (hasSavedKey.value) discoverModels()
    }

    fun discoverModels() {
        if (catalogJob?.isActive == true) return
        catalogJob = viewModelScope.launch {
            fetchingModels.value = true
            try {
                val result = discovery.discover()
                _catalog.value = store.catalog()
                catalogMessage.value = result.message
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                catalogMessage.value = "读取已保存的媒体服务配置失败"
            } finally {
                fetchingModels.value = false
            }
        }
    }
    fun reload(){viewModelScope.launch{_tasks.value=store.tasks()}}
    fun save(enabled:Boolean,name:String,origin:String,key:String?,templates:String,onSaved:()->Unit){
        if(busy.value)return
        busy.value=true
        viewModelScope.launch {
            try {
                catalogJob?.cancelAndJoin()
                store.save(enabled,name,origin,key,templates)
                hasSavedKey.value = store.config().keyRef.isNotBlank()
                _catalog.value = store.catalog()
                catalogMessage.value = ""
                message.value = "媒体服务已保存"
                onSaved()
                if (hasSavedKey.value) discoverModels()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                message.value = error.message ?: "保存失败"
            } finally {
                busy.value = false
            }
        }
    }
    internal class SendPrompt(val target: String, val answer: CompletableDeferred<Boolean> = CompletableDeferred())
    private val _pendingSend = MutableStateFlow<SendPrompt?>(null)
    internal val pendingSend = _pendingSend.asStateFlow()
    private fun requestScope() = privacy.mediaRequest { target ->
        val prompt = SendPrompt(target)
        _pendingSend.value = prompt
        try { prompt.answer.await() } finally { _pendingSend.compareAndSet(prompt, null) }
    }
    fun refresh(id: String) = action {
        val result = withContext(requestScope()) { tools.refresh(id) }
        reload()
        if (result["status"]?.jsonPrimitive?.content in setOf("QUERY_NEEDS_DOCUMENT", "QUERY_FAILED")) {
            result["message"]?.jsonPrimitive?.content ?: "查询服务状态失败"
        } else "任务状态已更新"
    }
    fun download(id:String,onFile:(String)->Unit){action{val result=withContext(requestScope()) { tools.download(id) };reload();onFile(result.getValue("path").jsonPrimitive.content);"结果已保存到本地工作区"}}
    private fun action(block:suspend()->String){if(busy.value)return;busy.value=true;viewModelScope.launch{try{message.value=block()}catch(e:CancellationException){throw e}catch(e:Exception){message.value=e.message?:"操作失败"}finally{busy.value=false}}}
}

private val MediaModeLabels = linkedMapOf("t2i" to "文生图", "i2i" to "图生图", "t2v" to "文生视频", "i2v" to "图生视频", "r2v" to "参考生视频")

private fun prettyTemplates(templates:JsonObject)=Json{prettyPrint=true}.encodeToString(JsonObject.serializer(),templates)

@Composable
private fun MediaModelPicker(
    label:String,
    mode:String,
    selected:String,
    models:List<MediaModel>,
    suggestions:List<String>,
    enabled:Boolean,
    onSelect:(String)->Unit,
){
    var open by remember { mutableStateOf(false) }
    if (enabled) NavRow(label, selected) { open = true }
    else SettingsAction("$label · $selected", enabled = false) {}
    if (open) {
        var custom by remember(selected) { mutableStateOf(selected) }
        var search by remember { mutableStateOf("") }
        var all by remember { mutableStateOf(false) }
        val choices = remember(models, suggestions, mode, search, all) {
            val visible = models.filter { mode in it.modes || all }
            (visible + suggestions.map { MediaModel(it) }).distinctBy { it.id }
                .filter { it.id.contains(search, true) || it.label.contains(search, true) }
        }
        val valid = runCatching { MediaProtocol.validateModel(custom) }.getOrNull()
        AppSheet(onDismissRequest = { open = false }, title = "选择${label}模型") {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
                if (models.isNotEmpty()) {
                    OutlinedTextField(search, { search=it.take(120) }, label={Text("搜索模型")}, singleLine=true, modifier=Modifier.fillMaxWidth())
                    TextButton(onClick={all=!all}) { Text(if(all) "查看适用模型" else "查看全部发现模型") }
                }
                if (choices.isNotEmpty()) LazyColumn(Modifier.heightIn(max=228.dp)) {
                    items(choices, key={it.id}) { model ->
                        SettingsChoiceRow(if (model.label == model.id) model.id else "${model.label} · ${model.id}", model.id == selected) {
                            onSelect(model.id)
                            open = false
                        }
                    }
                }
                OutlinedTextField(custom, { custom=it.take(200) }, label={Text("自定义模型 ID")}, singleLine=true, modifier=Modifier.fillMaxWidth())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                AppButton("取消", onClick = { open = false }, style = AppButtonStyle.Plain)
                AppButton("使用此模型", onClick = { valid?.let(onSelect); open = false }, style = AppButtonStyle.Filled, enabled = valid != null)
            }
        }
    }
}

@Composable
fun MediaSettingsSection(viewModel:MediaSettingsViewModel=hiltViewModel()){
    val pendingSend by viewModel.pendingSend.collectAsStateWithLifecycle()
    pendingSend?.let { prompt ->
        DisposableEffect(prompt) { onDispose { prompt.answer.complete(false) } }
        AlertDialog(
            onDismissRequest = { prompt.answer.complete(false) },
            title = { Text(stringResource(R.string.s7_privacy_approval_title)) },
            text = { Text(stringResource(R.string.s7_privacy_tool_approval, prompt.target,
                stringResource(R.string.s7_privacy_source_account))) },
            confirmButton = { TextButton(onClick = { prompt.answer.complete(true) }) { Text(stringResource(R.string.s7_privacy_allow)) } },
            dismissButton = { TextButton(onClick = { prompt.answer.complete(false) }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
    val initial=remember{viewModel.store.config()}
    var name by remember{mutableStateOf(initial.name)}
    var origin by remember{mutableStateOf(initial.origin)}
    var apiKey by remember{mutableStateOf("")}
    var clearKey by remember{mutableStateOf(false)}
    var templates by remember{mutableStateOf(Json{prettyPrint=true}.encodeToString(JsonObject.serializer(),JsonObject(initial.templates.mapValues{it.value.json()})))}
    var advanced by remember{mutableStateOf(false)}
    val message by viewModel.message.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val tasks by viewModel.tasks.collectAsStateWithLifecycle()
    val catalog by viewModel.catalog.collectAsStateWithLifecycle()
    val catalogMessage by viewModel.catalogMessage.collectAsStateWithLifecycle()
    val fetchingModels by viewModel.fetchingModels.collectAsStateWithLifecycle()
    val hasSavedKey by viewModel.hasSavedKey.collectAsStateWithLifecycle()
    val savedUrl = viewModel.store.config().origin
    val currentAddress = remember(origin) { runCatching { MediaModelCatalog.address(origin) }.getOrNull() }
    val usingSaved = currentAddress != null && currentAddress == MediaModelCatalog.address(savedUrl) && apiKey.isBlank() && !clearKey
    val context=LocalContext.current
    val localJobs by produceState(emptyList<dev.aiharness.engine.image.ImageJob>()) {
        withContext(Dispatchers.IO) { viewModel.imageRuntime.jobs.jobs }.collect { value = it }
    }
    var field by remember { mutableStateOf<String?>(null) }
    GroupedSection(stringResource(R.string.settings_media_service)) {
        row { NavRow("服务名称", name) { field = "name" } }
        row { NavRow("服务 HTTPS 地址", origin) { field = "url" } }
        row { NavRow(if (!hasSavedKey) "API Key" else "替换 API Key（留空保留）") { field = "key" } }
        if (hasSavedKey) row { SettingsAction(if(clearKey) "将清除 Key · 撤销" else "清除已保存 Key") { clearKey = !clearKey; apiKey = "" } }
    }
    GroupedSection(footer = "每种模式可选默认模型。在聊天中指定模型 ID 时只覆盖本次请求，不修改这里的选择。") {
        row { Column(Modifier.padding(Tokens.spaceSm), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
            if (fetchingModels) AppProgressBar(null, Modifier.fillMaxWidth())
            if (usingSaved && hasSavedKey) {
                AppButton("刷新模型列表", onClick = viewModel::discoverModels, style = AppButtonStyle.Plain, enabled = !fetchingModels && !busy)
                val status = catalogMessage.ifBlank { catalog?.message.orEmpty() }
                if (status.isNotBlank()) Text(status, style=MaterialTheme.typography.bodySmall)
            }
            val options = if (usingSaved) catalog?.models.orEmpty() else emptyList()
            val selectedTemplates=remember(templates){runCatching{Json.parseToJsonElement(templates).jsonObject}.getOrNull()}
            selectedTemplates?.let{parsed->
                for((mode,label) in MediaModeLabels){
                    val template=remember(parsed,mode){runCatching{MediaTemplate.parse(parsed.getValue(mode).jsonObject)}.getOrNull()} ?: continue
                    val suggestions = if (currentAddress == null) emptyList() else MediaProviderProfiles.suggestedModels(origin, mode)
                    val selected = if (currentAddress == null) template else MediaProviderProfiles.effectiveDefault(origin, mode, template)
                    MediaModelPicker(label, mode, selected.model, options, suggestions, !busy && currentAddress != null) { id ->
                        runCatching { MediaProviderProfiles.select(origin, mode, selected, id) }
                            .onSuccess { updated -> templates=prettyTemplates(JsonObject(parsed + (mode to updated.json()))) }
                            .onFailure { viewModel.message.value=it.message ?: "无法选择模型" }
                    }
                    if (currentAddress != null && MediaProviderProfiles.needsServiceTemplate(origin, mode, selected)) {
                        Text("该模型需要供应商接口模板。请选择适用的模型或编辑模板。", style=MaterialTheme.typography.bodySmall)
                    }
                    if (mode == "t2i" && currentAddress != null && suggestions.contains(MediaProviderProfiles.TOKENMETRO_FLARE)) {
                        Text("文生图接口 ${selected.submitPath}", style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
            TextButton(onClick={advanced=!advanced}){Text(if(advanced)"收起接口模板" else "展开五种模式的接口模板")}
            if(advanced){
                Text("模板支持submit_path、model、body、async、task_path、task_id_path、status_path与result_paths。模型可通过media_request_preview预览、media_template_update调整请求结构。",style=MaterialTheme.typography.bodySmall)
                Text("Seedance/CDance 参考生视频：在 r2v 模板的 body 中设 \"content\": \"\$seedance_reference_content\"，由提示词和 references 的 HTTPS 参考素材展开为供应商的 content 数组。",style=MaterialTheme.typography.bodySmall)
                NavRow("JSON 模板") { field = "templates" }
                TextButton(onClick={templates=Json{prettyPrint=true}.encodeToString(JsonObject.serializer(),JsonObject(MediaProtocol.presets().mapValues{it.value.json()}))}){Text("恢复千问模板（保存后生效）")}
            }
            AppButton(
                text = "保存并拉取模型",
                onClick = {
                    viewModel.save(viewModel.store.config().enabled && !clearKey, name, origin, if (clearKey) "" else apiKey.takeIf { it.isNotBlank() }, templates) {
                        val saved = viewModel.store.config()
                        origin = saved.origin
                        templates = prettyTemplates(JsonObject(saved.templates.mapValues { it.value.json() }))
                        apiKey = ""
                        clearKey = false
                    }
                },
                style = AppButtonStyle.Filled,
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
            )
            if(message.isNotBlank())Text(message,style=MaterialTheme.typography.bodySmall)
        } }
    }
    val close = { field = null }
    when (field) {
        "name" -> SettingsTextEditor("服务名称", name, onDismiss = close) { name = it; close() }
        "url" -> SettingsTextEditor("服务 HTTPS 地址", origin, "可填服务根地址、API 基址或完整文生图地址", onDismiss = close) { origin = it; close() }
        "key" -> SettingsTextEditor(if (!hasSavedKey) "API Key" else "替换 API Key（留空保留）", apiKey, secret = true, onDismiss = close) { apiKey = it; clearKey = false; close() }
        "templates" -> SettingsTextEditor("JSON 模板", templates, multiline = true, onDismiss = close) { templates = it; close() }
    }
    SharedImageGallery(localJobs, viewModel.imageRuntime, tasks)
    GroupedSection(stringResource(R.string.settings_media_tasks), stringResource(R.string.settings_media_tasks_empty).takeIf { tasks.isEmpty() }) {
        row { SettingsAction(stringResource(R.string.settings_media_tasks_refresh), !busy, viewModel::reload) }
        tasks.forEach{task->
            val id=task.getValue("id").jsonPrimitive.content
            val status=task.getValue("status").jsonPrimitive.content
            row { Column(Modifier.fillMaxWidth().padding(Tokens.spaceLg),verticalArrangement=Arrangement.spacedBy(Tokens.spaceXs)){
                Text("${task["mode"]?.jsonPrimitive?.content} · $status",style=MaterialTheme.typography.titleSmall)
                Text(id,style=MaterialTheme.typography.labelSmall)
                val diagnostic = listOfNotNull(
                    task["http_status"]?.jsonPrimitive?.intOrNull?.let { "HTTP $it" },
                    task["error_code"]?.jsonPrimitive?.contentOrNull,
                    task["request_id"]?.jsonPrimitive?.contentOrNull?.let { "请求 ID $it" },
                    task["elapsed_ms"]?.jsonPrimitive?.longOrNull?.let { "${it} ms" },
                ).joinToString(" · ")
                if (diagnostic.isNotBlank()) Text(diagnostic, style = MaterialTheme.typography.labelSmall)
                task["provider_detail"]?.jsonPrimitive?.contentOrNull?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                if(status=="SUCCEEDED")TextButton(enabled=!busy,onClick={viewModel.download(id){path->
                    val uri=FileProvider.getUriForFile(context,context.packageName+".files",File(path))
                    val intent=Intent(Intent.ACTION_VIEW).setDataAndType(uri,if(task["mode"]?.jsonPrimitive?.content.orEmpty().endsWith("v"))"video/*" else "image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(intent)
                }}){Text("下载并打开首个结果")}
                else if(task["remote_id"]!=null)TextButton(enabled=!busy,onClick={viewModel.refresh(id)}){Text("查询服务状态")}
                (task["downloads"] as? JsonArray).orEmpty().forEach{download->
                    val path=download.jsonObject["path"]?.jsonPrimitive?.content.orEmpty()
                    if(File(path).isFile)TextButton(onClick={
                        val uri=FileProvider.getUriForFile(context,context.packageName+".files",File(path))
                        val type=if(task["mode"]?.jsonPrimitive?.content.orEmpty().endsWith("v"))"video/*" else "image/*"
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }.onFailure { viewModel.message.value = it.message ?: "操作失败" }
                    }){Text("打开已下载文件")}
                }
                task["message"]?.jsonPrimitive?.content?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
            } }
        }
    }
}
