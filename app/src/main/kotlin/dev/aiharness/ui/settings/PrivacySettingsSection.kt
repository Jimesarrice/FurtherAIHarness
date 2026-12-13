package dev.aiharness.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.InterpretRoutePreference
import dev.aiharness.core.data.settings.InterpretSettings
import dev.aiharness.core.data.settings.LocalContentPrivacy
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.core.ui.components.NavRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PrivacySettingsSection(
    settings: AppSettings,
    viewModel: SettingsViewModel,
    choose: (SettingsChoice) -> Unit,
    media: MediaSettingsViewModel = hiltViewModel(),
) {
    val interpretation by viewModel.privacyInterpretation.collectAsStateWithLifecycle(InterpretSettings())
    val localContentPrivacySaveState by viewModel.localContentPrivacySaveState.collectAsStateWithLifecycle()
    val deepSeekConfigured by viewModel.deepSeekConfigured.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var mediaEnabled by remember(media) { mutableStateOf(media.store.config().enabled) }
    val hasMediaKey = remember(media) { media.store.config().keyRef.isNotBlank() }
    var savingMedia by remember { mutableStateOf(false) }
    var mediaError by remember { mutableStateOf(false) }

    GroupedSection(
        stringResource(R.string.privacy_upload_title),
        footer = when {
            localContentPrivacySaveState == LocalContentPrivacySaveState.FAILED ->
                stringResource(R.string.s7_privacy_save_failed)
            settings.localContentPrivacy == LocalContentPrivacy.ALLOW && !settings.localContentPrivacyExplicit ->
                stringResource(R.string.privacy_upload_unselected)
            else -> null
        },
    ) {
        listOf(LocalContentPrivacy.ALLOW, LocalContentPrivacy.ASK, LocalContentPrivacy.LOCAL_ONLY).forEach { mode ->
            row {
                val selected = settings.localContentPrivacyExplicit && mode == settings.localContentPrivacy
                NavRow(
                    title = stringResource(mode.labelRes()),
                    value = if (selected) stringResource(R.string.settings_dictation_selected) else null,
                    subtitle = stringResource(mode.uploadDescriptionRes()),
                    tag = "privacy-${mode.storageKey}",
                ) { viewModel.setLocalContentPrivacy(mode) }
            }
        }
    }
    CloudRouteSettingsSection(viewModel.hostTools, choose)
    SearchSettingsSection(settings, viewModel, choose)
    if (deepSeekConfigured) {
        GroupedSection(stringResource(R.string.settings_group_deepseek_tools)) {
            row { GroupedSwitchRow(stringResource(R.string.settings_deepseek_tools), settings.deepSeekToolsEnabled, viewModel::setDeepSeekToolsEnabled) }
            if (settings.deepSeekToolsEnabled) {
                row { GroupedSwitchRow(stringResource(R.string.settings_deepseek_tools_other), settings.deepSeekToolsForOtherModels, viewModel::setDeepSeekToolsForOtherModels) }
            }
        }
    }
    GroupedSection(stringResource(R.string.s7_privacy_media), when {
        mediaError -> stringResource(R.string.s7_privacy_save_failed)
        !hasMediaKey -> stringResource(R.string.s7_privacy_media_setup)
        else -> null
    }) {
        row {
            GroupedSwitchRow(stringResource(R.string.s7_privacy_media_enable), mediaEnabled, { enabled ->
                savingMedia = true
                scope.launch {
                    try {
                        media.store.setEnabled(enabled)
                        mediaEnabled = enabled
                        mediaError = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        mediaError = true
                    } finally {
                        savingMedia = false
                    }
                }
            }, enabled = !savingMedia && (hasMediaKey || mediaEnabled))
        }
    }
    GroupedSection(stringResource(R.string.s7_privacy_speech)) {
        row {
            val selected = when {
                settings.ttsBackend == "qwen3-local" -> R.string.interpret_local
                settings.ttsBackendExplicit && settings.ttsBackend == "online" -> R.string.s7_privacy_online
                else -> R.string.s7_privacy_tts_unselected
            }
            NavRow(stringResource(R.string.s7_privacy_tts), stringResource(selected)) { choose(SettingsChoice.TTS_BACKEND) }
        }
        row { GroupedSwitchRow(stringResource(R.string.s7_privacy_meeting), settings.meetingCloudAudioEnabled, viewModel::setMeetingCloudAudioEnabled) }
    }
    GroupedSection(stringResource(R.string.s7_privacy_dictation)) {
        row {
            dev.aiharness.core.ui.components.ValueRow(
                stringResource(R.string.s7_privacy_dictation_processing),
                stringResource(R.string.s7_privacy_local_only),
            )
        }
    }
    GroupedSection(stringResource(R.string.s7_privacy_interpret), stringResource(R.string.s7_privacy_interpret_hint)) {
        InterpretRoutePreference.entries.forEach { route ->
            val label = when (route) {
                InterpretRoutePreference.LOCAL -> R.string.interpret_local
                InterpretRoutePreference.LIVE_CLOUD -> R.string.interpret_cloud_live
                InterpretRoutePreference.ALTERNATE_CLOUD -> R.string.interpret_cloud_alternate
            }
            row {
                NavRow(stringResource(label), value = stringResource(R.string.settings_dictation_selected).takeIf { interpretation.route == route }) {
                    viewModel.setInterpretationRoute(route)
                }
            }
        }
    }
}

@Composable
internal fun PrivacyLink(open: (String) -> Unit) {
    GroupedSection {
        row { NavRow(stringResource(R.string.s7_privacy_title)) { open(checkNotNull(SettingsIndex.category("privacy")).route) } }
    }
}

internal fun LocalContentPrivacy.labelRes(): Int = when (this) {
    LocalContentPrivacy.ASK -> R.string.privacy_upload_ask
    LocalContentPrivacy.ALLOW -> R.string.privacy_upload_allow
    LocalContentPrivacy.LOCAL_ONLY -> R.string.privacy_upload_local_only
}

private fun LocalContentPrivacy.uploadDescriptionRes(): Int = when (this) {
    LocalContentPrivacy.ASK -> R.string.privacy_upload_ask_description
    LocalContentPrivacy.ALLOW -> R.string.privacy_upload_allow_description
    LocalContentPrivacy.LOCAL_ONLY -> R.string.privacy_upload_local_only_description
}
