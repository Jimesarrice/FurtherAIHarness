package dev.aiharness.core.ui.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** A labelled, wrapping tap target for meeting functions and section selectors. */
@Composable
fun MeetingButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    selected: Boolean? = null,
) {
    val target = modifier.defaultMinSize(minHeight = 48.dp).semantics {
        if (selected != null) this.selected = selected
    }
    val content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
        Icon(icon, contentDescription = null)
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(label, textAlign = TextAlign.Center)
    }
    when {
        primary -> Button(onClick, target, enabled = enabled, content = content)
        selected == true -> FilledTonalButton(onClick, target, enabled = enabled, content = content)
        else -> OutlinedButton(onClick, target, enabled = enabled, content = content)
    }
}

fun formatMeetingTime(elapsedMs: Long): String {
    val seconds = elapsedMs.coerceAtLeast(0L) / 1000
    fun two(value: Long) = value.toString().padStart(2, '0')
    val hours = seconds / 3600
    val minutes = two(seconds / 60 % 60)
    val remainder = two(seconds % 60)
    return if (hours == 0L) "$minutes:$remainder" else "${two(hours)}:$minutes:$remainder"
}
