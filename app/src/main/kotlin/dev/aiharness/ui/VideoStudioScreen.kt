package dev.aiharness.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppCard
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.AppSpeechSynthesisService
import dev.aiharness.device.CapabilityBroker
import dev.aiharness.device.video.*
import dev.aiharness.ui.settings.ttsRouteSummary
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.*

@HiltViewModel
class VideoStudioViewModel @Inject constructor(val studio:VideoStudio,speech:AppSpeechSynthesisService,private val capabilities:CapabilityBroker):ViewModel(){
    internal val speechRoute = speech.observeStatus().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    data class State(val projects:List<VideoProject> = emptyList(),val selected:VideoProject?=null,val permitted:Boolean=false,val busy:Boolean=false,val message:String="",val code:String="",val frames:List<String> = emptyList(),val cleanup:List<String> = emptyList(),val recording:String="",val trashed:List<VideoProjectStore.TrashEntry> = emptyList())
    private val current=MutableStateFlow(State());val state=current.asStateFlow()
    private var selectedId:String?=null
    private var recorder:MediaRecorder?=null;private var take:File?=null;private var recordingProject="";private var recordingSentence=""
    private var player:MediaPlayer?=null
    init{viewModelScope.launch{studio.job.collect{if(it!=null && it.status!="RUNNING")refresh()}}}
    private fun execute(block:suspend()->Unit){if(current.value.busy)return;current.value=current.value.copy(busy=true,message="");viewModelScope.launch{try{block()}catch(e:CancellationException){throw e}catch(e:Exception){message(e.message?:"操作失败")}finally{current.value=current.value.copy(busy=false)}}}
    fun message(value:String){current.value=current.value.copy(message=value)}
    private suspend fun reload(){
        val permitted=capabilities.granted("files")
        if(!permitted){current.value=current.value.copy(permitted=false);return}
        studio.recoverInterrupted()
        val projects=studio.store.list();val p=projects.firstOrNull{it.id==selectedId}
        var code="";var images=emptyList<String>();var cleanup=emptyList<String>();var savedError=""
        if(p!=null)studio.store.use(p.id){savedError=load().text("lastError");code=file("code/scene.js").readText();images=file("frames").listFiles().orEmpty().filter{it.extension=="png"}.sortedByDescending{it.lastModified()}.take(6).map{it.path};cleanup=intermediates().map{it.relativeTo(directory).invariantSeparatorsPath+" (${it.length()/1024} KiB)"}}
        current.value=current.value.copy(projects=projects,selected=p,permitted=true,code=code,frames=images,cleanup=cleanup,trashed=studio.store.trashed(),message=savedError.ifBlank{current.value.message})
    }
    fun refresh(){if(studio.busy)return;execute{reload()}}
    fun select(id:String?){selectedId=id;refresh()}
    fun authorize()=execute{capabilities.ask("files");reload()}
    fun create(title:String,request:String,width:String,height:String,fps:String)=execute{
        val f=VideoFormat(width.toIntOrNull()?:error("请输入有效宽度"),height.toIntOrNull()?:error("请输入有效高度"),fps.toIntOrNull()?:error("请输入有效帧率"))
        selectedId=studio.store.create(title,request,f).id;reload()
    }
    fun trash(p:VideoProject)=execute{
        check(recorder==null){"请先停止录音"}
        studio.whileIdle{studio.store.trash(p.id)}
        if(selectedId==p.id)selectedId=null
        reload();message("『${p.title}』已移入视频工程回收站，可恢复")
    }
    fun restore(token:String)=execute{
        selectedId=studio.whileIdle{studio.store.restore(token)}
        reload();message("视频工程已恢复")
    }
    fun script(p:VideoProject,text:String)=execute{studio.store.script(p.id,text.lines().map{it.trim()}.filter{it.isNotEmpty()});reload()}
    fun confirm(p:VideoProject)=execute{studio.store.confirmFromUi(p.id,p.revision,p.scriptDigest);reload()}
    fun code(p:VideoProject,text:String)=execute{studio.store.saveCode(p.id,text);reload()}
    fun narrate(p:VideoProject,sentence:String?=null)=execute{studio.narrate(p.id,sentence)}
    fun retry(p:VideoProject,sentence:String)=execute{studio.retryFromUi(p.id,sentence)}
    fun merge(p:VideoProject)=execute{studio.merge(p.id)}
    fun frames(p:VideoProject)=execute{studio.frames(p.id)}
    fun render(p:VideoProject)=execute{studio.export(p.id)}
    fun cleanup(p:VideoProject,delete:Boolean)=execute{studio.store.cleanupFromUi(p.id,delete);reload()}
    fun importAudio(project:String,sentence:String,uri:Uri)=execute{studio.importUri(project,sentence,uri)}
    @Suppress("DEPRECATION")
    fun record(p:VideoProject,sentence:String,context:android.content.Context)=execute{
        check(recorder==null);val file=studio.recordingTarget(p.id,sentence)
        val r=if(Build.VERSION.SDK_INT>=31)MediaRecorder(context.applicationContext)else MediaRecorder()
        try{r.setAudioSource(MediaRecorder.AudioSource.MIC);r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);r.setAudioSamplingRate(48000);r.setAudioEncodingBitRate(192000);r.setAudioChannels(1);r.setOutputFile(file.path);r.prepare();r.start();recorder=r;take=file;recordingProject=p.id;recordingSentence=sentence;current.value=current.value.copy(recording=sentence)}catch(e:Throwable){r.release();throw e}
    }
    fun stopRecording(){
        val r=recorder?:return;recorder=null
        var saved=false
        try{r.stop();saved=true}catch(e:Exception){message(e.message?:"录音过短，未能完成保存")}finally{r.release();current.value=current.value.copy(recording="")}
        val file=take;take=null
        if(saved && file!=null)studio.importStoppedRecording(recordingProject,recordingSentence,file)
    }
    fun play(file:File){runCatching{player?.release();player=MediaPlayer().apply{setDataSource(file.path);setOnCompletionListener{it.release();if(player===it)player=null};prepare();start()}}.onFailure{message(it.message?:"无法播放音频")}}
    override fun onCleared(){runCatching{recorder?.stop()};recorder?.release();player?.release();super.onCleared()}
}

