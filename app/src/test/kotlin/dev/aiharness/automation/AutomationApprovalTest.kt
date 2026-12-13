package dev.aiharness.automation

import dev.aiharness.agent.*
import dev.aiharness.core.data.automation.*
import dev.aiharness.core.engine.ToolSchema
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.*

class AutomationApprovalTest {
    @Test fun nestedWriteOnlyProducesDraftAndDenialIsSticky() = runBlocking {
        val fixture = File.createTempFile("automation-script", ".fixture").apply { delete() }
        try {
            val host = ScriptTools(fixture)
            val snapshot = ScriptTools.Script("script_fixture", "Fixture", kotlinx.serialization.json.JsonObject(emptyMap()),
                setOf("doc_write", "read_url"), """function main(a) { tools.call('doc_write',{title:'fixture',content:'draft-private'}); tools.call('read_url',{url:'https://example.invalid'}); return 'ignored'; }""")
            val script = ToolDefinition(ToolSchema("script_fixture", "fixture", "{}"), true,
                executor = object : ToolExecutor {
                    override suspend fun execute(argumentsJson: String) = error("unexpected")
                    override suspend fun executeWithTools(argumentsJson: String, invoker: ToolInvoker) = host.run(snapshot, argumentsJson, invoker)
                })
            var actual = 0
            val denied = mutableListOf<String>()
            val result = AutomationScriptBridge.run(script, "{}", { name -> definition(name, if (name == "doc_write") 2 else 0) { actual++ } }, { denied += it })
            assertEquals("SKIPPED", result.status)
            assertEquals("BACKGROUND_APPROVAL_DENIED", result.error)
            assertEquals(0, actual)
            assertEquals(listOf("doc_write", "read_url"), denied)
            assertEquals(listOf(DeferredStep("doc_write", """{"title":"fixture","content":"draft-private"}""")), result.drafts)
        } finally { fixture.deleteRecursively() }
    }

    @Test fun expiryIsRecheckedAfterApprovalAndWriteIsNotExecuted() = runBlocking {
        var reviews = 0
        var writes = 0
        var now = 100L
        val gate = ApprovalGate(Approver { _, _, _ -> reviews++; now = 200; true })
        val result = executeDraft(definition("doc_write", 2) { writes++ }, "{}", gate, "one") { now < 200 }
        assertEquals("AUTOMATION_DRAFT_EXPIRED", result.content)
        assertEquals(1, reviews)
        assertEquals(0, writes)
        assertFalse(executeDraft(definition("doc_write", 1) { writes++ }, "{}", gate, "two") { true }.isError)
        assertEquals(1, writes)
    }

    @Test fun fourToolsValidateInputsAndExposeExactApprovalLevels() = runBlocking {
        val fixture = object : AutomationActions {
            override suspend fun create(spec: RuleSpec) = spec.row(100)
            override suspend fun rules(): List<AutomationRule> = emptyList()
            override suspend fun runs(id: String, limit: Int): List<AutomationRun> = emptyList()
            override suspend fun setEnabled(id: String, enabled: Boolean) = true
        }
        val tools = AutomationTools(fixture).definitions.associateBy { it.name }
        assertEquals(mapOf("automation_create" to 2, "automation_list" to 0, "automation_run_log" to 0, "automation_disable" to 1),
            tools.mapValues { it.value.approvalLevel!!.invoke("{}") })
        val id = "00000000-0000-0000-0000-000000000001"
        val create = tools.getValue("automation_create")
        assertTrue(create.executor.execute("""{"name":"x","trigger":"daily","time":"24:00"}""").isError)
        assertTrue(create.executor.execute("""{"name":"x","trigger":"calendar","minutes":"10"}""").isError)
        assertFalse(create.executor.execute("""{"template":"morning"}""").isError)
        assertTrue(ApprovalGate(mode = { ApprovalMode.FULL }).decide(create, "{}") is PreToolDecision.Deny)
        assertTrue(tools.getValue("automation_list").executor.execute("""{"limit":1}""").isError)
        assertTrue(tools.getValue("automation_run_log").executor.execute("""{"rule_id":"$id","limit":101}""").isError)
        assertTrue(tools.getValue("automation_disable").executor.execute("""{"rule_id":"$id","enabled":"false"}""").isError)
        assertFalse(tools.getValue("automation_disable").executor.execute("""{"rule_id":"$id"}""").isError)
    }

    @Test fun stateProjectionKeepsCatchupAndDisabledRulesNeverShowNextAlarm() {
        val rule = RuleSpec.preset(TemplateKind.MORNING, "Fixture").row(1)
        val time = Instant.ofEpochMilli(100)
        val run = AutomationRun(rule.id, 50, 70, 90, "SUCCESS", true, null, "unread=1")
        val enabled = ruleStates(listOf(rule), mapOf(rule.id to time), listOf(run), false).single()
        assertEquals(time, enabled.next)
        assertTrue(enabled.inexact)
        assertEquals(run, enabled.recent)
        val disabled = ruleStates(listOf(rule.copy(enabled = false)), mapOf(rule.id to time), listOf(run), false).single()
        assertNull(disabled.next)
        assertFalse(disabled.inexact)
    }

    private fun definition(name: String, level: Int, execute: () -> Unit) = ToolDefinition(ToolSchema(name, "fixture", "{}"), level == 0,
        executor = ToolExecutor { execute(); ToolResult("ok") }, approvalLevel = { level })
}
