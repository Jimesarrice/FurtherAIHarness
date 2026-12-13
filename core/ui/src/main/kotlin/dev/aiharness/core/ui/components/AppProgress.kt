package dev.aiharness.core.ui.components

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.Tokens

/** 紧凑的加载圈（20dp，2dp 线宽）。 */
@Composable
fun AppSpinner(modifier: Modifier = Modifier) {
    CircularProgressIndicator(modifier.size(20.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp)
}

/** 线形进度；无进度值时显示不定进度。 */
@Composable
fun AppProgressBar(progress: Float?, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.primary
    val track = AppTheme.extendedColors.separator
    if (progress == null) {
        LinearProgressIndicator(modifier.fillMaxWidth(), color = color, trackColor = track)
    } else {
        LinearProgressIndicator(progress = { progress }, modifier = modifier.fillMaxWidth(), color = color, trackColor = track)
    }
}

@Preview(widthDp = 320)
@Preview(widthDp = 320, uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun AppProgressPreview() = AiHarnessTheme {
    Surface(color = AppTheme.extendedColors.groupedCell) {
        Column(Modifier.padding(Tokens.spaceLg), verticalArrangement = Arrangement.spacedBy(Tokens.spaceLg)) {
            AppSpinner()
            AppProgressBar(0.6f)
            AppProgressBar(null)
        }
    }
}
