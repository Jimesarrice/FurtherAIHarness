package dev.aiharness.feature.chat

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.session.SessionDraft
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD
import dev.aiharness.core.engine.SpeechInputRoute.CLOUD_REALTIME
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_QWEN
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_SENSEVOICE
import dev.aiharness.core.engine.SpeechInputRoute.LOCAL_STREAMING
import dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE
import dev.aiharness.core.engine.SpeechInputSession.Phase
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppDialog
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

/** Host provides capture and a checked draft append. Only ChatScreen admits a send. */
enum class DictationModelDownload { QWEN_ASR, STREAMING, SENSEVOICE, VAD }

internal fun dictationModelDownload(failure: String?): DictationModelDownload? = when (failure) {
    "asr_assets_not_ready", "finalization_assets_not_ready" -> DictationModelDownload.QWEN_ASR
    "streaming_assets_not_ready", "streaming_vad_model_not_ready" -> DictationModelDownload.STREAMING
    "sensevoice_assets_not_ready" -> DictationModelDownload.SENSEVOICE
    "cloud_assets_not_ready" -> DictationModelDownload.VAD
    else -> null
}

class ChatDictationBinding(
    val source: ChatDictationSource,
    val isCurrentPage: () -> Boolean,
    val hostLifecycle: Lifecycle?,
    val defaultRoute: SpeechInputRoute = SYSTEM_ON_DEVICE,
    val autoSend: Boolean = false,
    val streamingOnly: Boolean = false,
    val appendForSend: ((String, String, () -> Boolean, (RecordingDraftResult, SessionDraft?) -> Unit) -> Unit)? = null,
    val fallbackRoute: SpeechInputRoute = SYSTEM_ON_DEVICE,
    val onModelDownload: ((DictationModelDownload) -> Unit)? = null,
    val append: (String, String, () -> Boolean, (RecordingDraftResult) -> Unit) -> Unit,
) {
    constructor(source: ChatDictationSource, isCurrentPage: () -> Boolean,
        append: (String, String, () -> Boolean, (RecordingDraftResult) -> Unit) -> Unit,
    ) : this(source, isCurrentPage, null, append = append)
}

