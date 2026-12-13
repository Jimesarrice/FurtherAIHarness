package dev.aiharness.automation

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.*
import android.net.wifi.WifiInfo
import java.time.Clock
import android.os.Build
import android.provider.CalendarContract
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import androidx.work.*
import dagger.Lazy
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.InstallIn
import dagger.hilt.EntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.aiharness.agent.*
import dev.aiharness.agent.workspace.DocWriteTool
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import dev.aiharness.core.data.automation.*
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.todo.TodoRepository
import dev.aiharness.core.data.todo.TodoSource
import dev.aiharness.core.ui.R
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.device.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.time.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AutomationRuntime @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: AiHarnessDatabase,
    private val todos: TodoRepository,
    private val mail: MailServices,
    private val host: Lazy<AndroidHostTools>,
    private val capabilities: CapabilityBroker,
    private val audit: ToolAuditStore,
) {
    internal val dao = db.automationDao()
    private val notifications = OfficeNotificationAccess(context)
    private val mutex = Mutex()
    private val started = AtomicBoolean()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outputDirectory get() = java.io.File(context.noBackupFilesDir, "automation-output")
    private val alarm get() = context.getSystemService(AlarmManager::class.java)
    private val work get() = WorkManager.getInstance(context)
    private val prefs = context.getSharedPreferences("automation-ui", Context.MODE_PRIVATE)
    internal val onboarded = MutableStateFlow(prefs.getBoolean("onboarded", false))
    internal val schedule = MutableStateFlow<Map<String, Instant?>>(emptyMap())
    internal val exact = MutableStateFlow(false)
    internal val actions: AutomationActions = object : AutomationActions {
        override suspend fun prepare(spec: RuleSpec): RuleSpec = withContext(Dispatchers.IO) {
            val trigger = spec.trigger
            if (trigger is Trigger.Notice) require(trigger.acceptsNotice(trigger.pkg, notifications.packages(), notifications.systemGranted()))
            val script = spec.script?.let { name -> host.get().scripts.list().firstOrNull { it.name == name } ?: error("脚本未注册") }
            if (spec.scriptHash != null) require(spec.scriptHash == script?.hash) { "脚本已变化，请重新创建规则" }
            spec.copy(scriptHash = script?.hash)
        }
        override suspend fun create(spec: RuleSpec): AutomationRule = mutex.withLock {
            val row = prepare(spec).row(System.currentTimeMillis())
            dao.insertRule(row)
            audit.record("automation_create", "{}", "rule_id=${row.id}")
            ensurePeriodic()
            enqueue(context)
            row
        }
        override suspend fun rules() = dao.rules()
        override suspend fun runs(id: String, limit: Int) = dao.runs(id, limit)
        override suspend fun setEnabled(id: String, enabled: Boolean): Boolean = mutex.withLock {
            if (dao.rule(id) == null) return@withLock false
            dao.setEnabled(id, enabled, System.currentTimeMillis())
            if (!enabled) {
                alarm.cancel(alarmIntent(id))
                schedule.value = schedule.value - id
            }
            enqueue(context)
            true
        }
    }

    internal fun finishOnboarding() { prefs.edit().putBoolean("onboarded", true).apply(); onboarded.value = true }
    internal fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            if (dao.rules().isNotEmpty()) ensurePeriodic()
            // Read durable rules on every process start, including boot/package update.
            dao.observeRules().collect { rules -> if (rules.any { it.enabled && it.trigger == "wifi" }) watchWifi() else stopWifi() }
        }
    }
    internal fun refresh() { enqueue(context) }
    private fun ensurePeriodic() {
        work.enqueueUniquePeriodicWork("automation-inspect", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<AutomationWorker>(15, TimeUnit.MINUTES).build())
    }

    internal suspend fun inspect(clock: Clock = Clock.systemDefaultZone()) = mutex.withLock {
        val rows = dao.rules()
        if (rows.isNotEmpty()) ensurePeriodic()
        val now = clock.instant()
        dao.expireDrafts(now.toEpochMilli())
        outputDirectory.listFiles()?.filter { it.lastModified() <= now.toEpochMilli() - 7 * 86_400_000L }?.forEach { it.delete() }
        dao.closeInterrupted(now.toEpochMilli())
        val plan = AutomationPlan(Clock.fixed(now, clock.zone))
        val scheduled = mutableMapOf<String, Instant?>()
        exact.value = capabilities.granted("exact_alarm")
        val calendar = if (rows.any { it.enabled && it.trigger == "calendar" })
            agenda(now.minus(AutomationPlan.LOOKBACK), now.plus(Duration.ofDays(32))) else emptyList()
        for (row in rows) {
            if (!row.enabled) continue
            val trigger = row.asTrigger()
            val eventList = if (trigger is Trigger.Calendar) calendar else emptyList()
            val claimed = dao.claimed(row.id, now.minus(AutomationPlan.LOOKBACK).toEpochMilli()).toSet()
            val next = plan.next(trigger, eventList)
            scheduled[row.id] = next
            register(row.id, next)
            for (due in plan.due(trigger, Instant.ofEpochMilli(row.updatedAt), eventList, claimed)) run(row, due, clock.zone)
        }
        schedule.value = scheduled
    }

    internal suspend fun event(kind: String, value: String?, at: Long) = mutex.withLock {
        if (at <= 0 || at > System.currentTimeMillis() || at < System.currentTimeMillis() - 86_400_000L) return@withLock
        for (row in dao.rules().filter { it.enabled && it.trigger == kind && it.updatedAt <= at }) {
            when (val trigger = row.asTrigger()) {
                is Trigger.Notice -> if (value == null || !trigger.acceptsNotice(value, notifications.packages(), notifications.systemGranted())) continue
                is Trigger.Wifi -> if (!trigger.acceptsWifi(value)) continue
                else -> continue
            }
            run(row, Occurrence(Instant.ofEpochMilli(at), false), ZoneId.systemDefault())
        }
    }

    private suspend fun run(rule: AutomationRule, due: Occurrence, zone: ZoneId) {
        val planned = due.at.toEpochMilli()
        val run = AutomationRun(rule.id, planned, System.currentTimeMillis(), null, "INTERRUPTED", due.catchup, null, "")
        if (dao.claim(run) == -1L) return
        try {
            val kind = TemplateKind.valueOf(rule.template)
            val day = due.at.atZone(zone).toLocalDate()
            val inputs = templateInputs(kind, day, due.event, zone)
            // Subject/title metadata is only used in the app-private detail, never in the run log.
            val output = Templates.render(kind, day, inputs, titlesAllowed = true)
            val script = if (kind == TemplateKind.CUSTOM) runScript(rule) else ScriptOutcome("SUCCESS", null, emptyList())
            val steps = script.drafts + listOfNotNull(output.document?.let { content ->
                DeferredStep("doc_write", buildJsonObject {
                    put("title", context.getString(R.string.automation_weekly_document, day.toString()) + " (${rule.id.take(8)}-$planned)"); put("content", content)
                }.toString())
            })
            val finished = System.currentTimeMillis()
            val published = publish(rule, due, kind, inputs, steps.isNotEmpty())
            if (published && output.lines.isNotEmpty()) {
                // Separate app-private, non-backed-up view; no tool can retrieve this content.
                runCatching {
                    val file = checkNotNull(outputFile(rule.id, planned))
                    check(outputDirectory.mkdirs() || outputDirectory.isDirectory)
                    val atomic = android.util.AtomicFile(file)
                    val stream = atomic.startWrite()
                    try { stream.write(output.lines.joinToString("\n").take(12_000).toByteArray()); atomic.finishWrite(stream) }
                    catch (e: Exception) { atomic.failWrite(stream); throw e }
                }
            }
            db.withTransaction {
                dao.insertDrafts(steps.map { step -> AutomationDraft(UUID.randomUUID().toString(), rule.id, step.tool,
                    step.arguments, finished, finished + 7 * 86_400_000L) })
                dao.finish(run.copy(endedAt = finished, status = script.status,
                    errorCode = script.error ?: if (published) null else "NOTIFICATIONS_UNAVAILABLE", summary = output.log))
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { dao.finish(run.copy(endedAt = System.currentTimeMillis(), errorCode = "INTERRUPTED")) }
            throw e
        } catch (_: Exception) {
            dao.finish(run.copy(endedAt = System.currentTimeMillis(), status = "FAILED", errorCode = "EXECUTION_FAILED"))
        }
    }

    private fun outputFile(id: String, at: Long): java.io.File? =
        id.takeIf { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) && at > 0 }
            ?.let { java.io.File(outputDirectory, "$it-$at.txt") }

    internal suspend fun viewOutput(id: String, at: Long): String? = withContext(Dispatchers.IO) {
        outputFile(id, at)?.takeIf { it.isFile && System.currentTimeMillis() - it.lastModified() < 7 * 86_400_000L }
            ?.let { runCatching { android.util.AtomicFile(it).readFully().toString(Charsets.UTF_8) }.getOrNull() }
    }

    private fun definition(name: String): ToolDefinition? {
        val env = host.get()
        return (if (name == "doc_write") DocWriteTool(RoomWorkspaceStore(db)).definition.copy(executor = ToolExecutor { raw ->
            val args = ToolArguments.parseObject(raw)
            val doc = RoomWorkspaceStore(db).createAutomationDoc(requireNotNull(args.text("title")), requireNotNull(args.text("content")))
            ToolResult("id=${doc.id}; undo_token=${doc.undoToken}")
        })
        else env.definitions().firstOrNull { it.name == name })?.let(env::decorate)
    }
    private suspend fun runScript(rule: AutomationRule): ScriptOutcome {
        val config = rule.config()
        val name = config.text("script") ?: return ScriptOutcome("SUCCESS", null, emptyList())
        val scripts = host.get().scripts
        // The reviewed source is immutable for this rule; check again in ScriptTools' executor.
        val expected = config.text("script_hash")
        val snapshot = scripts.list().firstOrNull { it.name == name && it.hash == expected }
            ?: return ScriptOutcome("SKIPPED", "SCRIPT_MISSING_OR_CHANGED", emptyList())
        val definition = ToolDefinition(dev.aiharness.core.engine.ToolSchema(name, "Pinned automation script", "{}"), true,
            executor = object : ToolExecutor {
                override suspend fun execute(argumentsJson: String) = ToolResult("SCRIPT_NO_SCOPED_BRIDGE", true)
                override suspend fun executeWithTools(argumentsJson: String, invoker: ToolInvoker) = scripts.run(snapshot, argumentsJson, invoker)
            })
        return AutomationScriptBridge.run(definition, config["script_args"]?.toString() ?: "{}", ::definition) { denied ->
            audit.record(denied, "{}", "ERROR AUTOMATION_BACKGROUND_DENIED")
        }
    }
    internal suspend fun acceptDraft(id: String, gate: ApprovalGate, foreground: () -> Boolean): ToolResult {
        val draft = dao.activeDraft(id, System.currentTimeMillis()) ?: return ToolResult("AUTOMATION_DRAFT_EXPIRED", true)
        val def = if (draft.tool in AutomationScriptBridge.draftable) definition(draft.tool) else null
        if (def == null || !foreground()) return ToolResult("AUTOMATION_DRAFT_UNAVAILABLE", true)
        return executeDraft(def, draft.arguments, gate, id) { foreground() && dao.consumeDraft(id, System.currentTimeMillis()) == 1 }
    }

    private fun agenda(from: Instant, to: Instant): List<AgendaItem> {
        if (!capabilities.granted("calendar")) return emptyList()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().appendPath(from.toEpochMilli().toString()).appendPath(to.toEpochMilli().toString()).build()
        return try {
            context.contentResolver.query(uri, arrayOf("event_id", "begin", "title"), "begin >= ? AND begin < ? AND visible = 1",
                arrayOf(from.toEpochMilli().toString(), to.toEpochMilli().toString()), "begin ASC, event_id ASC")?.use { c ->
                buildList { while (size < 1000 && c.moveToNext()) add(AgendaItem(c.getLong(0), Instant.ofEpochMilli(c.getLong(1)), c.getString(2).orEmpty().take(160))) }
            }.orEmpty()
        } catch (_: SecurityException) { emptyList() }
    }
    private suspend fun templateInputs(kind: TemplateKind, day: LocalDate, event: AgendaItem?, zone: ZoneId): TemplateInputs {
        val start = day.atStartOfDay(zone).toInstant()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant()
        fun inRange(at: Long?, from: Instant, to: Instant) = at != null && at >= from.toEpochMilli() && at < to.toEpochMilli()
        return when (kind) {
            TemplateKind.MORNING -> TemplateInputs(agenda(start, end).take(20),
                todos.observeTodos().first().filter { it.completedAt == null && inRange(it.details.dueAt, start, end) }.take(20).map {
                    if (it.details.source == TodoSource.MANUAL) it.details.title else context.getString(R.string.automation_private_todo)
                }, mail.store.localUnreadCount(), mail.store.localUnreadSubjects())
            TemplateKind.MEETING -> {
                val prior = db.meetingDao().latestAutomationMeeting((event?.start ?: start).toEpochMilli())
                val paths = event?.title?.takeIf { it.isNotBlank() }?.let { host.get().let { env -> env.index.localPathClues(env.fs, it) } }.orEmpty()
                // No on-device model is run by this worker: retain only title-level metadata, not minutes text.
                TemplateInputs(agenda = listOfNotNull(event), files = paths, previousMinutesAvailable = prior?.hasMinutes == true,
                    previousMinutesTitle = prior?.takeIf { it.hasMinutes }?.let {
                        context.getString(R.string.automation_prior_minutes, it.title.take(160))
                    })
            }
            TemplateKind.WEEKLY -> {
                val week = day.with(DayOfWeek.MONDAY).atStartOfDay(zone).toInstant()
                val until = minOf(end, Instant.now().plusMillis(1))
                val completed = todos.observeTodos().first().filter { inRange(it.completedAt, week, until) }.take(100)
                val meetings = db.meetingDao().automationMeetings(week.toEpochMilli(), until.toEpochMilli()).map {
                    AgendaItem(0, Instant.ofEpochMilli(it.createdAt), it.title.take(160))
                }
                TemplateInputs(agenda = meetings, todos = completed.map {
                    if (it.details.source == TodoSource.MANUAL) it.details.title else context.getString(R.string.automation_private_todo)
                })
            }
            TemplateKind.CUSTOM -> TemplateInputs()
        }
    }

    private fun publish(rule: AutomationRule, due: Occurrence, kind: TemplateKind, input: TemplateInputs, hasDrafts: Boolean): Boolean {
        if (!capabilities.granted("notifications")) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(NotificationChannel("tool-reminders", context.getString(R.string.automation_reminder_channel), NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel("tool-reminders").importance == NotificationManager.IMPORTANCE_NONE) return false
        val text = buildList {
            if (due.catchup) add(context.getString(R.string.automation_catchup))
            if (kind == TemplateKind.MORNING) add(context.getString(R.string.automation_morning_counts, input.agenda.size, input.todos.size, input.unread))
            if (hasDrafts) add(context.getString(R.string.automation_draft_available))
            if (kind == TemplateKind.MEETING) add(context.getString(R.string.automation_meeting_counts, input.files.size, if (input.previousMinutesAvailable) 1 else 0))
        }.joinToString("\n").take(2400).ifBlank { context.getString(R.string.automation_finished) }
        val open = PendingIntent.getActivity(context, 0, Intent(context, dev.aiharness.MainActivity::class.java)
            .setAction("dev.aiharness.automation.OPEN").addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return try {
            manager.notify("automation:${rule.id}:${due.at.toEpochMilli()}", 0, NotificationCompat.Builder(context, "tool-reminders")
                .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(context.getString(kind.label()))
                .setContentText(text.lineSequence().first()).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open).setVisibility(NotificationCompat.VISIBILITY_SECRET).setLocalOnly(true).setOnlyAlertOnce(true).setAutoCancel(true).build())
            true
        } catch (_: SecurityException) { false }
    }

    private fun alarmIntent(id: String) = PendingIntent.getBroadcast(context, 0,
        Intent(context, AutomationReceiver::class.java).setAction(ALARM).setData(Uri.parse("aih-automation://rule/$id")),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun register(id: String, at: Instant?) {
        val pending = alarmIntent(id)
        if (at == null) { alarm.cancel(pending); return }
        if (exact.value) {
            try { alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), pending); return }
            catch (_: SecurityException) { exact.value = false }
        }
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), pending)
    }

    private val connectivity get() = context.getSystemService(ConnectivityManager::class.java)
    private var wifi: ConnectivityManager.NetworkCallback? = null
    private val wifiNetworks = java.util.concurrent.ConcurrentHashMap.newKeySet<Network>()
    internal fun canReadSsid() = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun watchWifi() {
        if (wifi != null) return
        val readable = canReadSsid()
        val onChanged: (Network, NetworkCapabilities) -> Unit = changed@{ network, caps ->
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || !wifiNetworks.add(network)) return@changed
            val name = if (Build.VERSION.SDK_INT >= 29 && readable && canReadSsid())
                (caps.transportInfo as? WifiInfo)?.ssid?.removeSurrounding("\"")?.takeUnless { it == "<unknown ssid>" } else null
            enqueue(context, "wifi", name, System.currentTimeMillis())
        }
        val callback = if (Build.VERSION.SDK_INT >= 31 && readable) wifiWithSsid(onChanged) else object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onChanged(network, caps)
            override fun onLost(network: Network) { wifiNetworks.remove(network) }
        }
        try {
            connectivity.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
            wifi = callback
        } catch (_: SecurityException) { /* No new permission requested. */ }
    }
    @androidx.annotation.RequiresApi(31)
    private fun wifiWithSsid(changed: (Network, NetworkCapabilities) -> Unit) =
        object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed(network, caps)
            override fun onLost(network: Network) { wifiNetworks.remove(network) }
        }
    private fun stopWifi() {
        wifi?.let { connectivity.unregisterNetworkCallback(it) }
        wifi = null
        wifiNetworks.clear()
    }
}

