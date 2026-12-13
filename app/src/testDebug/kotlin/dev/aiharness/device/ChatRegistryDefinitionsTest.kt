package dev.aiharness.device

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.AiHarnessApplication
import dev.aiharness.agent.ApprovalGate
import dev.aiharness.agent.Approver
import dev.aiharness.agent.ScriptTools
import dev.aiharness.agent.SearchBudget
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.automation.AutomationEntryPoint
import dev.aiharness.automation.AutomationReceiver
import dev.aiharness.automation.RuleSpec
import dev.aiharness.automation.TemplateKind
import dev.aiharness.automation.executeDraft
import dev.aiharness.core.engine.ToolPrivacy
import dev.aiharness.core.session.TASK_LIST_TOOL_NAME
import dev.aiharness.ui.settings.ToolCategory
import java.io.File
import java.util.Locale
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import dev.aiharness.feature.chat.CloudChatToolRegistryFactory
import dev.aiharness.feature.chat.chatBuiltInToolCandidates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AiHarnessApplication::class)
class ChatRegistryDefinitionsTest {
    @Test fun actualHostBaseAndOptionalProvidersAreUniqueBeforeBuildingRegistry() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val entry = EntryPointAccessors.fromApplication(app, MediaAcceptanceEntryPoint::class.java)
        val factory = entry.chatToolRegistry() as CloudChatToolRegistryFactory
        val budget = SearchBudget()
        val candidates = factory.candidates(budget)
        val deepSeek = entry.deepSeekChatTools().definitions() // Schema only: no availability check or remote request.
        assertValid(deepSeek)
        assertValid(chatBuiltInToolCandidates(candidates, deepSeek))