@Composable
fun ChatDictationComposer(
    sessionId: String,
    binding: ChatDictationBinding,
    readyDraftRevision: String?,
    modifier: Modifier = Modifier,
    onAutoSend: ((SessionDraft) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val controller = remember(lifecycle, sessionId, binding.source) {
        ChatDictationController(binding.source, scope, binding.defaultRoute)
    }
    LaunchedEffect(controller, binding.defaultRoute) { controller.updateDefault(binding.defaultRoute) }
    val state by controller.state.collectAsStateWithLifecycle()
    val captureBusy by controller.captureBusy.collectAsStateWithLifecycle()
    var holding by remember(controller) { mutableStateOf(false) }
    var swipedAway by remember(controller) { mutableStateOf(false) }
    val currentAutoSend by rememberUpdatedState(binding.autoSend)
    val sender by rememberUpdatedState(onAutoSend)
    val autoAppend = binding.appendForSend
    LaunchedEffect(controller, state.phase, captureBusy, holding) {
        if (!currentAutoSend || sender == null || autoAppend == null) return@LaunchedEffect
        controller.autoSendToDraft { final, isCurrent, done ->
            val revision = readyDraftRevision
            if (revision == null) done(RecordingDraftResult.CONFLICT)
            else autoAppend(final, revision, { currentAutoSend && isCurrent() }) { result, saved ->
                try {
                    if (result == RecordingDraftResult.SAVED && saved != null && currentAutoSend && isCurrent()) {
                        sender?.invoke(saved)
                    }
                } finally {
                    done(result)
                }
            }
        }
    }
    val cloudEnabled = binding.source.cloudSource?.enabled?.collectAsState()?.value == true
    fun isActive() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && binding.isCurrentPage()
    fun isCloudActive() = isActive() && (binding.hostLifecycle ?: lifecycle).currentState == Lifecycle.State.RESUMED
    LaunchedEffect(controller, binding.source.cloudSource) {
        binding.source.cloudSource?.enabled?.collect { if (!it) controller.invalidateSentenceCloud() }
    }
    DisposableEffect(lifecycle, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) controller.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.cancel()
        }
    }
    val host = binding.hostLifecycle
    DisposableEffect(host, lifecycle, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) controller.invalidateCloud()
        }
        if (host !== lifecycle) host?.addObserver(observer)
        onDispose { if (host !== lifecycle) host?.removeObserver(observer) }
    }
    if (binding.source.cloudSource != null) {
        BackHandler(enabled = cloudEnabled && state.route == CLOUD &&
            (state.phase != Phase.IDLE || binding.defaultRoute != CLOUD)) { controller.invalidateCloud() }
    }
    state.cloudProposal?.takeIf { cloudEnabled }?.let { proposal ->
        AppDialog(
            title = stringResource(R.string.chat_dictation_cloud_consent_title),
            text = stringResource(
                if (proposal.isOperation) R.string.chat_dictation_cloud_operation else R.string.chat_dictation_cloud_model,
                proposal.provider, proposal.modelOrOperation, proposal.origin,
            ) + "\n\n" + stringResource(if (state.autoSendArmed) R.string.chat_dictation_cloud_consent_auto_send
                else R.string.chat_dictation_cloud_consent_boundary),
            confirmLabel = stringResource(R.string.chat_dictation_cloud_confirm),
            confirm = { controller.confirmCloud(proposal) },
            dismiss = { controller.dismissCloud(proposal) },
        )
    }
    state.realtimeConsent?.let { consent ->
        AppDialog(
            title = stringResource(R.string.chat_dictation_realtime_consent_title),
            text = stringResource(R.string.chat_dictation_realtime_consent, consent.model, consent.origin),
            confirmLabel = stringResource(R.string.chat_dictation_cloud_confirm),
            confirm = { controller.confirmRealtime(consent) },
            dismiss = { controller.declineRealtime(consent) },
        )
    }
    LaunchedEffect(controller, state.fallbackRoute, state.fallbackReason) {
        val route = state.fallbackRoute ?: return@LaunchedEffect
        val reason = state.fallbackReason ?: return@LaunchedEffect
        // Let the notification render before reentering microphone capture on the next frame.
        withFrameNanos { }
        withFrameNanos { }
        if (isCloudActive()) controller.realtimeNoticeShown(route, reason) else controller.cancel()
    }
    val meter = when (state.route) {
        CLOUD -> binding.source.cloudLevel
        CLOUD_REALTIME -> binding.source.realtimeLevel
        else -> binding.source.localLevel
    }
    ChatDictationContent(
        state = state,
        levelMeter = { DictationLevel(meter) },
        streamingOnly = binding.streamingOnly,
        senseVoiceAvailable = binding.source.senseVoiceEngine != null,
        qwenAvailable = binding.source.qwenEngine != null,
        streamingAvailable = (if (binding.streamingOnly) binding.source.streamingOnlySource else binding.source.streamingSource) != null,
        cloudAvailable = cloudEnabled,
        realtimeAvailable = binding.source.realtimeSource != null,
        onSelectRealtime = { if (isCloudActive()) controller.selectRealtime() },
        captureBusy = captureBusy,
        draftReady = readyDraftRevision != null,
        onSelectSystem = { if (isActive()) controller.selectSystem() },
        onSelectSenseVoice = { if (isActive()) controller.selectSenseVoice() },
        onSelectQwen = { if (isActive()) controller.selectQwen() },
        onSelectStreaming = { if (isActive()) controller.selectStreaming() },
        onSelectCloud = { if (isCloudActive()) controller.selectCloud() },
        onStart = { route ->
            if (route == CLOUD) controller.start(route, sessionId, autoSend = currentAutoSend, isCurrentPage = ::isCloudActive)
            else if (route == CLOUD_REALTIME) controller.start(route, sessionId, streamingOnly = binding.streamingOnly,
                fallback = binding.fallbackRoute, isCurrentPage = ::isCloudActive)
            else controller.start(route, autoSend = currentAutoSend, streamingOnly = binding.streamingOnly, isCurrentPage = ::isActive)
        },
        holding = holding,
        swipedAway = swipedAway,
        onHoldStart = {
            controller.startHold(state.route, currentAutoSend, binding.streamingOnly, ::isActive).also { holding = it; swipedAway = false }
        },
        onHoldSwipe = { swipedAway = it },
        onHoldFinish = { discard ->
            controller.finishHold(discard || !isActive())
            holding = false
            swipedAway = false
        },
        onStop = { if (isActive()) controller.stop() },
        onCancel = controller::cancel,
        onAdd = {
            if (readyDraftRevision != null && isActive()) controller.addToDraft { final, isThisAppend, done ->
                binding.append(final, readyDraftRevision, { isActive() && isThisAppend() }, done)
            }
        },
        modifier = modifier,
    )
}

