package dev.aiharness.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.R
import dev.aiharness.core.ui.R as UiR
import dev.aiharness.core.data.settings.RealtimeDictationSettings
import dev.aiharness.core.ui.components.AppDialog
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.components.ValueRow

@Composable
internal fun RealtimeDictationSettingsSection(settings: RealtimeDictationSettings, model: SettingsViewModel) {
    var dialog by remember { mutableStateOf<String?>(null) }
    val error by model.realtimeSettingsError.collectAsStateWithLifecycle()
    GroupedSection(header = stringResource(UiR.string.settings_dictation_realtime),
        footer = stringResource(R.string.settings_realtime_hint)) {
        row {
            NavRow(stringResource(R.string.settings_realtime_billing), value = stringResource(
                if (settings.billingAccepted) R.string.settings_realtime_on else R.string.settings_realtime_off,
            )) { dialog = "billing" }
        }
        row { NavRow(stringResource(R.string.settings_realtime_workspace), value = settings.workspace) { dialog = "workspace" } }
        row {
            NavRow(stringResource(R.string.settings_realtime_key), value = stringResource(
                if (settings.keyRef != null) R.string.settings_realtime_on else R.string.settings_realtime_off,
            )) { dialog = "key" }
        }
        if (settings.keyRef != null) row { NavRow(stringResource(R.string.settings_realtime_remove_key)) { dialog = "remove" } }
        row {
            val seconds = settings.usedMs / 1_000
            ValueRow(stringResource(R.string.settings_realtime_usage),
                stringResource(R.string.settings_realtime_usage_value, seconds / 60, seconds % 60))
        }
        row { NavRow(stringResource(R.string.settings_realtime_reset)) { dialog = "reset" } }
        if (error) row { ValueRow(stringResource(R.string.settings_realtime_error), "") }
    }
    val close = { dialog = null }
    when (dialog) {
        "billing" -> AppDialog(
            title = stringResource(R.string.settings_realtime_billing),
            text = stringResource(if (settings.billingAccepted) R.string.settings_realtime_disable else R.string.settings_realtime_accept),
            confirmLabel = stringResource(if (settings.billingAccepted) UiR.string.common_save else R.string.settings_realtime_agree),
            confirm = { model.setRealtimeBilling(!settings.billingAccepted); close() }, dismiss = close,
        )
        "workspace" -> SettingsTextEditor(stringResource(R.string.settings_realtime_workspace), settings.workspace,
            requireNonBlank = true, onDismiss = close, onConfirm = { model.setRealtimeWorkspace(it); close() })
        "key" -> SettingsTextEditor(stringResource(R.string.settings_realtime_key), "", secret = true,
            requireNonBlank = true, onDismiss = close, onConfirm = { model.setRealtimeKey(it); close() })
        "remove", "reset" -> {
            val removing = dialog == "remove"
            val text = stringResource(if (removing) R.string.settings_realtime_remove_key else R.string.settings_realtime_reset)
            AppDialog(title = text, text = stringResource(if (removing) R.string.settings_realtime_remove_warning else R.string.settings_realtime_reset_warning),
                confirmLabel = text, confirm = { if (removing) model.setRealtimeKey(null) else model.resetRealtimeUsage(); close() }, dismiss = close)
        }
    }
}
