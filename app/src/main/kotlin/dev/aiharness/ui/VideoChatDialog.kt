package dev.aiharness.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.R
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.ConfirmationHapticEffect
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppProgressBar
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Radius
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.video.*
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

@HiltViewModel
class VideoChatDialogViewModel @Inject constructor(val chat:VideoChatInteraction,private val studio:VideoStudio):ViewModel(){
    val recording=MutableStateFlow("");val busy=MutableStateFlow(false);val error=MutableStateFlow("")
    private var recorder:MediaRecorder?=null;private var take:File?=null;private var recordingRequest:VideoChatRequest?=null
    fun message(value:String){error.value=value}
    private fun execute(request:VideoChatRequest,action:suspend()->Unit){
        if(busy.value || chat.request.value?.id!=request.id)return
        busy.value=true;error.value=""
        viewModelScope.launch{try{action()}catch(e:CancellationException){throw e}catch(e:Exception){error.value=e.message?:"操作失败，原始音频保留"}finally{busy.value=false}}
    }
    @Suppress("DEPRECATION")
    fun start(request:VideoChatRequest,context:Context)=execute(request){
        check(recorder==null);val p=request.project?:error("工程不存在")
        val current=studio.store.get(p.id);check(current.revision==p.revision && current.scriptDigest==p.scriptDigest && current.confirmed){"文案已变化，请取消并重新确认"}
        val file=studio.recordingTarget(p.id,request.sentence)
        check(chat.request.value?.id==request.id){"对话操作已结束，未开始录音"}
        val r=if(Build.VERSION.SDK_INT>=31)MediaRecorder(context.applicationContext)else MediaRecorder()
        try{
            r.setAudioSource(MediaRecorder.AudioSource.MIC);r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(48000);r.setAudioEncodingBitRate(192000);r.setAudioChannels(1);r.setOutputFile(file.path);r.prepare();r.start()
            if(chat.request.value?.id!=request.id){runCatching{r.stop()};error("对话操作已结束，录音原文件保留")}
            recorder=r;take=file;recordingRequest=request;recording.value=request.id
        }catch(e:Throwable){r.release();throw e}
    }
    /** Stop synchronously before ON_STOP; import continues as an app-owned task. */
    fun stopAndSave(){
        val r=recorder?:return;val request=recordingRequest?:return
        recorder=null;recordingRequest=null;recording.value=""
        var saved=false
        try{r.stop();saved=true}catch(e:Exception){error.value="录音过短，原始文件保留：${take?.path.orEmpty()}"}finally{r.release()}
        val file=take;take=null
        if(saved && file!=null)execute(request){val p=request.project!!;val job=studio.importRecording(p.id,request.sentence,file,p.revision,p.scriptDigest);chat.respond(request.id,job.json())}
    }
    fun importUri(request:VideoChatRequest,uri:Uri,context:Context)=execute(request){
        val p=request.project?:error("工程不存在")
        runCatching{context.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)}
        val job=studio.importUri(p.id,request.sentence,uri,p.revision,p.scriptDigest);chat.respond(request.id,job.json())
    }
    fun cancel(request:VideoChatRequest){
        if(busy.value)return
        val r=recorder;recorder=null;recordingRequest=null;recording.value=""
        runCatching{r?.stop()};r?.release()
        val path=take?.path;take=null
        chat.respond(request.id,buildJsonObject{put("status","CANCELLED_BY_USER");put("action","cancel");put("message","用户取消，未启动新的配音或导入任务");path?.let{put("retainedRecording",it)}})
    }
    fun requestChanged(id:String?){recordingRequest?.takeIf{it.id!=id}?.let{cancel(it)}}
    override fun onCleared(){runCatching{recorder?.stop()};recorder?.release();super.onCleared()}
}

