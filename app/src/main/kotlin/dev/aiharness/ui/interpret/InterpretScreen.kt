package dev.aiharness.ui.interpret

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.data.settings.InterpretSettings
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.effects.GlowEngine
import dev.aiharness.core.ui.effects.GlowIntensity
import dev.aiharness.core.ui.effects.GlowPhase
import dev.aiharness.core.ui.effects.GlowState
import dev.aiharness.core.ui.effects.RunGlowOverlay
import dev.aiharness.feature.interpret.InterpretRoute
import dev.aiharness.feature.interpret.InterruptReason
import dev.aiharness.feature.interpret.InterpretationPair
import dev.aiharness.feature.interpret.Phase
import dev.aiharness.feature.interpret.SessionState
import dev.aiharness.feature.interpret.Subtitle
import dev.aiharness.feature.interpret.Subtitle.Companion.MAX_EDIT_CHARS

@Composable
internal fun InterpretScreen(
    model: InterpretViewModel,
    isCurrentPage: () -> Boolean,
    onOpenRecord: (String) -> Unit,
    onDownloadSenseVoice: () -> Unit,
    onSummaryDraft: (String) -> Unit,
    creatingDraft: Boolean,
    glowEnabled: Boolean,
    glowIntensity: GlowIntensity,
) {
    val ui by model.state.collectAsStateWithLifecycle()
    val speech by model.captionSpeech.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var fallback by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    var readingRecord by remember { mutableStateOf(false) }
    var draftFailed by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (isCurrentPage()) {
            denied = !granted
            if (granted) model.start(fallback)
        }
    }
    fun start(localFallback: Boolean) {
        if (!isCurrentPage()) return
        fallback = localFallback
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            denied = false
            model.start(localFallback)
        } else permission.launch(Manifest.permission.RECORD_AUDIO)
    }
    val session = ui.session
    var editing by remember { mutableStateOf<Int?>(null) }
    val editLine = editing?.let { sequence ->
        session.captions.firstOrNull { it.sequence == sequence && session.canEditOriginal(it) }
    }
    if (editLine != null) {
        CaptionEditDialog(editLine, onDismiss = { editing = null }, onSave = { text ->
            if (isCurrentPage()) model.edit(editLine.sequence, text)
            editing = null
        })
    } else if (editing != null) {
        LaunchedEffect(Unit) { editing = null }
    }
    ui.proposal?.let { proposal ->
        AlertDialog(onDismissRequest = model::cancelCloud,
            title = { Text(stringResource(R.string.interpret_cloud_confirm)) },
            text = { Text(proposal.message) },
            confirmButton = { TextButton(onClick = { if (isCurrentPage()) model.confirmCloud(proposal) }) { Text(stringResource(R.string.interpret_allow)) } },
            dismissButton = { TextButton(onClick = model::cancelCloud) { Text(stringResource(R.string.common_cancel)) } })
    }
    Box(Modifier.fillMaxSize()) {
        if (session.phase == Phase.IDLE) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.interpret_setup_title), style = MaterialTheme.typography.headlineSmall)
                InterpretHeadsetNotice()
                Admission(ui, denied, onDownloadSenseVoice)
                HorizontalDivider()
                Text(stringResource(R.string.interpret_languages), style = MaterialTheme.typography.titleSmall)
                PairPicker(ui.options.pair, !ui.busy && ui.proposal == null) {
                    model.configure(ui.options.copy(pair = it))
                }
                ToggleRow(R.string.interpret_facing, ui.options.facing, !ui.busy && ui.proposal == null) {
                    model.configure(ui.options.copy(facing = it))
                }
                // Only offer cloud routes that are actually available; otherwise the local route is implied.
                if ((ui.liveAvailable || ui.alternateAvailable)) {
                    Text(stringResource(R.string.interpret_route), style = MaterialTheme.typography.titleSmall)
                    RoutePicker(ui.options.route, !ui.busy && ui.proposal == null, ui.liveAvailable, ui.alternateAvailable) {
                        model.configure(ui.options.copy(route = it))
                    }
                }
                MemoryNotice(ui.memory)
                Text(stringResource(R.string.interpret_duration_value, ui.options.maxMinutes), style = MaterialTheme.typography.bodySmall)
                Button(onClick = { start(false) }, enabled = ui.canStart, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (ui.busy) R.string.interpret_preparing else R.string.interpret_start))
                }
                if (ui.busy) TextButton(onClick = model::stop) { Text(stringResource(R.string.interpret_stop)) }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                val pair = ui.options.pair
                val empty = if (session.phase == Phase.ENDED) R.string.interpret_no_captions else R.string.interpret_waiting_captions
                val onEdit: (Int) -> Unit = { editing = it }
                if (ui.options.facing) {
                    CaptionPane(session, pair, speech, model::speak, onEdit, empty, Modifier.weight(1f).fillMaxWidth().rotate(180f))
                    HorizontalDivider()
                }
                CaptionPane(session, pair, speech, model::speak, onEdit, empty, Modifier.weight(1f).fillMaxWidth())
                HorizontalDivider()
                Column(Modifier.fillMaxWidth().heightIn(max = 290.dp).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(sessionLabel(session.phase, session.interruption, session.inputFailureCode)), style = MaterialTheme.typography.titleSmall)
                    if (session.phase != Phase.ENDED && (session.phase == Phase.INTERRUPTED || session.phase == Phase.PAUSED)) {
                        Admission(ui, denied, onDownloadSenseVoice)
                    }
                    if (session.route == InterpretRoute.LOCAL && session.phase != Phase.ENDED) MemoryNotice(ui.memory)
                    if (session.phase == Phase.ENDED) {
                        when {
                            session.saveFailed -> Text(stringResource(R.string.interpret_save_failed), color = MaterialTheme.colorScheme.error)
                            session.recordId != null -> {
                                val record = session.recordId ?: return@Column
                                Text(stringResource(R.string.interpret_local_record_only), style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { onOpenRecord(record) }) { Text(stringResource(R.string.interpret_open_record)) }
                                val request = stringResource(R.string.interpret_summary_prompt)
                                TextButton(enabled = !creatingDraft && !readingRecord, onClick = {
                                    readingRecord = true
                                    draftFailed = false
                                    model.summary(record, request) { draft ->
                                        readingRecord = false
                                        if (isCurrentPage()) {
                                            if (draft == null) draftFailed = true else onSummaryDraft(draft)
                                        }
                                    }
                                }) { Text(stringResource(R.string.interpret_summary)) }
                                if (draftFailed) Text(stringResource(R.string.interpret_record_unavailable), color = MaterialTheme.colorScheme.error)
                            }
                            ui.busy -> Text(stringResource(R.string.interpret_saving))
                        }
                        TextButton(onClick = model::reset, enabled = ui.canReset) { Text(stringResource(R.string.interpret_new)) }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            when (session.phase) {
                                Phase.LISTENING -> OutlinedButton(onClick = model::pause) { Text(stringResource(R.string.interpret_pause)) }
                                Phase.PAUSED, Phase.INTERRUPTED -> {
                                    val local = session.interruption == InterruptReason.CONNECTION_LOST
                                    Button(onClick = { start(local) }, enabled = (if (local) ui.canAdmit else ui.canStart) &&
                                        session.interruption != InterruptReason.CAPTION_LIMIT,
                                        modifier = Modifier.weight(1f)) {
                                        Text(stringResource(if (local) R.string.interpret_continue_local else R.string.interpret_continue))
                                    }
                                }
                                else -> Unit
                            }
                            TextButton(onClick = model::stop) { Text(stringResource(R.string.interpret_stop)) }
                        }
                    }
                }
            }
        }
        val glow = when (session.phase) {
            Phase.PREPARING -> GlowPhase.PREPARING
            Phase.LISTENING -> GlowPhase.STREAMING
            else -> null
        }
        if (glowEnabled) RunGlowOverlay(glow?.let {
            GlowState(if (session.route == InterpretRoute.CLOUD) GlowEngine.CLOUD else GlowEngine.LOCAL, it)
        }, intensity = glowIntensity)
    }
}

