package dev.aiharness.feature.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.core.engine.SpeechInputSession.Phase
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.delay

/** Routes that can be held down: every on-device route. Cloud routes fall back to the local default. */
internal fun holdRoute(binding: ChatDictationBinding): SpeechInputRoute {
    val source = binding.source
    fun usable(route: SpeechInputRoute) = when (route) {
        SpeechInputRoute.SYSTEM_ON_DEVICE -> true
        SpeechInputRoute.LOCAL_QWEN -> source.qwenEngine != null
        SpeechInputRoute.LOCAL_SENSEVOICE -> source.senseVoiceEngine != null
        SpeechInputRoute.LOCAL_STREAMING ->
            (if (binding.streamingOnly) source.streamingOnlySource else source.streamingSource) != null
        SpeechInputRoute.CLOUD, SpeechInputRoute.CLOUD_REALTIME -> false
    }
    return listOf(binding.defaultRoute, binding.fallbackRoute).firstOrNull(::usable) ?: SpeechInputRoute.SYSTEM_ON_DEVICE
}

/** UI state for press-and-hold voice input shared by the mic button and the panel above the input. */
@Stable
internal class ChatVoiceInput internal constructor(
    internal val controller: ChatDictationController,
    internal val route: SpeechInputRoute,
    internal val level: kotlinx.coroutines.flow.StateFlow<Float>,
    internal val streamingOnly: Boolean,
) {
    var holding by mutableStateOf(false)
    var swipedAway by mutableStateOf(false)
    var hint by mutableStateOf(false)
    var permissionDenied by mutableStateOf(false)
}

@Composable
internal fun rememberChatVoiceInput(sessionKey: String, binding: ChatDictationBinding): ChatVoiceInput {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val route = holdRoute(binding)
    val voice = remember(lifecycle, sessionKey, binding.source, route, binding.streamingOnly) {
        ChatVoiceInput(ChatDictationController(binding.source, scope, route), route, binding.source.localLevel, binding.streamingOnly)
    }
    DisposableEffect(lifecycle, voice) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                voice.holding = false
                voice.controller.cancel()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            voice.controller.cancel()
        }
    }
    return voice
}

/**
 * Delivers the recognised text once, then resets the controller.
 * A failure stays visible briefly so the user knows why nothing was inserted.
 */
@Composable
internal fun ChatVoiceResults(voice: ChatVoiceInput, onResult: (String) -> Unit) {
    val state by voice.controller.state.collectAsStateWithLifecycle()
    val deliver by rememberUpdatedState(onResult)
    LaunchedEffect(voice, state.phase, state.final, state.failure, voice.holding) {
        if (voice.holding) return@LaunchedEffect
        val text = state.final.trim()
        when {
            state.phase == Phase.COMPLETED && text.isNotEmpty() -> { deliver(text); voice.controller.cancel() }
            state.phase == Phase.FAILED && text.isNotEmpty() -> { deliver(text); voice.controller.cancel() }
            state.phase == Phase.FAILED || state.phase == Phase.COMPLETED -> { delay(2_500); voice.controller.cancel() }
            else -> Unit
        }
    }
    LaunchedEffect(voice.hint) { if (voice.hint) { delay(1_500); voice.hint = false } }
}