@Composable
fun VideoStudioScreen(
    onAskAi: (String) -> Unit,
    onSettings: () -> Unit,
    viewModel: VideoStudioViewModel = hiltViewModel(),
    onOpenTrash: (() -> Unit)? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val job by viewModel.studio.job.collectAsStateWithLifecycle()
    val speechRoute by viewModel.speechRoute.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val microphoneDenied = stringResource(R.string.video_studio_microphone_denied)
    val openFailed = stringResource(R.string.video_studio_open_failed)
    var importTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var micTarget by remember { mutableStateOf<Pair<VideoProject, String>?>(null) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = importTarget
        if (uri != null && target != null) viewModel.importAudio(target.first, target.second, uri)
        importTarget = null
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val target = micTarget
        if (allowed && target != null) {
            viewModel.record(target.first, target.second, context)
        } else if (!allowed) {
            viewModel.message(microphoneDenied)
        }
        micTarget = null
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.stopRecording() }

    VideoStudioContent(
        state = state,
        job = job,
        speechRoute = ttsRouteSummary(speechRoute),
        actions = VideoStudioActions(
            authorize = { viewModel.authorize() },
            create = { title, request, width, height, fps -> viewModel.create(title, request, width, height, fps) },
            select = viewModel::select,
            trash = { viewModel.trash(it) },
            restore = { viewModel.restore(it) },
            askAi = onAskAi,
            settings = onSettings,
            saveScript = { project, draft -> viewModel.script(project, draft) },
            confirm = { viewModel.confirm(it) },
            narrate = { project, sentence -> viewModel.narrate(project, sentence) },
            retry = { project, sentence -> viewModel.retry(project, sentence) },
            record = { project, sentence ->
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    viewModel.record(project, sentence, context)
                } else {
                    micTarget = project to sentence
                    microphone.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            stopRecording = viewModel::stopRecording,
            importAudio = { project, sentence ->
                importTarget = project to sentence
                importer.launch(arrayOf("audio/*"))
            },
            play = viewModel::play,
            merge = { viewModel.merge(it) },
            saveCode = { project, source -> viewModel.code(project, source) },
            frames = { viewModel.frames(it) },
            render = { viewModel.render(it) },
            open = { file, mime ->
                runCatching {
                    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
                    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(intent)
                }.onFailure { viewModel.message(it.message ?: openFailed) }
            },
            cancelJob = { viewModel.studio.cancel() },
            cleanup = { project, delete -> viewModel.cleanup(project, delete) },
        ),
        framePreview = { VideoFramePreview(it) },
        onOpenTrash = onOpenTrash,
    )
}

internal class VideoStudioActions(
    val authorize: () -> Unit,
    val create: (String, String, String, String, String) -> Unit,
    val select: (String?) -> Unit,
    val trash: (VideoProject) -> Unit,
    val restore: (String) -> Unit,
    val askAi: (String) -> Unit,
    val settings: () -> Unit,
    val saveScript: (VideoProject, String) -> Unit,
    val confirm: (VideoProject) -> Unit,
    val narrate: (VideoProject, String?) -> Unit,
    val retry: (VideoProject, String) -> Unit,
    val record: (VideoProject, String) -> Unit,
    val stopRecording: () -> Unit,
    val importAudio: (String, String) -> Unit,
    val play: (File) -> Unit,
    val merge: (VideoProject) -> Unit,
    val saveCode: (VideoProject, String) -> Unit,
    val frames: (VideoProject) -> Unit,
    val render: (VideoProject) -> Unit,
    val open: (File, String) -> Unit,
    val cancelJob: () -> Unit,
    val cleanup: (VideoProject, Boolean) -> Unit,
)

@Composable
internal fun VideoStudioContent(
    state: VideoStudioViewModel.State,
    job: VideoJob?,
    speechRoute: String,
    actions: VideoStudioActions,
    framePreview: @Composable (String) -> Unit = {},
    onOpenTrash: (() -> Unit)? = null,
) {
    val project = state.selected
    val running = job?.status == "RUNNING"
    val editable = state.permitted && !state.busy && !running && state.recording.isBlank()
    val listState = rememberLazyListState()
    LaunchedEffect(project?.id) { listState.scrollToItem(0) }

    // Keep drafts above the lazy items. Scrolling away must not reset unsaved edits or
    // re-enable confirmation of their previous, saved version.
    var draft by remember(project?.id, project?.revision) { mutableStateOf(project?.script.orEmpty()) }
    var source by remember(project?.id, state.code) { mutableStateOf(state.code) }
    var showCode by remember(project?.id) { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var request by remember { mutableStateOf("") }
    var width by remember { mutableStateOf("1920") }
    var height by remember { mutableStateOf("1080") }
    var fps by remember { mutableStateOf("60") }
    var retry by remember { mutableStateOf<Pair<VideoProject, String>?>(null) }
    var delete by remember { mutableStateOf<VideoProject?>(null) }
    var showTrash by remember { mutableStateOf(false) }

    GroupedList(state = listState) {
        item("intro") {
            StudioColumn {
                Text(stringResource(R.string.video_studio_title), Modifier.semantics { heading() }, style = AppType.Title1)
                StudioNote(stringResource(R.string.video_studio_intro))
            }
        }
        if (!state.permitted) item("permission") {
            StudioAction(R.string.video_studio_authorize, actions.authorize, enabled = !state.busy, style = AppButtonStyle.Filled)
        }
        if (state.message.isNotBlank()) item("message") {
            Text(state.message, style = AppType.Callout, color = MaterialTheme.colorScheme.error)
        }
        if (job != null) item("task") {
            StudioCard {
                Text(stringResource(R.string.video_studio_job), Modifier.semantics { heading() }, style = AppType.Headline)
                StudioNote(stringResource(R.string.video_studio_job_status, videoPhaseLabel(job.operation), videoPhaseLabel(job.status)))
                if (running) {
                    LinearProgressIndicator(progress = { job.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    StudioAction(R.string.video_studio_cancel_job, actions.cancelJob)
                }
                if (job.message.isNotBlank()) StudioNote(job.message)
            }
        }
        if (project == null) {
            item("create") {
                StudioSection(R.string.video_studio_create_title) {
                    OutlinedTextField(
                        title, { title = it.take(160) },
                        label = { Text(stringResource(R.string.video_studio_project_title)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        request, { request = it },
                        label = { Text(stringResource(R.string.video_studio_request)) },
                        modifier = Modifier.fillMaxWidth(), minLines = 3,
                    )
                    VideoFormatFields(width, { width = it }, height, { height = it }, fps, { fps = it })
                    StudioNote(stringResource(R.string.video_studio_format_hint))
                    StudioAction(
                        R.string.video_studio_create, { actions.create(title, request, width, height, fps) },
                        enabled = editable, style = AppButtonStyle.Filled,
                    )
                }
            }
            projectLibrary(state, editable, actions.select, { delete = it }, onOpenTrash ?: { showTrash = true })
        } else {
            item("project") {
                StudioColumn {
                    StudioActionsRow {
                        StudioAction(R.string.video_studio_back, { actions.select(null) }, enabled = editable)
                        StudioAction(R.string.video_studio_delete, { delete = project }, enabled = editable)
                    }
                    Text(project.title, Modifier.semantics { heading() }, style = AppType.Title2)
                    val format = project.format
                    StudioNote(stringResource(
                        R.string.video_studio_project_summary, format.width, format.height, format.fps,
                        project.durationUs / 1_000_000.0, videoPhaseLabel(project.phase),
                    ))
                    StudioNote(project.path)
                }
            }
            item("script") {
                ScriptStage(project, editable, draft, { draft = it }, actions)
            }
            item("narration") {
                StudioSection(R.string.video_studio_stage_narration) {
                    StudioNote(speechRoute)
                    StudioNote(stringResource(R.string.video_studio_narration_hint))
                    StudioActionsRow {
                        StudioAction(R.string.video_studio_tts_settings, actions.settings, enabled = editable)
                        StudioAction(
                            R.string.video_studio_synthesize_missing, { actions.narrate(project, null) },
                            enabled = editable && project.confirmed && project.sentences.isNotEmpty(),
                            style = AppButtonStyle.Tinted,
                        )
                    }
                }
            }
            items(project.sentences, key = { "sentence:${it.id}" }) { sentence ->
                NarrationSentence(project, sentence, state, editable, actions) { retry = project to sentence.id }
            }
            item("merge") {
                StudioAction(
                    R.string.video_studio_merge, { actions.merge(project) },
                    enabled = editable && project.confirmed && project.sentences.isNotEmpty() &&
                        project.sentences.all { it.audio.isNotBlank() },
                    style = AppButtonStyle.Filled,
                )
            }
            item("visuals") {
                VisualStage(project, editable, actions, showCode, { showCode = !showCode }, source, { source = it }, state.code)
            }
            if (project.output.isNotBlank()) item("output") {
                val file = File(project.path, project.output)
                StudioCard {
                    StudioAction(R.string.video_studio_play_output, { actions.open(file, "video/mp4") })
                    StudioNote(file.path)
                }
            }
            items(state.frames, key = { "frame:$it" }) { path ->
                StudioCard {
                    StudioAction(R.string.video_studio_open_frame, { actions.open(File(path), "image/png") })
                    framePreview(path)
                }
            }
        }
    }

    delete?.let { target ->
        StudioConfirmDialog(
            title = R.string.video_studio_delete_title,
            message = stringResource(R.string.video_studio_delete_body, target.title),
            confirm = R.string.video_studio_move_to_trash,
            enabled = editable,
            onConfirm = {
                delete = null
                actions.trash(target)
            },
            onDismiss = { delete = null },
        )
    }
    if (showTrash) {
        TrashDialog(state.trashed, editable, { showTrash = false }) { token ->
            showTrash = false
            actions.restore(token)
        }
    }
    retry?.let { (target, sentence) ->
        StudioConfirmDialog(
            title = R.string.video_studio_retry_title,
            message = stringResource(R.string.video_studio_retry_body),
            confirm = R.string.video_studio_retry,
            onConfirm = {
                retry = null
                actions.retry(target, sentence)
            },
            onDismiss = { retry = null },
        )
    }
    if (project?.cleanupPending == true && !running) {
        CleanupDialog(state.cleanup, state.busy) { actions.cleanup(project, it) }
    }
}

private fun LazyListScope.projectLibrary(
    state: VideoStudioViewModel.State,
    editable: Boolean,
    onSelect: (String) -> Unit,
    onDelete: (VideoProject) -> Unit,
    onShowTrash: () -> Unit,
) {
    item("library") {
        StudioSection(R.string.video_studio_library) {
            AppButton(
                text = stringResource(R.string.video_studio_trash_count, state.trashed.size),
                onClick = onShowTrash, style = AppButtonStyle.Plain, enabled = editable,
                tag = "video_studio_trash",
            )
        }
    }
    items(state.projects, key = { "project:${it.id}" }) { project ->
        StudioCard {
            Text(project.title, style = AppType.Headline)
            StudioNote(videoPhaseLabel(project.phase))
            StudioActionsRow {
                StudioAction(R.string.video_studio_open, { onSelect(project.id) }, enabled = editable, style = AppButtonStyle.Tinted)
                StudioAction(R.string.video_studio_delete, { onDelete(project) }, enabled = editable)
            }
        }
    }
}

@Composable
private fun VideoFormatFields(
    width: String, onWidth: (String) -> Unit,
    height: String, onHeight: (String) -> Unit,
    fps: String, onFps: (String) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        @Composable
        fun Field(value: String, onValue: (String) -> Unit, label: Int, modifier: Modifier) {
            OutlinedTextField(value, onValue, modifier, label = { Text(stringResource(label)) }, singleLine = true)
        }
        if (maxWidth < 240.dp || LocalDensity.current.fontScale >= 1.5f) {
            StudioColumn {
                Field(width, onWidth, R.string.video_studio_width, Modifier.fillMaxWidth())
                Field(height, onHeight, R.string.video_studio_height, Modifier.fillMaxWidth())
                Field(fps, onFps, R.string.video_studio_fps, Modifier.fillMaxWidth())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                Field(width, onWidth, R.string.video_studio_width, Modifier.weight(1f))
                Field(height, onHeight, R.string.video_studio_height, Modifier.weight(1f))
                Field(fps, onFps, R.string.video_studio_fps, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ScriptStage(
    project: VideoProject,
    editable: Boolean,
    draft: String,
    onDraft: (String) -> Unit,
    actions: VideoStudioActions,
) {
    StudioSection(R.string.video_studio_stage_script) {
        Text(project.request, style = AppType.Body)
        OutlinedTextField(
            draft, onDraft,
            label = { Text(stringResource(R.string.video_studio_script_field)) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 320.dp).testTag("video_studio_script"),
        )
        StudioActionsRow {
            StudioAction(R.string.video_studio_ask_script, {
                actions.askAi("请读取视频工程 ${project.id} 的需求，使用video_project核对，辅助编写逐句文案并用video_script_write保存，等我在工作区→视频制作确认；不要提前合成配音或渲染。")
            }, enabled = editable)
            StudioAction(R.string.video_studio_save_script, { actions.saveScript(project, draft) },
                enabled = editable && draft.isNotBlank() && draft != project.script)
        }
        StudioNote(stringResource(if (project.confirmed) R.string.video_studio_script_confirmed else R.string.video_studio_script_unconfirmed))
        StudioAction(
            R.string.video_studio_confirm_script, { actions.confirm(project) },
            enabled = editable && !project.confirmed && project.sentences.isNotEmpty() && draft == project.script,
            style = AppButtonStyle.Filled, tag = "video_studio_confirm_script",
        )
    }
}

@Composable
private fun NarrationSentence(
    project: VideoProject,
    sentence: VideoSentence,
    state: VideoStudioViewModel.State,
    editable: Boolean,
    actions: VideoStudioActions,
    onRetry: () -> Unit,
) {
    val id = sentence.id
    val hasAudio = sentence.audio.isNotBlank()
    val canNarrate = editable && project.confirmed
    StudioCard {
        Text(stringResource(R.string.video_studio_sentence, id, sentence.text), style = AppType.Body)
        val status = if (hasAudio) {
            val source = stringResource(when (sentence.source) {
                "tts" -> R.string.video_studio_source_tts
                "recording" -> R.string.video_studio_record
                else -> R.string.video_studio_source_import
            })
            stringResource(R.string.video_studio_audio_ready, source)
        } else {
            stringResource(R.string.video_studio_audio_missing)
        }
        StudioNote(status)
        StudioActionsRow {
            StudioAction(R.string.video_studio_synthesize, { actions.narrate(project, id) }, enabled = canNarrate && !hasAudio)
            StudioAction(R.string.video_studio_retry, onRetry, enabled = canNarrate)
            if (hasAudio) {
                StudioAction(R.string.video_studio_play_audio, { actions.play(File(project.path, sentence.audio)) }, enabled = editable)
            }
        }
        StudioActionsRow {
            if (state.recording == id) {
                StudioAction(R.string.video_studio_stop_recording, actions.stopRecording, enabled = !state.busy, style = AppButtonStyle.Filled)
            } else {
                StudioAction(R.string.video_studio_record, { actions.record(project, id) }, enabled = canNarrate)
            }
            StudioAction(R.string.video_studio_import, { actions.importAudio(project.id, id) }, enabled = canNarrate)
        }
    }
}

@Composable
private fun VisualStage(
    project: VideoProject,
    editable: Boolean,
    actions: VideoStudioActions,
    showCode: Boolean,
    onToggleCode: () -> Unit,
    source: String,
    onSource: (String) -> Unit,
    savedSource: String,
) {
    val hasTimeline = project.durationUs > 0
    StudioSection(R.string.video_studio_stage_visuals) {
        StudioNote(stringResource(R.string.video_studio_visuals_hint))
        StudioAction(R.string.video_studio_ask_visuals, {
            actions.askAi("请继续制作视频工程 ${project.id}。用video_project(include_code=true)读取需求、文案和准确音轨时间线，按其时长创作Canvas 2D + WebGL的renderFrame画面代码，使用video_code_write保存。先video_frames并用view_image核查构图、字幕和内容，必要时修正；再video_render并等待video_task成功。随后video_review抽取真实成片帧并查看，报告真实文件路径，最后询问我是否删除中间产物，未确认必须保留。")
        }, enabled = editable && project.confirmed && hasTimeline)
        StudioAction(
            if (showCode) R.string.video_studio_hide_code else R.string.video_studio_show_code, onToggleCode,
        )
        if (showCode) {
            OutlinedTextField(
                source, onSource, modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 400.dp)
                    .testTag("video_studio_code"),
                label = { Text(stringResource(R.string.video_studio_code_field)) },
            )
            StudioAction(R.string.video_studio_save_code, { actions.saveCode(project, source) }, enabled = editable && source != savedSource)
        }
        StudioActionsRow {
            StudioAction(R.string.video_studio_render_frames, { actions.frames(project) }, enabled = editable && hasTimeline, style = AppButtonStyle.Tinted)
            StudioAction(R.string.video_studio_render, { actions.render(project) }, enabled = editable && project.confirmed && hasTimeline, style = AppButtonStyle.Filled)
        }
    }
}

@Composable
private fun StudioConfirmDialog(
    title: Int,
    message: String,
    confirm: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    enabled: Boolean = true,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { StudioDialogTitle(title) },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState()), style = AppType.Callout) },
        confirmButton = { StudioAction(confirm, onConfirm, enabled, AppButtonStyle.Tinted) },
        dismissButton = { StudioAction(R.string.ds_cancel, onDismiss) },
    )
}

@Composable
private fun TrashDialog(
    entries: List<VideoProjectStore.TrashEntry>,
    editable: Boolean,
    onDismiss: () -> Unit,
    onRestore: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { StudioDialogTitle(R.string.video_studio_trash_title) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                if (entries.isEmpty()) item { StudioNote(stringResource(R.string.video_studio_trash_empty)) }
                items(entries, key = { it.token }) { entry ->
                    StudioColumn {
                        Text(entry.title, style = AppType.Body)
                        StudioAction(R.string.video_studio_restore, { onRestore(entry.token) }, enabled = editable)
                    }
                }
            }
        },
        confirmButton = { StudioAction(R.string.video_studio_close, onDismiss) },
    )
}

@Composable
private fun CleanupDialog(files: List<String>, busy: Boolean, onCleanup: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onCleanup(false) },
        title = { StudioDialogTitle(R.string.video_studio_cleanup_title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                Text(stringResource(R.string.video_studio_cleanup_body), style = AppType.Callout)
                files.take(12).forEach { StudioNote(it) }
                if (files.size > 12) StudioNote(stringResource(R.string.video_studio_cleanup_count, files.size))
            }
        },
        confirmButton = {
            StudioAction(R.string.video_studio_cleanup_delete, { onCleanup(true) }, enabled = !busy, style = AppButtonStyle.Destructive)
        },
        dismissButton = { StudioAction(R.string.video_studio_cleanup_keep, { onCleanup(false) }, enabled = !busy) },
    )
}

@Composable
private fun StudioDialogTitle(label: Int) {
    Text(stringResource(label), Modifier.semantics { heading() }, style = AppType.Headline)
}

@Composable
private fun StudioSection(title: Int, content: @Composable ColumnScope.() -> Unit) {
    GroupedSection(header = stringResource(title)) {
        row { StudioColumn(Modifier.padding(Tokens.spaceLg), content) }
    }
}

@Composable
private fun StudioCard(content: @Composable ColumnScope.() -> Unit) {
    AppCard(Modifier.fillMaxWidth()) {
        StudioColumn(Modifier.padding(Tokens.spaceLg), content)
    }
}

@Composable
private fun StudioColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm), content = content)
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun StudioActionsRow(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
    ) { content() }
}