@Composable
private fun Admission(ui: InterpretUiState, denied: Boolean, onDownloadSenseVoice: () -> Unit) {
    if (ui.listening == ListeningAvailability.SENSEVOICE_MISSING) {
        Text(stringResource(R.string.interpret_sensevoice_needed), color = MaterialTheme.colorScheme.error)
        OutlinedButton(onClick = onDownloadSenseVoice) { Text(stringResource(R.string.s7_model_downloads)) }
    }
    if (denied) Text(stringResource(R.string.interpret_microphone_denied), color = MaterialTheme.colorScheme.error)
    if (ui.startFailed) Text(stringResource(R.string.interpret_start_failed), color = MaterialTheme.colorScheme.error)
}

/** Shown as soon as the page opens, so the user knows before starting what this phone can run. */
@Composable
private fun MemoryNotice(plan: InterpretMemoryPlan?) {
    if (plan == null || plan.availableMb < 0) return
    fun gb(mb: Long) = "%.1f GB".format(mb / 1024.0)
    if (plan.translate) return
    val text = stringResource(R.string.interpret_memory_no_translation, gb(plan.availableMb), gb(plan.translateNeedMb))
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ToggleRow(label: Int, value: Boolean, enabled: Boolean, check: Boolean = false, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        if (check) Checkbox(checked = value, onCheckedChange = change, enabled = enabled)
        else Switch(checked = value, onCheckedChange = change, enabled = enabled)
    }
}