/** Pure content: no lifecycle, microphone, navigation or persistence. */
@Composable
private fun ChatDictationContent(
    state: ChatDictationState,
    levelMeter: @Composable () -> Unit,
    streamingOnly: Boolean,
    senseVoiceAvailable: Boolean,
    qwenAvailable: Boolean,
    streamingAvailable: Boolean,
    cloudAvailable: Boolean,
    realtimeAvailable: Boolean,
    onSelectRealtime: () -> Unit,
    captureBusy: Boolean,
    draftReady: Boolean,
    onSelectSystem: () -> Unit,
    onSelectSenseVoice: () -> Unit,
    onSelectQwen: () -> Unit,
    onSelectStreaming: () -> Unit,
    onSelectCloud: () -> Unit,
    onStart: (SpeechInputRoute) -> Unit,
    holding: Boolean,
    swipedAway: Boolean,
    onHoldStart: () -> Boolean,
    onHoldSwipe: (Boolean) -> Unit,
    onHoldFinish: (Boolean) -> Unit,
    onStop: () -> Unit,
    onCancel: () -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val idle = state.phase == Phase.IDLE
    val senseVoice = state.route == LOCAL_SENSEVOICE
    val localQwen = state.route == LOCAL_QWEN
    val streaming = state.route == LOCAL_STREAMING
    val cloud = state.route == CLOUD
    val realtime = state.route == CLOUD_REALTIME
    val listening = state.phase == Phase.LISTENING
    val active = listening || state.phase == Phase.STOPPING
    val scroll = key(state.route, idle) { rememberScrollState() }
    Column(
        modifier = modifier.fillMaxWidth().heightIn(max = Tokens.spaceLg * 10)
            .verticalScroll(scroll).padding(horizontal = Tokens.spaceSm),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
    ) {
        // Keep this pointer node mounted through the IDLE -> LISTENING transition.
        if (holding || idle && !cloud && !realtime && !senseVoice && !captureBusy &&
            (!localQwen || qwenAvailable) && (!streaming || streamingAvailable)
        ) {
            HoldToDictate(holding, swipedAway, onHoldStart, onHoldSwipe, onHoldFinish)
        }
        if (idle) {
            if (captureBusy) Text(stringResource(R.string.chat_dictation_cleanup), style = AppType.Footnote)
            if (realtime) {
                Text(stringResource(R.string.chat_dictation_realtime_route), style = AppType.Headline)
                DictationAction(R.string.chat_dictation_realtime_start, "start-realtime", enabled = !captureBusy) { onStart(CLOUD_REALTIME) }
            } else if (cloud) {
                Text(stringResource(R.string.chat_dictation_cloud_route), style = AppType.Headline)
                Text(stringResource(R.string.chat_dictation_cloud_hint), style = AppType.Subhead)
                if (!cloudAvailable) Text(stringResource(R.string.chat_dictation_cloud_disabled), style = AppType.Footnote)
                DictationAction(R.string.chat_dictation_cloud_start, "start-cloud", enabled = cloudAvailable && !captureBusy) { onStart(CLOUD) }
                DictationAction(R.string.chat_dictation_back, "cancel", onClick = onCancel)
            } else if (streaming) {
                GroupedSection(header = stringResource(R.string.chat_dictation_streaming_route)) {
                    row {
                        Text(stringResource(if (streamingOnly) R.string.chat_dictation_streaming_only_hint
                            else R.string.chat_dictation_streaming_hint),
                            Modifier.padding(Tokens.spaceSm), style = AppType.Subhead)
                    }
                    row {
                        AppButton(stringResource(R.string.chat_dictation_streaming_start), { onStart(LOCAL_STREAMING) },
                            AppButtonStyle.Tinted, Modifier.fillMaxWidth(), enabled = streamingAvailable && !captureBusy,
                            tag = "chat-dictation-start-streaming")
                    }
                }
                DictationAction(R.string.chat_dictation_back, "cancel", onClick = onCancel)
            } else if (senseVoice) {
                Text(stringResource(R.string.chat_dictation_sensevoice_select), style = AppType.Headline)
                Text(stringResource(R.string.chat_dictation_sensevoice_hint), style = AppType.Subhead)
                DictationAction(R.string.chat_dictation_sensevoice_start, "start-sensevoice", enabled = senseVoiceAvailable && !captureBusy) { onStart(LOCAL_SENSEVOICE) }
                DictationAction(R.string.chat_dictation_back, "cancel", onClick = onCancel)
            } else if (localQwen) {
                Text(stringResource(R.string.chat_dictation_qwen_route), style = AppType.Headline)
                Text(stringResource(R.string.chat_dictation_qwen_rerecord), style = AppType.Subhead)
                DictationAction(R.string.chat_dictation_qwen_start, "start-qwen", enabled = qwenAvailable && !captureBusy) { onStart(LOCAL_QWEN) }
                DictationAction(R.string.chat_dictation_back, "cancel", onClick = onCancel)
            } else {
                DictationAction(R.string.chat_dictation_start, "start", enabled = !captureBusy) { onStart(SYSTEM_ON_DEVICE) }
                Text(stringResource(R.string.chat_dictation_system_hint), style = AppType.Footnote)
                if (qwenAvailable) Text(stringResource(R.string.chat_dictation_qwen_hint), style = AppType.Footnote)
            }
            if (state.route != SYSTEM_ON_DEVICE) {
                DictationAction(R.string.chat_dictation_select_system, "select-system", onClick = onSelectSystem)
            }
            DictationRouteChoices(qwenAvailable && !localQwen, streamingAvailable && !streaming,
                cloudAvailable && !cloud, senseVoiceAvailable && !senseVoice,
                onSelectQwen, onSelectStreaming, onSelectCloud, onSelectSenseVoice)
            if (realtimeAvailable && !realtime) DictationAction(R.string.chat_dictation_realtime_route,
                "select-realtime", onClick = onSelectRealtime)
        } else {
            Text(stringResource(dictationRouteLabel(state.route, state.fallbackStreamingOnly)), style = AppType.Headline)
            if (realtime || state.fallbackRoute != null) {
                val seconds = state.elapsedMs / 1000
                Text(stringResource(R.string.chat_dictation_realtime_elapsed, seconds / 60, seconds % 60), style = AppType.Footnote)
            }
            state.fallbackReason?.let { reason ->
                val why = stringResource(failureLabel(reason, CLOUD_REALTIME))
                val local = state.fallbackRoute
                val notice = if (local == null) {
                    stringResource(R.string.chat_dictation_realtime_fallback_unavailable, why)
                } else {
                    stringResource(
                        if (state.fallbackPreferredUnavailable) R.string.chat_dictation_realtime_fallback_system
                        else R.string.chat_dictation_realtime_fallback,
                        why, stringResource(dictationRouteLabel(local, state.fallbackStreamingOnly)),
                    )
                }
                Text(notice, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = AppType.Subhead)
            }
            if (active) {
                val status = when {
                    (cloud || realtime) && state.cloudAwaitingConsent -> R.string.chat_dictation_cloud_checking
                    cloud -> R.string.chat_dictation_cloud_active
                    realtime -> R.string.chat_dictation_realtime_active
                    streaming && listening && state.preparing -> R.string.chat_dictation_streaming_preparing
                    streaming && listening -> R.string.chat_dictation_streaming_active
                    streaming -> R.string.chat_dictation_streaming_waiting
                    localQwen && listening -> R.string.chat_dictation_qwen_listening
                    localQwen -> R.string.chat_dictation_qwen_waiting
                    listening -> R.string.chat_dictation_listening
                    else -> R.string.chat_dictation_waiting
                }
                Text(stringResource(status), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = AppType.Subhead)
                if (listening && !state.cloudAwaitingConsent && !state.preparing) levelMeter()
            }
            if (state.partial.isNotBlank()) {
                Text(stringResource(if (streaming) R.string.chat_dictation_streaming_preview else R.string.chat_dictation_partial),
                    style = AppType.Footnote)
                Text(state.partial, style = AppType.Body)
            }
            state.failure?.let { failure ->
                if (failure != "realtime_fallback_unavailable") {
                    Text(stringResource(failureLabel(failure, state.route)), style = AppType.Subhead, color = MaterialTheme.colorScheme.error)
                }
                if (!cloud || state.final.isNotBlank()) {
                    Text(stringResource(if (state.final.isNotBlank()) R.string.chat_dictation_kept_final else R.string.chat_dictation_dropped_partial), style = AppType.Footnote)
                }
            }
            if (state.final.isNotBlank()) {
                Text(stringResource(R.string.chat_dictation_final), style = AppType.Subhead)
                if (state.realtimeFinal.isNotBlank()) {
                    Text(stringResource(R.string.chat_dictation_realtime_route), style = AppType.Footnote)
                    Text(state.realtimeFinal, style = AppType.Body)
                    val local = state.final.removePrefix(state.realtimeFinal).trimStart()
                    if (local.isNotEmpty()) Text(local, style = AppType.Body)
                } else Text(state.final, style = AppType.Body)
            }
            if (state.saving) Text(stringResource(R.string.chat_dictation_saving), style = AppType.Subhead)
            val draftError = when (state.draftResult) {
                RecordingDraftResult.CONFLICT -> R.string.chat_dictation_draft_conflict
                RecordingDraftResult.FAILED -> R.string.chat_dictation_save_failed
                else -> null
            }
            draftError?.let { Text(stringResource(it), style = AppType.Subhead, color = MaterialTheme.colorScheme.error) }
            if (listening && !state.cloudAwaitingConsent) DictationAction(R.string.chat_dictation_stop, "stop", onClick = onStop)
            if (state.canAdd && !holding) {
                if (!draftReady) Text(stringResource(R.string.chat_dictation_draft_wait), style = AppType.Footnote)
                DictationAction(R.string.chat_dictation_add, "add", enabled = draftReady, onClick = onAdd)
            }
            if (state.route == SYSTEM_ON_DEVICE && state.phase == Phase.FAILED && state.final.isBlank()) {
                DictationRouteChoices(qwenAvailable, streamingAvailable, cloudAvailable, senseVoiceAvailable,
                    onSelectQwen, onSelectStreaming, onSelectCloud, onSelectSenseVoice)
            }
            DictationAction(if (active) R.string.chat_dictation_cancel else R.string.chat_dictation_discard,
                "cancel", enabled = !state.saving, onClick = onCancel)
        }

    }
}