@Composable
private fun StudioAction(
    label: Int,
    onClick: () -> Unit,
    enabled: Boolean = true,
    style: AppButtonStyle = AppButtonStyle.Plain,
    tag: String? = null,
) {
    val text = stringResource(label)
    AppButton(text, onClick, style, enabled = enabled, tag = tag ?: text)
}

@Composable
private fun StudioNote(text: String) {
    Text(text, style = AppType.Footnote, color = AppTheme.extendedColors.secondaryLabel)
}

@Composable
private fun VideoFramePreview(path: String) {
    val image by produceState<ImageBitmap?>(null, path) {
        value = withContext(Dispatchers.IO) {
            val options = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeFile(path, options)?.asImageBitmap()
        }
    }
    image?.let {
        Image(it, stringResource(R.string.video_studio_frame_preview), Modifier.fillMaxWidth().heightIn(max = 260.dp))
    }
}

@Composable
private fun videoPhaseLabel(value: String): String = stringResource(when (value) {
    "DRAFT" -> R.string.video_studio_phase_draft
    "AWAITING_SCRIPT_CONFIRMATION" -> R.string.video_studio_phase_awaiting_script
    "SCRIPT_CONFIRMED" -> R.string.video_studio_phase_script_confirmed
    "SYNTHESIZING" -> R.string.video_studio_phase_synthesizing
    "IMPORTING_RECORDING" -> R.string.video_studio_phase_importing_recording
    "IMPORTING_AUDIO" -> R.string.video_studio_import
    "AUDIO_READY" -> R.string.video_studio_phase_audio_ready
    "AUDIO_PARTIAL" -> R.string.video_studio_phase_audio_partial
    "MERGING_AUDIO" -> R.string.video_studio_phase_merging
    "TIMELINE_READY" -> R.string.video_studio_phase_timeline_ready
    "RENDERING_FRAMES" -> R.string.video_studio_render_frames
    "KEYFRAMES_READY" -> R.string.video_studio_phase_frames_ready
    "RENDERING_VIDEO" -> R.string.video_studio_render
    "COMPLETE" -> R.string.video_studio_phase_complete
    "RUNNING" -> R.string.video_studio_phase_running
    "SUCCEEDED" -> R.string.video_studio_phase_succeeded
    "CANCELLED" -> R.string.video_studio_phase_cancelled
    "INTERRUPTED" -> R.string.video_studio_phase_interrupted
    "ERROR", "FAILED" -> R.string.video_studio_phase_failed
    else -> R.string.video_studio_phase_pending
})
