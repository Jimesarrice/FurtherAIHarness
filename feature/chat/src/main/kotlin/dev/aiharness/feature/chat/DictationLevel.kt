package dev.aiharness.feature.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.theme.LocalReducedMotion
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun DictationLevel(meter: StateFlow<Float>) {
    val level by meter.collectAsStateWithLifecycle()
    val reduced = LocalReducedMotion.current
    val label = stringResource(R.string.chat_dictation_level)
    val ink = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceVariant
    var history by remember(meter, reduced) { mutableStateOf(List(20) { 0f }) }
    LaunchedEffect(meter, reduced) {
        if (!reduced) meter.collect { history = history.drop(1) + it }
    }
    Canvas(Modifier.fillMaxWidth().height(24.dp)
        .testTag(if (reduced) "chat-dictation-level-static" else "chat-dictation-level-wave")
        .semantics { contentDescription = label }) {
        if (reduced) {
            val h = 4.dp.toPx()
            val top = (size.height - h) / 2
            drawRoundRect(track, Offset(0f, top), Size(size.width, h), CornerRadius(h / 2))
            drawRoundRect(ink, Offset(0f, top), Size(size.width * level, h), CornerRadius(h / 2))
        } else {
            val step = size.width / history.size
            val width = minOf(4.dp.toPx(), step / 2)
            history.forEachIndexed { index, sample ->
                val h = 2.dp.toPx() + (size.height - 2.dp.toPx()) * sample
                drawRoundRect(ink, Offset((index + .5f) * step - width / 2, (size.height - h) / 2),
                    Size(width, h), CornerRadius(width / 2))
            }
        }
    }
}
