package dev.aiharness.automation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.agent.*
import dev.aiharness.core.data.automation.*
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.ConfirmationHapticEffect
import dev.aiharness.feature.chat.ApprovalKind
import dev.aiharness.feature.chat.ApprovalPrompt
import dev.aiharness.feature.chat.BiometricApprovalEffect
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject

internal data class AutomationRuleState(val row: AutomationRule, val next: Instant?, val recent: AutomationRun?, val inexact: Boolean)
internal fun ruleStates(rules: List<AutomationRule>, plan: Map<String, Instant?>, last: List<AutomationRun>, exact: Boolean): List<AutomationRuleState> {
    val runs = last.associateBy { it.ruleId }
    return rules.map { AutomationRuleState(it, plan[it.id].takeIf { _ -> it.enabled }, runs[it.id],
        it.enabled && !exact && it.trigger in setOf("daily", "weekly", "calendar")) }
}

@HiltViewModel
internal class AutomationViewModel @Inject constructor(private val runtime: AutomationRuntime) : ViewModel() {
    val rules = combine(runtime.dao.observeRules(), runtime.schedule, runtime.dao.observeLatestRuns(), runtime.exact, ::ruleStates)
    val onboarded = runtime.onboarded.asStateFlow()
    val drafts = combine(runtime.dao.observeDrafts(), flow {
        while (true) { emit(System.currentTimeMillis()); delay(1_000) }
    }) { rows, now -> rows.filter { it.expiresAt > now } }
    val prompt = MutableStateFlow<ApprovalPrompt?>(null)
    val busy = MutableStateFlow(false)
    val result = MutableStateFlow<Boolean?>(null)
    private var answer: Pair<ApprovalPrompt, CompletableDeferred<Boolean>>? = null
    private var operation: Job? = null
    fun runs(id: String) = runtime.dao.observeRuns(id)
    suspend fun output(id: String, at: Long) = runtime.viewOutput(id, at)
    fun finishOnboarding() = runtime.finishOnboarding()
    fun toggle(id: String, value: Boolean, foreground: () -> Boolean) = launchAction {
        val def = AutomationTools(runtime.actions).definitions.first { it.name == "automation_disable" }
        val raw = """{"rule_id":"$id","enabled":$value}"""
        foreground() && !executeDraft(def, raw, gate(foreground), id) { foreground() }.isError
    }
    fun create(kind: TemplateKind, name: String, foreground: () -> Boolean) = launchAction {
        val def = AutomationTools(runtime.actions).definitions.first { it.name == "automation_create" }
        val raw = kotlinx.serialization.json.buildJsonObject {
            put("template", kotlinx.serialization.json.JsonPrimitive(kind.name.lowercase(java.util.Locale.ROOT)))
            put("name", kotlinx.serialization.json.JsonPrimitive(name))
        }.toString()
        foreground() && !executeDraft(def, raw, gate(foreground), "automation-create") { foreground() }.isError
    }
    fun discard(row: AutomationDraft) = launchAction { runtime.dao.discardDraft(row.id); true }
    fun accept(row: AutomationDraft, foreground: () -> Boolean) = launchAction { !runtime.acceptDraft(row.id, gate(foreground), foreground).isError }
    fun respond(current: ApprovalPrompt, approved: Boolean) { answer?.takeIf { it.first === current }?.second?.complete(approved) }
    fun cancel() { operation?.cancel() }
    private fun launchAction(action: suspend () -> Boolean) {
        if (operation?.isActive == true) return
        result.value = null
        operation = viewModelScope.launch {
            busy.value = true
            try { result.value = action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { result.value = false }
            finally { busy.value = false }
        }
    }
    private fun gate(foreground: () -> Boolean) = ApprovalGate(
        approver = Approver { id, name, summary -> foreground() && ask(ApprovalPrompt(id, name, summary)) },
        biometricApprover = BiometricApprover { id, name, summary -> foreground() && ask(ApprovalPrompt(id, name, summary, ApprovalKind.BIOMETRIC)) },
    )
    private suspend fun ask(request: ApprovalPrompt): Boolean {
        val value = CompletableDeferred<Boolean>()
        answer = request to value
        prompt.value = request
        return try { value.await() } finally { answer = null; prompt.value = null }
    }
}

@Composable
internal fun AutomationScreen(ruleId: String?, onOpen: (String) -> Unit, model: AutomationViewModel = hiltViewModel()) {
    val rules by model.rules.collectAsStateWithLifecycle(initialValue = emptyList())
    val onboarded by model.onboarded.collectAsStateWithLifecycle()
    val drafts by model.drafts.collectAsStateWithLifecycle(initialValue = emptyList())
    val prompt by model.prompt.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val result by model.result.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val life = LocalLifecycleOwner.current.lifecycle
    val foreground = remember(life) { { life.currentState == Lifecycle.State.RESUMED } }
    DisposableEffect(model, life) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) model.cancel() }
        life.addObserver(observer)
        onDispose { life.removeObserver(observer); model.cancel() }
    }
    val detail = rules.firstOrNull { it.row.id == ruleId }
    val runFlow = remember(ruleId) { ruleId?.let(model::runs) ?: flowOf(emptyList()) }
    val runs by runFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    var output by remember { mutableStateOf<String?>(null) }
    LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!onboarded) {
            item {
                Text(stringResource(R.string.automation_onboard_title), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.automation_onboard_help))
                TextButton(onClick = { settings(context, true) }) { Text(stringResource(R.string.automation_autostart)) }
                TextButton(onClick = { settings(context, false) }) { Text(stringResource(R.string.automation_battery)) }
                Button(onClick = model::finishOnboarding) { Text(stringResource(R.string.automation_continue)) }
            }
        } else if (ruleId == null) {
            item { Section(R.string.automation_rules) }
            if (rules.isEmpty()) item { Text(stringResource(R.string.automation_empty)) }
            items(rules, key = { it.row.id }) { state ->
                ListItem(headlineContent = { TextButton(onClick = { onOpen(state.row.id) }) { Text(state.row.name) } },
                    supportingContent = { RuleSummary(state) }, trailingContent = {
                        Switch(checked = state.row.enabled, enabled = !busy, onCheckedChange = { model.toggle(state.row.id, it, foreground) })
                    })
            }
            item { Section(R.string.automation_templates) }
            items(listOf(TemplateKind.MORNING, TemplateKind.MEETING, TemplateKind.WEEKLY)) { kind ->
                val name = stringResource(kind.label())
                val cadence = stringResource(when (kind) {
                    TemplateKind.MORNING -> R.string.automation_morning_cadence
                    TemplateKind.MEETING -> R.string.automation_meeting_cadence
                    else -> R.string.automation_weekly_cadence
                })
                ListItem(headlineContent = { Text(name) }, supportingContent = { Text(cadence) }, trailingContent = {
                    TextButton(enabled = !busy, onClick = { model.create(kind, name, foreground) }) { Text(stringResource(R.string.automation_add)) }
                })
            }
        } else {
            item { Text(detail?.row?.name.orEmpty(), style = MaterialTheme.typography.headlineSmall); detail?.let { RuleSummary(it) } }
            item { Section(R.string.automation_history) }
            if (runs.isEmpty()) item { Text(stringResource(R.string.automation_no_runs)) }
            items(runs, key = { it.plannedAt }) { run ->
                ListItem(headlineContent = { Text(formatTime(Instant.ofEpochMilli(run.plannedAt))) }, supportingContent = {
                    Column {
                        RunLabel(run)
                        Text(stringResource(R.string.automation_started, formatTime(Instant.ofEpochMilli(run.startedAt))))
                        run.endedAt?.let { Text(stringResource(R.string.automation_ended, formatTime(Instant.ofEpochMilli(it)))) }
                        if (run.summary.isNotEmpty()) Text(run.summary)
                        val content by produceState<String?>(null, run.ruleId, run.plannedAt, run.endedAt) {
                            value = model.output(run.ruleId, run.plannedAt)
                        }
                        content?.let { body -> TextButton(onClick = { output = body }) { Text(stringResource(R.string.automation_open_output)) } }
                    }
                })
            }
        }
        if (onboarded) {
            item { Section(R.string.automation_drafts) }
            val visible = drafts.filter { ruleId == null || it.ruleId == ruleId }
            if (visible.isEmpty()) item { Text(stringResource(R.string.automation_no_drafts)) }
            items(visible, key = { it.id }) { draft ->
                Column {
                    Text(stringResource(R.string.automation_draft_action, draft.tool), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.automation_expiry, formatTime(Instant.ofEpochMilli(draft.expiresAt))))
                    Row {
                        TextButton(enabled = !busy, onClick = { model.accept(draft, foreground) }) { Text(stringResource(R.string.automation_review)) }
                        TextButton(enabled = !busy, onClick = { model.discard(draft) }) { Text(stringResource(R.string.automation_discard)) }
                    }
                }
            }
            result?.let { ok -> item { Text(stringResource(if (ok) R.string.automation_finished else R.string.automation_not_completed)) } }
        }
    }
    output?.let { body ->
        AlertDialog(onDismissRequest = { output = null }, title = { Text(stringResource(R.string.automation_open_output)) },
            text = { Text(body, Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { output = null }) { Text(stringResource(R.string.automation_continue)) } })
    }
    prompt?.let { request ->
        if (request.kind == ApprovalKind.BIOMETRIC) {
            key(request) { BiometricApprovalEffect(request) { model.respond(request, it) } }
        } else {
            ConfirmationHapticEffect(request)
            AlertDialog(onDismissRequest = { model.respond(request, false) }, title = { Text(stringResource(R.string.automation_review)) },
                text = { Text(request.argumentsJson, Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(onClick = { model.respond(request, true) }) { Text(stringResource(R.string.automation_confirm)) } },
                dismissButton = { TextButton(onClick = { model.respond(request, false) }) { Text(stringResource(R.string.automation_cancel)) } },
            )
        }
    }
}

