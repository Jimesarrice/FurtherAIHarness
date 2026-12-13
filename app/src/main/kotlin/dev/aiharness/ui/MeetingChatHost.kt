package dev.aiharness.ui

import android.Manifest
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.R
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.MeetingButton
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.MEETING_SENSEVOICE
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.MEETING_SENSEVOICE_ASSETS
import dev.aiharness.device.MeetingDeferredDelivery
import dev.aiharness.device.MeetingRecordingService
import dev.aiharness.device.usesSenseVoice
import dev.aiharness.ui.settings.MeetingModelsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Shared labels for foreground notification. */
fun meetingStatus(status:String?)=when(status){
    "recording"->"正在录音";"paused"->"已暂停";"draining"->"正在完成转写";"failed"->"转写失败";"interrupted"->"录音已中断";"error"->"无法开始";"stopped"->"已停止";else->"已绑定转写"
}

/** A recorder view and a chat view share the existing meeting session and navigation entry. */
@Composable
internal fun MeetingChatHost(
    sessionId: String,
    deferred: ChatMeetingDeferredPage,
    delivery: MeetingDeferredDelivery,
    modifier: Modifier = Modifier,
    vm: MeetingModelsViewModel = hiltViewModel(),
    title: String = "",
    onOpenDetails: (() -> Unit)? = null,
    onDownloadModel: (SpeechAssets.ModelPack) -> Unit = {},
    onOpenPrivacy: () -> Unit = {},
    onConfigureSpeech: () -> Unit = {},
    meetingCloudEnabled: Boolean = false,
    onRename: ((String) -> Unit)? = null,
    recorderPet: @Composable (() -> Unit)? = null,
    chat: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val recorder = vm.recorder
    val recording by recorder.state.collectAsStateWithLifecycle()
    val capture by recorder.foregroundCapture.collectAsStateWithLifecycle()
    val registered by delivery.registered.collectAsStateWithLifecycle()
    var binding by remember(sessionId) { mutableStateOf<MeetingBinding?>(null) }
    var route by rememberSaveable(sessionId) { mutableStateOf<String?>(null) }
    var retain by rememberSaveable(sessionId) { mutableStateOf<Boolean?>(null) }
    var inChat by rememberSaveable(sessionId) { mutableStateOf(false) }
    var confirmDiscard by remember(sessionId) { mutableStateOf(false) }
    var message by remember(sessionId) { mutableStateOf<Int?>(null) }
    val current = recording.takeIf { it.sessionId == sessionId }
    val otherActive = recording.sessionId != sessionId && recording.status in setOf("recording", "paused", "draining")
    var visit by remember(sessionId) { mutableStateOf<Any?>(null) }
    LifecycleResumeEffect(sessionId) {
        visit = Any()
        onPauseOrDispose { visit = null }
    }
    LaunchedEffect(sessionId, otherActive) {
        if (!otherActive && sessionId.isNotBlank()) recorder.observe(sessionId)
    }
    LaunchedEffect(sessionId, current?.status, current?.pending, current?.transcript, visit) {
        binding = withContext(Dispatchers.IO) {
            val meta = if (sessionId.isNotBlank() && recorder.files.exists(sessionId)) recorder.files.meta(sessionId) else null
            MeetingBinding(meta, meta != null && recorder.files.hasWorkspaceMeeting(sessionId))
        }
    }
    val loaded = binding
    if (loaded == null) {
        recorderPet?.let { content ->
            Box(modifier.fillMaxSize().padding(Tokens.spaceLg), contentAlignment = Alignment.BottomEnd) { content() }
        }
        return
    }
    val meta = loaded.metadata
    BackHandler(enabled = meta != null && inChat) { inChat = false }
    if (meta == null || inChat) {
        Column(modifier.fillMaxSize()) {
            if (meta != null) MeetingButton(stringResource(CoreR.string.s7_meeting_title), AppIcons.Mic,
                { inChat = false }, modifier = Modifier.padding(horizontal = Tokens.spaceLg))
            Box(Modifier.weight(1f)) { chat() }
        }
        return
    }

    val status = current?.status ?: meta["status"]?.jsonPrimitive?.contentOrNull
    val pending = current?.pending ?: 0
    val pinned = status in setOf("recording", "paused", "draining") || pending > 0
    val persistedRoute = when {
        meta.usesSenseVoice() -> "fast"
        meta["local"]?.jsonPrimitive?.booleanOrNull == true -> "local"
        else -> "cloud"
    }
    val selectedRoute = if (pinned) persistedRoute else route ?: persistedRoute
    val useFast = if (pinned) current?.senseVoice ?: (persistedRoute == "fast") else selectedRoute == "fast"
    val useLocal = !useFast && selectedRoute == "local"
    val savedRetain = meta["retain"]?.jsonPrimitive?.booleanOrNull == true
    val keepAudio = if (pinned) savedRetain else retain ?: savedRetain
    var ready by remember(useFast, useLocal, status, visit) { mutableStateOf<Boolean?>(null) }
    var missingSpeakers by remember(useFast, useLocal, status, visit) { mutableStateOf(false) }
    LaunchedEffect(useFast, useLocal, status, visit, meetingCloudEnabled) {
        if (visit != null) {
            if (useFast) {
                ready = recorder.assets.senseVoiceReady(withVad = true)
            } else {
                val (speakersReady, available) = withContext(Dispatchers.IO) {
                    recorder.assets.ready(asr = false) to recorder.available(useLocal)
                }
                missingSpeakers = !speakersReady
                ready = available
            }
        }
    }
    val buttons = meetingRecorderButtons(status, pending, otherActive, ready, useFast)
    fun send(action: String) {
        message = null
        val intent = Intent(context, MeetingRecordingService::class.java).setAction(action).putExtra("id", sessionId)
        if (action == "start") intent.putExtra("local", useLocal).putExtra("retain", keepAudio)
            .putExtra(MEETING_SENSEVOICE, useFast)
        runCatching { ContextCompat.startForegroundService(context, intent) }
            .onFailure { message = CoreR.string.s7_meeting_start_error }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) send("start") else message = CoreR.string.s7_meeting_permission
    }
    val transcript = current?.transcript.orEmpty()
    val canOpenDetails = !pinned && loaded.hasDetails
    val eligible = capture?.takeIf { status == "recording" && it.sessionId == sessionId && it.freshLocalCapture && it.foreground.open }
    val task = registered?.takeIf { it.sessionId == sessionId }
    val error = message?.let { stringResource(it) }
        ?: if (current?.message == MEETING_SENSEVOICE_ASSETS) stringResource(R.string.sensevoice_assets_hint)
            else current?.message.orEmpty()
    MeetingRecorderContent(
        modifier = modifier, title = title, status = status, pending = pending,
        savedOffset = meta["offset"]?.jsonPrimitive?.longOrNull ?: 0L,
        meter = { recorder.meter.collectAsStateWithLifecycle().value?.takeIf { it.sessionId == sessionId } },
        transcript = transcript, buttons = buttons, error = error,
        useFast = useFast, useLocal = useLocal, keepAudio = keepAudio,
        onSelectRoute = { route = it }, onToggleKeepAudio = { retain = !keepAudio },
        onOpenChat = { inChat = true }, onOpenDetails = onOpenDetails, canOpenDetails = canOpenDetails,
        onRename = onRename,
        onDownloadModels = when {
            ready != false -> null
            useFast -> ({ onDownloadModel(SpeechAssets.ModelPack.SENSEVOICE) })
            missingSpeakers -> ({ onDownloadModel(SpeechAssets.ModelPack.SPEAKERS) })
            useLocal -> ({ onDownloadModel(SpeechAssets.ModelPack.ASR) })
            else -> null
        },
        onOpenPrivacy = onOpenPrivacy.takeIf { ready == false && !useFast && !useLocal && !meetingCloudEnabled },
        onConfigureSpeech = onConfigureSpeech.takeIf { ready == false && !useFast && !useLocal && meetingCloudEnabled && !missingSpeakers },
        onRetry = if (ready == true && !otherActive) ({ send("retry") }) else null,
        onDiscard = if (!otherActive) ({ confirmDiscard = true }) else null,
        onPrimary = {
            if (buttons.primary == MeetingRecordAction.PAUSE) recorder.controlMeeting(sessionId, stop = false)
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        },
        onStop = { recorder.controlMeeting(sessionId, stop = true) },
        aboveRecorderControls = recorderPet,
        deferredControls = {
            MeetingDeferredControls(deferred, eligible, task?.segmentCount, alwaysShow = true, showConfirmation = false) {
                if (task != null) deferred.cancel({ delivery.registered.value === task }) {
                    delivery.withdraw(task.source, task.nonce)
                }
            }
        },
    )
    MeetingDeferredConfirmation(deferred)
    if (confirmDiscard) {
        dev.aiharness.core.ui.components.ConfirmationHapticEffect(Unit)
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(CoreR.string.s7_meeting_discard)) },
            text = { Text(stringResource(CoreR.string.s7_meeting_discard_confirm)) },
            confirmButton = { TextButton(enabled = buttons.showQueue && !otherActive, onClick = {
                confirmDiscard = false
                recorder.discard(sessionId)
            }) { Text(stringResource(CoreR.string.s7_meeting_discard)) } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(CoreR.string.common_cancel)) } },
        )
    }
}

private data class MeetingBinding(val metadata: JsonObject?, val hasDetails: Boolean)