@Composable
private fun HoldToDictate(
    holding: Boolean,
    swipedAway: Boolean,
    onStart: () -> Boolean,
    onSwipe: (Boolean) -> Unit,
    onFinish: (Boolean) -> Unit,
) {
    val start by rememberUpdatedState(onStart)
    val swipe by rememberUpdatedState(onSwipe)
    val finish by rememberUpdatedState(onFinish)
    Text(
        stringResource(when {
            swipedAway -> R.string.chat_dictation_hold_discard
            holding -> R.string.chat_dictation_hold_release
            else -> R.string.chat_dictation_hold
        }),
        modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)
            .testTag("chat-dictation-hold")
            .semantics { liveRegion = LiveRegionMode.Polite }
            .pointerInput(Unit) {
                var ownsCapture = false
                var vertical = 0f
                val threshold = 56.dp.toPx()
                fun end(discard: Boolean) {
                    if (!ownsCapture) return
                    ownsCapture = false
                    finish(discard)
                }
                try {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { vertical = 0f; ownsCapture = start() },
                        onDrag = { _, delta ->
                            vertical += delta.y
                            if (ownsCapture) swipe(vertical <= -threshold)
                        },
                        onDragEnd = { end(vertical <= -threshold) },
                        onDragCancel = { end(true) },
                    )
                } finally {
                    end(true)
                }
            }.padding(Tokens.spaceSm),
        style = AppType.Subhead,
        color = if (swipedAway) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun DictationRouteChoices(
    qwen: Boolean, streaming: Boolean, cloud: Boolean, senseVoice: Boolean,
    onQwen: () -> Unit, onStreaming: () -> Unit, onCloud: () -> Unit, onSenseVoice: () -> Unit,
) {
    if (!qwen && !streaming && !cloud && !senseVoice) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
        if (qwen) DictationAction(R.string.chat_dictation_qwen_select, "select-qwen", onClick = onQwen)
        if (streaming) DictationAction(R.string.chat_dictation_streaming_select, "select-streaming", onClick = onStreaming)
        if (senseVoice) DictationAction(R.string.chat_dictation_sensevoice_select, "select-sensevoice", onClick = onSenseVoice)
        if (cloud) DictationAction(R.string.chat_dictation_cloud_route, "select-cloud", onClick = onCloud)
    }
}