@Composable private fun Section(label: Int) {
    Text(stringResource(label), style = MaterialTheme.typography.titleLarge)
    HorizontalDivider(Modifier.padding(top = 8.dp))
}
@Composable private fun RuleSummary(state: AutomationRuleState) {
    Column {
        state.next?.let { Text(stringResource(R.string.automation_next, formatTime(it))) }
        if (!state.row.enabled) Text(stringResource(R.string.automation_disabled))
        if (state.inexact) Text(stringResource(R.string.automation_inexact))
        if (state.row.trigger == "wifi") Text(stringResource(R.string.automation_wifi_limitation))
        if (state.row.trigger == "notice") Text(stringResource(R.string.automation_notice_limitation))
        if (state.row.trigger == "calendar" && state.next == null) Text(stringResource(R.string.automation_no_calendar))
        state.recent?.let { RunLabel(it) }
    }
}
@Composable private fun RunLabel(run: AutomationRun) {
    Text(stringResource(when {
        run.endedAt == null -> R.string.automation_running
        run.status == "SUCCESS" -> R.string.automation_success
        run.status == "SKIPPED" -> R.string.automation_skipped
        run.status == "INTERRUPTED" -> R.string.automation_interrupted
        else -> R.string.automation_failed
    }))
    if (run.catchup) Text(stringResource(R.string.automation_catchup))
    run.errorCode?.let { Text(if (it == "NOTIFICATIONS_UNAVAILABLE") stringResource(R.string.automation_no_notifications) else it) }
}
private fun formatTime(time: Instant): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault()).format(time)
private fun settings(context: Context, autostart: Boolean) {
    val intent = if (autostart) Intent("miui.intent.action.OP_AUTO_START") else Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    try { context.startActivity(intent) }
    catch (_: Exception) {
        runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
    }
}