@Composable
private fun CaptionPane(session: SessionState, pair: InterpretationPair, speech: CaptionSpeechState,
    onSpeak: (Int) -> Unit, onEdit: (Int) -> Unit, emptyLabel: Int, modifier: Modifier) {
    val lines = session.captions
    val listState = rememberLazyListState()
    val latest = lines.lastOrNull()?.sequence
    LaunchedEffect(latest) {
        // Stable keys retain old items on insertion; explicitly bring each new live caption into view.
        if (latest != null) listState.scrollToItem(0)
    }
    Column(modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(pairLabel(pair)), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.labelLarge)
        if (lines.isEmpty()) Text(stringResource(emptyLabel), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState, reverseLayout = true,
            contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(lines.asReversed(), key = { it.sequence }) { line ->
                val color = if (line.final) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (line.decoding) {
                        Text(stringResource(R.string.interpret_decoding), style = MaterialTheme.typography.bodySmall, color = color)
                    } else {
                        if (line.final) Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.interpret_caption_direction,
                                    line.direction.source.tag.uppercase(), line.direction.target.tag.uppercase()),
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                if (line.edited) Text(stringResource(R.string.interpret_caption_edited),
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (session.canEditOriginal(line)) IconButton(onClick = { onEdit(line.sequence) }) {
                                Icon(painterResource(R.drawable.ic_interpret_edit),
                                    contentDescription = stringResource(R.string.interpret_caption_edit))
                            }
                        }
                        Text(line.original, style = MaterialTheme.typography.bodySmall, color = color)
                    }
                    if (line.retranslating || line.awaitingRetranslation) {
                        val status = if (line.retranslating) R.string.interpret_caption_retranslating
                            else R.string.interpret_caption_awaiting_retranslation
                        Text(stringResource(status), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (line.translationFailed) Text(stringResource(R.string.interpret_translation_failed), color = MaterialTheme.colorScheme.error)
                    else line.translated?.let { translation ->
                        val thisSpeech = speech.takeIf { it.sequence == line.sequence }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(translation, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, color = color)
                            if (line.final) CaptionSpeakButton(thisSpeech) { onSpeak(line.sequence) }
                        }
                        thisSpeech?.problem?.let { problem ->
                            val label = when (problem) {
                                CaptionSpeechProblem.LOW_MEMORY -> R.string.interpret_caption_speech_memory
                                CaptionSpeechProblem.MODEL_MISSING -> R.string.interpret_caption_speech_model
                                CaptionSpeechProblem.FAILED -> R.string.interpret_caption_speech_failed
                            }
                            Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptionEditDialog(line: Subtitle, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember(line.sequence, line.original) { mutableStateOf(line.original) }
    val corrected = text.trim()
    val tooLong = corrected.length > MAX_EDIT_CHARS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.interpret_caption_edit)) },
        text = {
            OutlinedTextField(value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.interpret_caption_original)) },
                maxLines = 8, isError = tooLong,
                supportingText = if (tooLong) {{ Text(stringResource(R.string.interpret_caption_edit_too_long, MAX_EDIT_CHARS)) }} else null)
        },
        confirmButton = {
            TextButton(enabled = corrected.isNotBlank() && corrected != line.original && !tooLong,
                onClick = { onSave(corrected) }) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun CaptionSpeakButton(speech: CaptionSpeechState?, onClick: () -> Unit) {
    val active = speech != null && speech.problem == null
    val loadingDescription = stringResource(R.string.interpret_caption_speech_loading)
    IconButton(onClick = onClick) {
        if (speech?.loading == true) {
            CircularProgressIndicator(Modifier.size(18.dp).semantics {
                contentDescription = loadingDescription
            }, strokeWidth = 2.dp)
        } else {
            Icon(painterResource(if (active) R.drawable.ic_interpret_stop else R.drawable.ic_interpret_speak),
                contentDescription = stringResource(if (active) R.string.interpret_caption_speech_stop else R.string.interpret_caption_speak))
        }
    }
}

@Composable
private fun Option(label: Int, selected: Boolean, enabled: Boolean, note: Int? = null, onClick: () -> Unit) {
    ListItem(headlineContent = { Text(stringResource(label), color = if (enabled) LocalContentColor.current
        else MaterialTheme.colorScheme.onSurfaceVariant) },
        supportingContent = note?.let { { Text(stringResource(it)) } },
        leadingContent = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
        modifier = Modifier.selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick))
}