        val names = candidates.map { it.name }
        assertTrue(names.containsAll(listOf("calculate", "file_read", "asr_transcribe", "todo_create", "audit_undo",
            "automation_create", "automation_list", "automation_run_log", "automation_disable",
            "mail_list", "mail_read", "mail_search", "mail_send", "mail_reply", "semantic_search")))
        val automation = candidates.filter { it.name.startsWith("automation_") }
        assertEquals(4, automation.size)
        assertTrue(automation.all { Regex("^[a-z]+(_[a-z]+)+$").matches(it.name) })
        val semantic = candidates.single { it.name == "semantic_search" }
        assertTrue(Regex("^[a-z]+(_[a-z]+)+$").matches(semantic.name))
        assertTrue(semantic.isReadOnly)
        assertEquals(0, semantic.approvalLevel?.invoke("{}"))
        assertEquals(names, factory.create(budget).all().map { it.name })
        val asr = candidates.single { it.name == "asr_transcribe" }
        val schema = Json.parseToJsonElement(asr.schema.parametersJson).jsonObject
        assertEquals(setOf("path"), schema.getValue("properties").jsonObject.keys)
        assertEquals(JsonPrimitive(false), schema.getValue("additionalProperties"))
    }

    @Test fun everyBuiltInToolHasAnExplicitPrivacyRule() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val entry = EntryPointAccessors.fromApplication(app, MediaAcceptanceEntryPoint::class.java)
        val factory = entry.chatToolRegistry() as CloudChatToolRegistryFactory
        val access = DevelopmentAccess(app)
        access.scriptsEnabled = true
        access.authorizeTermux() // Local fixture preference only; no tools are executed.
        val deepSeek = entry.deepSeekChatTools().definitions()
        val names = (chatBuiltInToolCandidates(factory.candidates(SearchBudget()), deepSeek) + deepSeek)
            .map { it.name }
        assertTrue(names.containsAll(listOf("termux_run", "termux_cancel", "script_list", "image_edit_local")))
        val missing = names.toSet().filterNot(ToolPrivacy::hasExplicitRule).sorted()
        assertTrue("Missing ToolPrivacy rules: $missing", missing.isEmpty())
    }

    @Test fun localizedCatalogCoversProductionChatDefinitions() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val entry = EntryPointAccessors.fromApplication(app, MediaAcceptanceEntryPoint::class.java)
        val factory = entry.chatToolRegistry() as CloudChatToolRegistryFactory
        val access = DevelopmentAccess(app)
        access.scriptsEnabled = true
        access.authorizeTermux()
        val candidates = chatBuiltInToolCandidates(factory.candidates(SearchBudget()), entry.deepSeekChatTools().definitions())
        val expected = candidates.mapTo(mutableSetOf()) { it.name } + TASK_LIST_TOOL_NAME
        val localized = listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH).map { locale ->
            val config = android.content.res.Configuration(app.resources.configuration).apply { setLocale(locale) }
            val resources = app.createConfigurationContext(config).resources
            val ids = ToolCategory.entries.flatMap { category ->
                resources.getStringArray(category.entries).map { item ->
                    val fields = item.split('|', limit = 3)
                    assertEquals(item, 3, fields.size)
                    assertTrue(item, fields.all(String::isNotBlank))
                    fields.first()
                }
            }
            assertEquals(ids, ids.distinct())
            assertEquals("Missing labels for $locale", emptySet<String>(), expected - ids.toSet())
            ids
        }
        assertEquals(localized.first(), localized.last())
    }

    @Test fun automationCreateRejectsScriptChangedDuringApproval() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val runtime = EntryPointAccessors.fromApplication(app, AutomationEntryPoint::class.java).automationRuntime()
        val entry = EntryPointAccessors.fromApplication(app, MediaAcceptanceEntryPoint::class.java)
        val factory = entry.chatToolRegistry() as CloudChatToolRegistryFactory
        val create = factory.candidates(SearchBudget()).single { it.name == "automation_create" }
        val scriptDir = File(app.filesDir, "development/scripts").apply { mkdirs() }
        val script = File(scriptDir, "script_automation_fixture.json")
        fun writeFixture(value: Int) {
            script.writeText("""{"name":"script_automation_fixture","description":"Fixture","allowed_tools":[],"source":"function main() { return $value; }"}""")
        }
        writeFixture(1)
        try {
            val hash = ScriptTools(scriptDir).list().single { it.name == "script_automation_fixture" }.hash
            val initial = runtime.dao.rules()
            var rounds = 0
            val gate = ApprovalGate(Approver { _, _, summary ->
                if (++rounds == 1) {
                    assertTrue(summary.contains(hash))
                    writeFixture(2)
                }
                true
            })
            val args = """{"name":"Fixture","trigger":"daily","time":"08:00","script":"script_automation_fixture"}"""
            val failure = runCatching { executeDraft(create, args, gate, "create-fixture") { true } }.exceptionOrNull()
            assertEquals("脚本已变化，请重新创建规则", failure?.message)
            assertEquals(1, rounds)
            assertEquals(initial, runtime.dao.rules())
        } finally {
            script.delete()
        }
    }

    @Test fun automationReRegistersAnAlarmFromTheDurableRule() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        // Robolectric's unit-test app does not run the APK's merged AndroidX Startup provider.
        if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
        val runtime = EntryPointAccessors.fromApplication(app, AutomationEntryPoint::class.java).automationRuntime()
        val clock = Clock.fixed(Instant.parse("2038-01-05T07:55:00Z"), ZoneOffset.UTC)
        val planned = Instant.parse("2038-01-05T08:00:00Z")
        val row = RuleSpec.preset(TemplateKind.MORNING, "Fixture").row(clock.millis())
        runtime.dao.insertRule(row)
        val alarm = app.getSystemService(AlarmManager::class.java)
        val shadow = shadowOf(alarm)
        val pending = PendingIntent.getBroadcast(app, 0, Intent(app, AutomationReceiver::class.java)
            .setAction("dev.aiharness.automation.ALARM").setData(Uri.parse("aih-automation://rule/${row.id}")),
            PendingIntent.FLAG_IMMUTABLE)
        runtime.inspect(clock)
        assertEquals(planned.toEpochMilli(), shadow.scheduledAlarms.single { it.operation == pending }.triggerAtTime)
        alarm.cancel(pending) // Simulates the platform dropping the in-memory alarm across a reboot.
        assertFalse(shadow.scheduledAlarms.any { it.operation == pending })
        runtime.inspect(clock)
        assertEquals(planned.toEpochMilli(), shadow.scheduledAlarms.single { it.operation == pending }.triggerAtTime)
        assertTrue(runtime.dao.runs(row.id, 1).isEmpty())
    }

    private fun assertValid(candidates: List<ToolDefinition>) {
        val names = candidates.map { it.name }
        assertEquals(names, names.distinct())
        assertTrue(candidates.filter { it.schema.description.isBlank() }.map { it.name }.toString(),
            candidates.none { it.schema.description.isBlank() })
    }
}