/** Mic button: hold to talk, release to insert, slide up to cancel. A tap shows a short hint. */
@Composable
internal fun ChatVoiceButton(voice: ChatVoiceInput, enabled: Boolean, isCurrentPage: () -> Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by voice.controller.state.collectAsStateWithLifecycle()
    val busy by voice.controller.captureBusy.collectAsStateWithLifecycle()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        voice.permissionDenied = !granted
    }
    val current by rememberUpdatedState(isCurrentPage)
    val canStart = enabled && state.phase == Phase.IDLE && !busy
    val start by rememberUpdatedState {
        if (!canStart) false
        else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
            false
        } else {
            voice.permissionDenied = false
            voice.controller.startHold(voice.route, autoSend = false, streamingOnly = voice.streamingOnly) {
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && current()
            }.also { started ->
                voice.holding = started
                voice.swipedAway = false
                if (started) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            }
        }
    }
    val label = stringResource(R.string.chat_voice_button)
    val active = voice.holding
    Surface(
        modifier = modifier.size(40.dp).testTag("chat-voice-button").semantics { contentDescription = label }
            .pointerInput(voice) {
                val threshold = 56.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var released = false
                    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        waitForUpOrCancellation()
                        released = true
                    }
                    if (released) { voice.hint = true; return@awaitEachGesture }
                    if (!start()) return@awaitEachGesture
                    var discard = true
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            val away = change.position.y - down.position.y <= -threshold
                            voice.swipedAway = away
                            if (!change.pressed) { discard = away; break }
                            change.consume()
                        }
                    } finally {
                        voice.holding = false
                        voice.swipedAway = false
                        voice.controller.finishHold(discard)
                    }
                }
            },
        shape = CircleShape,
        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(AppIcons.Mic, contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}

/** Shown above the text field while recording, recognising, or after a failure. Hidden otherwise. */
@Composable
internal fun ChatVoicePanel(
    voice: ChatVoiceInput,
    modifier: Modifier = Modifier,
    onModelDownload: ((DictationModelDownload) -> Unit)? = null,
) {
    val state by voice.controller.state.collectAsStateWithLifecycle()
    val recording = voice.holding
    val recognising = !recording && (state.phase == Phase.LISTENING || state.phase == Phase.STOPPING)
    val failed = !recording && state.phase == Phase.FAILED && state.final.isBlank()
    val emptyResult = !recording && state.phase == Phase.COMPLETED && state.final.isBlank()
    if (!recording && !recognising && !failed && !emptyResult && !voice.hint && !voice.permissionDenied) return
    Surface(
        modifier = modifier.fillMaxWidth().padding(top = Tokens.spaceSm, end = Tokens.spaceSm),
        shape = RoundedCornerShape(16.dp),
        color = if (voice.swipedAway) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(
            Modifier.padding(horizontal = Tokens.spaceMd, vertical = Tokens.spaceSm).semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
        ) {
            when {
                recording -> {
                    val status = when {
                        voice.swipedAway -> R.string.chat_voice_release_cancel
                        state.preparing -> R.string.chat_voice_preparing
                        else -> R.string.chat_voice_release_insert
                    }
                    Text(stringResource(status), style = MaterialTheme.typography.labelLarge)
                    if (!state.preparing && !voice.swipedAway) DictationLevel(voice.level)
                    if (state.partial.isNotBlank()) Text(state.partial, style = MaterialTheme.typography.bodyMedium)
                }
                recognising -> androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.chat_voice_recognising), style = MaterialTheme.typography.labelLarge)
                }
                voice.permissionDenied -> Text(stringResource(R.string.chat_dictation_permission), color = MaterialTheme.colorScheme.error)
                failed -> {
                    Text(stringResource(failureLabel(state.failure.orEmpty(), state.route)), color = MaterialTheme.colorScheme.error)
                    val target = dictationModelDownload(state.failure)
                    if (target != null && onModelDownload != null) {
                        androidx.compose.material3.OutlinedButton(onClick = { onModelDownload(target) }) {
                            Text(stringResource(dev.aiharness.core.ui.R.string.s7_model_downloads))
                        }
                    }
                }
                emptyResult -> Text(stringResource(R.string.chat_dictation_no_result), color = MaterialTheme.colorScheme.error)
                else -> Text(stringResource(R.string.chat_voice_hint), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** Appends recognised speech to whatever the user already typed. */
internal fun appendVoiceText(current: String, spoken: String): String {
    if (current.isBlank()) return spoken
    val first = spoken.firstOrNull() ?: return current
    val last = current.last()
    fun han(c: Char) = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN
    // Chinese needs no separator; Latin words get one space unless the draft already ends with one.
    return if (last.isWhitespace() || !last.isLetterOrDigit() || han(last) || han(first)) current + spoken else "$current $spoken"
}