@Composable
private fun PairPicker(value: InterpretationPair, enabled: Boolean, onSelect: (InterpretationPair) -> Unit) {
    InterpretationPair.entries.filter { it.recognition != null }.forEach {
        Option(pairLabel(it), value == it, enabled) { onSelect(it) }
    }
    Text(stringResource(R.string.interpret_russian_unavailable), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun RoutePicker(value: RouteChoice, enabled: Boolean, live: Boolean, alternate: Boolean, onSelect: (RouteChoice) -> Unit) {
    Option(R.string.interpret_local, value == RouteChoice.LOCAL, enabled) { onSelect(RouteChoice.LOCAL) }
    Option(R.string.interpret_cloud_live, value == RouteChoice.LIVE_CLOUD, enabled && live,
        R.string.interpret_cloud_live_unavailable.takeUnless { live }) { onSelect(RouteChoice.LIVE_CLOUD) }
    Option(R.string.interpret_cloud_alternate, value == RouteChoice.ALTERNATE_CLOUD, enabled && alternate,
        R.string.interpret_cloud_alternate_unavailable.takeUnless { alternate }) { onSelect(RouteChoice.ALTERNATE_CLOUD) }
}

private fun pairLabel(pair: InterpretationPair) = when (pair) {
    InterpretationPair.ZH_EN -> R.string.interpret_pair_zh_en
    InterpretationPair.ZH_JA -> R.string.interpret_pair_zh_ja
    InterpretationPair.EN_JA -> R.string.interpret_pair_en_ja
    else -> R.string.interpret_russian_unavailable
}

private fun sessionLabel(phase: Phase, interruption: InterruptReason?, inputFailureCode: String?) = when (phase) {
    Phase.IDLE, Phase.PREPARING -> R.string.interpret_preparing
    Phase.LISTENING -> R.string.interpret_listening
    Phase.PAUSED -> R.string.interpret_paused
    Phase.ENDED -> R.string.interpret_ended
    Phase.INTERRUPTED -> when (interruption) {
        InterruptReason.CONNECTION_LOST -> R.string.interpret_connection_lost
        InterruptReason.CAPTION_LIMIT -> R.string.interpret_caption_limit
        InterruptReason.INPUT_FAILED, null -> when (inputFailureCode) {
            "interpret_assets_busy" -> R.string.diag_interpret_assets_busy
            "interpret_assets_not_ready", "interpret_asset_verify" -> R.string.diag_interpret_assets_not_ready
            "interpret_native_init" -> R.string.diag_interpret_native_init
            "interpret_mic" -> R.string.diag_interpret_mic
            "interpret_vad" -> R.string.diag_interpret_vad
            "interpret_decode" -> R.string.diag_interpret_decode
            "interpret_asr_unavailable" -> R.string.diag_interpret_asr_unavailable
            else -> R.string.interpret_input_failed
        }
    }
}

@Composable
internal fun InterpretSettingsSection(model: InterpretSettingsViewModel = hiltViewModel()) {
    val defaults by model.defaults.collectAsStateWithLifecycle(InterpretSettings())
    GroupedSection(stringResource(R.string.interpret_default_languages)) {
        row { PairPicker(InterpretationPair.valueOf(defaults.pair.name), true) { model.pair(it) } }
    }
    GroupedSection(stringResource(R.string.interpret_duration)) {
        row {
            var sliding by remember(defaults.maxMinutes) { mutableFloatStateOf(defaults.maxMinutes.toFloat()) }
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text(stringResource(R.string.interpret_duration_value, sliding.toInt()))
                Slider(value = sliding, onValueChange = { sliding = it }, steps = 28, valueRange = 1f..30f,
                    onValueChangeFinished = { model.duration(kotlin.math.round(sliding).toInt()) })
            }
        }
    }
}