@Composable
private fun DictationAction(@StringRes label: Int, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.testTag("chat-dictation-$tag")) {
        Text(stringResource(label), style = AppType.Subhead)
    }
}

@StringRes
private fun dictationRouteLabel(route: SpeechInputRoute, streamingOnly: Boolean = false): Int = when (route) {
    CLOUD -> R.string.chat_dictation_cloud_route
    CLOUD_REALTIME -> R.string.chat_dictation_realtime_route
    LOCAL_STREAMING -> if (streamingOnly) R.string.chat_dictation_streaming_only_route else R.string.chat_dictation_streaming_route
    LOCAL_SENSEVOICE -> R.string.chat_dictation_sensevoice_actual
    LOCAL_QWEN -> R.string.chat_dictation_qwen_route
    SYSTEM_ON_DEVICE -> R.string.chat_dictation_route
}

@StringRes
internal fun failureLabel(code: String, route: SpeechInputRoute): Int = when (code) {
    "on_device_recognition_unavailable", "unsupported_android_version" -> R.string.chat_dictation_unavailable
    "record_audio_permission_missing", "record_audio_permission_denied" -> R.string.chat_dictation_permission
    "recognizer_busy", "microphone_busy" -> R.string.chat_dictation_busy
    "no_speech_recognized", "empty_recognition_result", "empty_pcm", "empty_result", "repetitive_result" -> R.string.chat_dictation_no_result
    "recognition_language_unavailable" -> R.string.chat_dictation_language
    "recognition_finalization_timeout" -> R.string.chat_dictation_timeout
    "realtime_billing_required" -> R.string.chat_dictation_realtime_billing
    "realtime_key_missing" -> R.string.chat_dictation_realtime_key
    "realtime_workspace_missing" -> R.string.chat_dictation_realtime_workspace
    "realtime_total_limit" -> R.string.chat_dictation_realtime_total
    "realtime_time_limit" -> R.string.chat_dictation_realtime_limit
    "realtime_stopped" -> R.string.chat_dictation_realtime_stopped
    "realtime_consent_declined" -> R.string.chat_dictation_realtime_declined
    "realtime_network_error" -> R.string.chat_dictation_realtime_network
    "realtime_service_error" -> R.string.chat_dictation_realtime_service
    "realtime_interrupted" -> R.string.chat_dictation_realtime_interrupted
    "realtime_recipient_changed" -> R.string.chat_dictation_cloud_changed
    "cloud_recipient_unavailable" -> R.string.chat_dictation_cloud_unavailable
    "cloud_recipient_changed" -> R.string.chat_dictation_cloud_changed
    "cloud_stopped" -> R.string.chat_dictation_cloud_stopped
    "cloud_backpressure" -> R.string.chat_dictation_cloud_backpressure
    "cloud_utterance_too_long" -> R.string.chat_dictation_cloud_utterance_limit
    "cloud_session_limit", "cloud_result_invalid" -> R.string.chat_dictation_cloud_session_limit
    "cloud_assets_not_ready" -> R.string.chat_dictation_cloud_assets
    "cloud_assets_busy", "cloud_inference_busy" -> R.string.chat_dictation_cloud_busy
    "cloud_capture_failed", "cloud_discontinuity" -> R.string.chat_dictation_cloud_capture_failed
    "cloud_request_failed" -> R.string.chat_dictation_cloud_request_failed
    "recognition_route_invalid" -> R.string.chat_dictation_wrong_route
    "streaming_assets_not_ready", "streaming_vad_model_not_ready" -> R.string.chat_dictation_streaming_assets
    "finalization_assets_not_ready" -> R.string.chat_dictation_streaming_qwen_assets
    "streaming_native_unavailable" -> R.string.chat_dictation_streaming_native_unavailable
    "streaming_zipformer_init_failed" -> R.string.chat_dictation_streaming_zipformer_init_failed
    "streaming_silero_init_failed" -> R.string.chat_dictation_streaming_silero_init_failed
    "streaming_assets_busy" -> R.string.chat_dictation_streaming_assets_busy
    "sensevoice_assets_not_ready" -> R.string.chat_dictation_sensevoice_assets
    "asr_assets_not_ready" -> R.string.chat_dictation_qwen_assets
    "capture_timeout" -> if (route == LOCAL_SENSEVOICE) R.string.chat_dictation_sensevoice_limit else R.string.chat_dictation_qwen_capture_timeout
    "capture_failed" -> R.string.chat_dictation_qwen_capture_failed
    "local_inference_busy", "streaming_local_inference_busy", "finalization_local_inference_busy" -> R.string.chat_dictation_qwen_inference_busy
    "decode_failed", "invalid_pcm_format", "pcm_too_long" -> if (route == LOCAL_SENSEVOICE) R.string.chat_dictation_sensevoice_failed else R.string.chat_dictation_qwen_decode_failed
    else -> when (route) {
        CLOUD, CLOUD_REALTIME -> R.string.chat_dictation_cloud_failed
        LOCAL_SENSEVOICE -> R.string.chat_dictation_sensevoice_failed
        LOCAL_QWEN -> R.string.chat_dictation_qwen_failed
        LOCAL_STREAMING -> when {
            code.startsWith("streaming_only_finalization_") -> R.string.chat_dictation_streaming_only_finalization_failed
            code.startsWith("finalization_") -> R.string.chat_dictation_streaming_qwen_finalization_failed
            else -> R.string.chat_dictation_streaming_failed
        }
        SYSTEM_ON_DEVICE -> R.string.chat_dictation_failed
    }
}
