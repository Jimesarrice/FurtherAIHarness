package dev.aiharness.feature.chat

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.aiharness.core.session.SessionStatistics
import java.text.NumberFormat
import java.util.Locale

/** Compact token count, with a focusable, outside-dismissible detail popup. */
@Composable
fun SessionStatisticsAction(stats: SessionStatistics, running: Boolean = false, sessionId: String? = null) {
    var expanded by remember(sessionId) { mutableStateOf(false) }
    val compact = if (stats.measuredRequests > 0) compactTokenCount(stats.totalTokens) else "—"
    val description = stringResource(R.string.s7_chat_stats_button, compact)
    Box {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { expanded = true },
                modifier = Modifier.testTag("chat-token-statistics").semantics { contentDescription = description },
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                Text(compact, Modifier.widthIn(max = 96.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            VerticalDivider(
                modifier = Modifier.height(16.dp).testTag("chat-token-action-divider"),
                color = MaterialTheme.colorScheme.outline,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.width(304.dp)) {
            Column(
                Modifier.fillMaxWidth().testTag("chat-token-details")
                    .pointerInput(Unit) { detectTapGestures { expanded = false } }
                    .semantics {
                        dismiss {
                            expanded = false
                            true
                        }
                    }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatisticsDetails(stats, running)
            }
        }
    }
}

internal fun compactTokenCount(tokens: Long, locale: Locale = Locale.getDefault()): String {
    val (scale, unit) = when {
        tokens >= 1_000_000_000 -> 1_000_000_000.0 to "B"
        tokens >= 1_000_000 -> 1_000_000.0 to "M"
        tokens >= 1_000 -> 1_000.0 to "k"
        else -> return tokens.toString()
    }
    return NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }.format(tokens / scale) + unit
}

@Composable
private fun StatisticsDetails(stats: SessionStatistics, running: Boolean) {
    val unavailable = stringResource(R.string.s7_chat_stats_unavailable)
    val format = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }
    fun number(v: Double?, unit: String) = v?.let { "${format.format(it)} $unit" } ?: unavailable
    val percent = NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 }
    val cache = stats.cacheHitRate?.let(percent::format) ?: unavailable
    Text(
        stringResource(if (running) R.string.s7_chat_stats_running else R.string.s7_chat_stats_title),
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
    )
    StatisticsDivider()
    Text(stringResource(R.string.s7_chat_stats_requests, stats.rounds, stats.requests))
    StatisticsDivider()
    Text(stringResource(R.string.s7_chat_stats_usage, if (stats.measuredRequests > 0) format.format(stats.totalTokens) else unavailable, cache))
    StatisticsDivider()
    Text(stringResource(R.string.s7_chat_stats_perf, number(stats.averageFirstTokenMs?.div(1000), stringResource(R.string.s7_chat_stats_seconds)),
        number(stats.averageTokensPerSecond, "tok/s")))
    StatisticsDivider()
    val used = stats.contextUsed
    Text(if (used != null && stats.contextLimit > 0) {
        stringResource(if (stats.contextEstimated) R.string.s7_chat_stats_context_estimate else R.string.s7_chat_stats_context,
            used, stats.contextLimit, percent.format(used.toDouble() / stats.contextLimit))
    } else stringResource(R.string.s7_chat_stats_context_empty))
    if (stats.measuredRequests > 0) {
        StatisticsDivider()
        Text(stringResource(R.string.s7_chat_stats_breakdown,
            stats.inputTokens + stats.cacheReadTokens + stats.cacheWriteTokens, stats.outputTokens,
            stats.reasoningTokens, stats.cacheReadTokens))
    }
    StatisticsDivider()
    Text(stringResource(R.string.s7_chat_stats_coverage, stats.measuredRequests, stats.cacheMeasuredRequests, stats.requests),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun StatisticsDivider() {
    HorizontalDivider(
        modifier = Modifier.testTag("chat-token-details-divider"),
        color = MaterialTheme.colorScheme.outline,
    )
}

/** Controlled events through the production codec/projection and the same top-bar component. */
@Composable
fun SessionStatisticsPreview(){
    var stage by remember{mutableIntStateOf(0)}
    val events=remember(stage){
        val samples=mutableListOf<dev.aiharness.core.session.SessionEvent>()
        samples+=dev.aiharness.core.session.SessionEvent.UserMessage("演示第一轮")
        samples+=dev.aiharness.core.session.SessionEvent.InferenceMeasured(dev.aiharness.core.session.InferenceMetrics("t1","r1","demo",1200,3200,2000,dev.aiharness.core.engine.TokenUsage(800,41,0,200,0,true),8192,1100))
        if(stage>0){samples+=dev.aiharness.core.session.SessionEvent.UserMessage("演示第二轮");samples+=dev.aiharness.core.session.SessionEvent.InferenceMeasured(dev.aiharness.core.session.InferenceMetrics("t2","r2","demo",800,1800,1000,dev.aiharness.core.engine.TokenUsage(500,31,0,500,0,true),8192,1100))}
        samples.mapIndexed{i,e->val encoded=dev.aiharness.core.data.session.SessionEventCodec.encode(e);dev.aiharness.core.session.LoggedEvent(i+1L,0,"preview",dev.aiharness.core.data.session.SessionEventCodec.decode(encoded.type,encoded.payloadJson)!!)}
    }
    Column(verticalArrangement=Arrangement.spacedBy(16.dp)){
        Text("演示数据 · 不调用模型或网络",style=MaterialTheme.typography.bodyMedium)
        TextButton(onClick={stage=if(stage==0)1 else 0}){Text(if(stage==0)"模拟下一轮" else "重置演示")}
        SessionStatisticsAction(SessionStatistics.derive(events))
    }
}