internal fun TemplateKind.label() = when (this) {
    TemplateKind.MORNING -> R.string.automation_morning
    TemplateKind.MEETING -> R.string.automation_meeting
    TemplateKind.WEEKLY -> R.string.automation_weekly
    TemplateKind.CUSTOM -> R.string.automation_custom
}
private const val ALARM = "dev.aiharness.automation.ALARM"
private const val INSPECT = "automation-inspect-now"
internal fun enqueue(context: Context, event: String? = null, value: String? = null, at: Long = 0L) {
    val request = OneTimeWorkRequestBuilder<AutomationWorker>()
        .setInputData(workDataOf("event" to event, "value" to value, "at" to at)).build()
    val work = WorkManager.getInstance(context)
    if (event == null) work.enqueueUniqueWork(INSPECT, ExistingWorkPolicy.APPEND_OR_REPLACE, request) else work.enqueue(request)
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AutomationEntryPoint { fun automationRuntime(): AutomationRuntime }

class AutomationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val runtime = EntryPointAccessors.fromApplication(applicationContext, AutomationEntryPoint::class.java).automationRuntime()
        return try {
            val event = inputData.getString("event")
            if (event == null) runtime.inspect() else runtime.event(event, inputData.getString("value"), inputData.getLong("at", 0L))
            Result.success()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Result.retry() }
    }
}

class AutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(ALARM, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) {
            enqueue(context)
            // An exact alarm provides a short execution window even under Doze; durable WorkManager work remains the fallback.
            if (intent.action == ALARM) {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val runtime = EntryPointAccessors.fromApplication(context, AutomationEntryPoint::class.java).automationRuntime()
                        withTimeout(8_000) { runtime.inspect() }
                    } catch (_: Exception) { /* Durable fallback is already queued. */ }
                    finally { pending.finish() }
                }
            }
        }
    }
}
