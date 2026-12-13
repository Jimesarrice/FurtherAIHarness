package dev.aiharness.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.aiharness.core.ui.components.performLightHaptic
import dev.aiharness.feature.chat.ChatActivity
import dev.aiharness.feature.chat.ChatRunEnd
import dev.aiharness.feature.chat.DeepyStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun ChatActivityHaptics(activity: StateFlow<Map<String, ChatActivity>>) {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(activity, view, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var previous = activity.value
            activity.collect { next ->
                val started = next.any { (id, chat) ->
                    chat.runCount > (previous[id]?.runCount ?: 0L)
                }
                val replyEnded = next.any { (id, chat) ->
                    val end = chat.lastRunEnd
                    end != null && end != previous[id]?.lastRunEnd &&
                        (end.outcome == ChatRunEnd.Outcome.COMPLETE || end.outcome == ChatRunEnd.Outcome.INCOMPLETE)
                }
                previous = next
                if (started || replyEnded) performLightHaptic(view)
            }
        }
    }
}

internal fun deepyActivity(activity: Map<String, ChatActivity>, sessionId: String?): ChatActivity? {
    val current = sessionId?.let(activity::get)
    if (current?.awaitingApproval == true || current?.running == true) return current
    return activity.values.firstOrNull { it.awaitingApproval }
        ?: activity.values.firstOrNull { it.running }
        ?: if (sessionId != null) current else activity.values.maxByOrNull { it.lastRunEnd?.finishedAtNanos ?: Long.MIN_VALUE }
}

@Composable
internal fun rememberDeepyStatus(activity: ChatActivity?, concurrencyPending: Boolean): DeepyStatus {
    if (concurrencyPending || activity?.awaitingApproval == true) return DeepyStatus.WAITING
    if (activity?.running == true) return DeepyStatus.WORKING
    val end = activity?.lastRunEnd
    return when (end?.outcome) {
        ChatRunEnd.Outcome.ERROR -> DeepyStatus.ERROR
        ChatRunEnd.Outcome.COMPLETE -> {
            val remaining = remember(end) {
                (COMPLETE_NANOS - (System.nanoTime() - end.finishedAtNanos)).coerceAtLeast(0L)
            }
            var showing by remember(end) { mutableStateOf(remaining > 0L) }
            LaunchedEffect(end) {
                if (remaining > 0L) delay((remaining + 999_999L) / 1_000_000L)
                showing = false
            }
            if (showing) DeepyStatus.COMPLETE else DeepyStatus.IDLE
        }
        else -> DeepyStatus.IDLE
    }
}

private const val COMPLETE_NANOS = 8_000_000_000L
