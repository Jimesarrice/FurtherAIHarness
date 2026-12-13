package dev.aiharness.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.R
import dev.aiharness.device.AppSpeechSynthesisService.Status

@Composable
internal fun ttsRouteSummary(status: Status?): String = when (status) {
    is Status.Local -> stringResource(
        if (status.fallback) R.string.tts_route_local_fallback else R.string.tts_route_local,
        status.voiceLabel,
    )
    is Status.Online -> stringResource(R.string.tts_route_online, status.providerName)
    Status.Unavailable -> stringResource(R.string.tts_route_unavailable)
    null -> stringResource(R.string.tts_route_loading)
}