@Composable
fun VideoChatDialog(viewModel: VideoChatDialogViewModel = hiltViewModel()) {
    val request by viewModel.chat.request.collectAsStateWithLifecycle()
    val recording by viewModel.recording.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val keyboard = LocalSoftwareKeyboardController.current
    DisposableEffect(viewModel) {
        viewModel.chat.uiAttached = true
        onDispose {
            viewModel.chat.uiAttached = false
            viewModel.chat.request.value?.let { viewModel.cancel(it) }
        }
    }
    DisposableEffect(lifecycle, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) viewModel.stopAndSave()
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose {
            lifecycle.lifecycle.removeObserver(observer)
            viewModel.stopAndSave()
        }
    }
    LaunchedEffect(request?.id) { viewModel.requestChanged(request?.id) }
    var permissionFor by remember { mutableStateOf<VideoChatRequest?>(null) }
    val microphoneDenied = stringResource(R.string.video_chat_microphone_denied)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val r = permissionFor
        permissionFor = null
        if (granted && r?.type == "record" && viewModel.chat.request.value?.id == r.id) {
            viewModel.start(r, context)
        } else if (!granted) {
            viewModel.message(microphoneDenied)
        }
    }
    var pickingFor by remember { mutableStateOf<VideoChatRequest?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val r = pickingFor
        pickingFor = null
        if (uri != null && r != null) viewModel.importUri(r, uri, context)
    }
    request?.let { r ->
        ConfirmationHapticEffect(r.id)
        LaunchedEffect(r.id) {
            keyboard?.hide()
            viewModel.message("")
        }
        LaunchedEffect(recording) {
            if (recording == r.id) {
                kotlinx.coroutines.delay(600000)
                if (viewModel.recording.value == r.id) viewModel.stopAndSave()
            }
        }
        VideoChatDialogContent(
            request = r,
            isRecording = recording == r.id,
            busy = busy,
            awaitingAudioPicker = pickingFor != null,
            awaitingMicrophonePermission = permissionFor != null,
            error = error,
            onCancel = { viewModel.cancel(r) },
            onConfirm = {
                when (r.type) {
                    "record" -> when {
                        recording == r.id -> viewModel.stopAndSave()
                        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED -> viewModel.start(r, context)
                        else -> {
                            permissionFor = r
                            permission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                    "import" -> {
                        pickingFor = r
                        picker.launch(arrayOf("audio/*"))
                    }
                    else -> viewModel.chat.respond(r.id, buildJsonObject { put("action", "approve") })
                }
            },
        )
    }
}

@Composable
internal fun VideoChatDialogContent(
    request: VideoChatRequest,
    isRecording: Boolean,
    busy: Boolean,
    awaitingAudioPicker: Boolean,
    awaitingMicrophonePermission: Boolean,
    error: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = AppTheme.extendedColors
    val confirmLabel = when (request.type) {
        "record" -> stringResource(if (isRecording) R.string.video_chat_stop_recording else R.string.video_chat_start_recording)
        "import" -> stringResource(R.string.video_chat_pick_audio)
        else -> request.positive
    }
    // System dismissal still goes through the caller's live busy guard, just like the cancel button.
    Dialog(onDismissRequest = onCancel) {
        Surface(
            modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth(),
            shape = RoundedCornerShape(Radius.lg),
            color = colors.groupedCell,
            contentColor = colors.label,
        ) {
            BoxWithConstraints(Modifier.padding(Tokens.spaceLg)) {
                val actionsMaxHeight = maxHeight / 2
                Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
                    Column(
                        Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = 480.dp)
                            .verticalScroll(rememberScrollState()).testTag("video-chat-body"),
                        verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
                    ) {
                        Text(request.title, Modifier.semantics { heading() }, style = AppType.Title2)
                        request.project?.let {
                            Text(
                                stringResource(R.string.video_chat_project, it.title, request.sentence, it.revision.toString()),
                                style = AppType.Subhead,
                                color = colors.secondaryLabel,
                            )
                        }
                        Text(request.body, style = AppType.Body)
                        when (request.type) {
                            "record" -> Text(stringResource(R.string.video_chat_record_hint), style = AppType.Subhead)
                            "import" -> Text(stringResource(R.string.video_chat_import_hint), style = AppType.Subhead)
                        }
                        if (isRecording) Text(
                            stringResource(R.string.video_chat_recording),
                            style = AppType.Headline,
                            color = MaterialTheme.colorScheme.error,
                        )
                        if (busy) AppProgressBar(progress = null, modifier = Modifier.testTag("video-chat-busy"))
                        if (error.isNotBlank()) Text(error, style = AppType.Subhead, color = MaterialTheme.colorScheme.error)
                    }
                    FlowRow(
                        Modifier.fillMaxWidth().heightIn(max = actionsMaxHeight).verticalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
                    ) {
                        AppButton(
                            stringResource(CoreR.string.ds_cancel), onCancel, AppButtonStyle.Plain,
                            enabled = !busy,
                            tag = "video-chat-cancel",
                        )
                        AppButton(
                            confirmLabel, onConfirm, AppButtonStyle.Filled,
                            enabled = !busy && (request.type != "import" || !awaitingAudioPicker) &&
                                (request.type != "record" || !awaitingMicrophonePermission),
                            tag = "video-chat-confirm",
                        )
                    }
                }
            }
        }
    }
}
