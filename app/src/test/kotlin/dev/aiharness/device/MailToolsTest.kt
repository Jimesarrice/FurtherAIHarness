package dev.aiharness.device

import dev.aiharness.agent.*
import dev.aiharness.core.engine.*
import dev.aiharness.engine.mail.*
import java.io.File
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class MailToolsTest {
    @get:Rule val temp = TemporaryFolder()
    private val account = MailAccount("acc", "测试账户", "sender@example.test", MailPreset.QQ)
    private val original = MailMessage(MailKey("INBOX", "4:1"), "主题", "author@example.test", "需要引用的原文")
    private val events = mutableListOf<Triple<String, List<String>, MailAuditResult>>()
    private val sent = mutableListOf<OutgoingMail>()
    private var failure = false
    private val fake = object : MailProvider {
        override suspend fun folders(account: MailAccount): List<String> = error("unused")
        override suspend fun fetch(account: MailAccount, folder: String, cursor: MailCursor, limit: Int): MailPage = error("unused")
        override suspend fun read(account: MailAccount, key: MailKey): MailMessage = error("unused")
        override suspend fun attachments(account: MailAccount, key: MailKey) = listOf(MailAttachment("a", "fixture.txt", "text/plain", 3))
        override suspend fun attachmentBytes(account: MailAccount, key: MailKey, attachmentId: String) = "abc".toByteArray()
        override suspend fun markRead(account: MailAccount, key: MailKey): Unit = error("read must not change flags")
        override suspend fun send(account: MailAccount, mail: OutgoingMail) {
            if (failure) error("synthetic-credential-in-provider-exception")
            sent += mail
        }
    }
    private fun tools() = MailTools(SafeFileSystem(temp.root), { listOf(account) }, { account.takeIf { a -> a.id == it } },
        { _, _, _, _ -> listOf(original) }, { _, k -> original.takeIf { k == it.key } }, { _, _, _ -> listOf(original) }, { fake },
        { alias, domains, status -> events += Triple(alias, domains, status) }).definitions.associateBy { it.name }

    private suspend fun run(tool: ToolDefinition, json: String, gate: ApprovalGate, allowSend: Boolean = true): ToolResult {
        val engine = object : CompletionEngine {
            override val id = "fixture"
            private var round = 0
            override fun stream(request: GenerateRequest) = flow {
                if (round++ == 0) {
                    emit(StreamChunk.BlockEnd(0, ContentBlock.ToolCall("call", tool.name, json)))
                    emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))
                } else emit(StreamChunk.Finish(FinishReason.STOP))
            }
            override suspend fun stop() = Unit
        }
        return AgentLoop(engine, ToolRegistry(listOf(tool)), approval = gate, onDevice = true,
            authorizeResolvedEgress = { recipient, _, sources ->
                assertTrue("example.test" in recipient.label)
                assertTrue(if (tool.name == "mail_reply") LocalContentSource.MAIL in sources
                    else LocalContentSource.DOCUMENT in sources && LocalContentSource.FILE_PATH in sources)
                allowSend
            })
            .run(GenerateRequest("fixture", listOf(ChatMessage(Role.USER, "fixture")), tools = listOf(tool.schema)))
            .toList().filterIsInstance<AgentEvent.ToolExecuted>().single().result
    }

    @Test fun sendRequiresBothConfirmationsAndBiometricsEvenInFullMode() = runBlocking {
        val tool = tools().getValue("mail_send")
        val file = File(temp.root, "测试附件.txt").apply { writeText("approved bytes") }
        val json = """{"account_id":"acc","to":["to@example.test"],"subject":"合成主题","body":"合成正文","attachment_paths":["测试附件.txt"],"authorization_code":"synthetic-credential-do-not-display"}"""
        assertEquals(2, tool.approvalLevel!!.invoke(json))
        assertTrue(tool.requiresBiometric && tool.requiresConfirmation)
        assertTrue(tool.executor.execute(json).isError)
        assertTrue(run(tool, json, ApprovalGate(mode = { ApprovalMode.FULL })).isError)
        assertTrue(run(tool, json, ApprovalGate(Approver { _, _, _ -> true }, mode = { ApprovalMode.FULL })).isError)
        assertTrue(sent.isEmpty())
        val previews = mutableListOf<String>()
        var biometric = 0
        val result = run(tool, json, ApprovalGate(Approver { _, _, preview ->
            assertTrue(sent.isEmpty()); previews += preview
            file.writeText("replacement bytes")
            true
        }, mode = { ApprovalMode.FULL }, biometricApprover = BiometricApprover { _, _, _ -> biometric++; true }))
        assertFalse(result.isError)
        assertEquals(1, previews.size)
        assertEquals(1, biometric)
        assertTrue(previews.all { "to@example.test" in it && "合成主题" in it && "合成正文" in it && file.name in it && "synthetic-credential" !in it })
        assertEquals("approved bytes", sent.single().attachments.single().bytes.decodeToString())
        assertEquals(Triple("测试账户", listOf("example.test"), MailAuditResult.ACCEPTED), events.last())
        assertFalse(events.toString().contains("合成正文"))
    }

    @Test fun replyQuotesOriginalAndTransportExceptionsAreNotReturned() = runBlocking {
        val tool = tools().getValue("mail_reply")
        val json = """{"account_id":"acc","folder":"INBOX","message_id":"4:1","body":"回复"}"""
        val gate = ApprovalGate(Approver { _, _, preview -> assertContains(preview, "引用原文"); true },
            biometricApprover = BiometricApprover { _, _, _ -> true })
        assertTrue(run(tool, json, gate, allowSend = false).authorizationDenied)
        assertTrue(sent.isEmpty())
        assertFalse(run(tool, json, gate).isError)
        assertEquals(listOf("author@example.test"), sent.single().to)
        assertContains(sent.single().body, "> 需要引用的原文")
        failure = true
        val result = run(tool, json, gate)
        assertTrue(result.isError)
        assertFalse(result.content.contains("synthetic-credential"))
        assertEquals(MailAuditResult.UNCERTAIN, events.last().third)
    }

    @Test fun readAndSearchCarryMailProvenanceAndAttachmentSaveNeverOverwrites() = runBlocking {
        val tools = tools()
        val read = tools.getValue("mail_read")
        val json = """{"account_id":"acc","folder":"INBOX","message_id":"4:1","attachment_id":"a","destination":"new.txt"}"""
        val result = read.executor.execute(json)
        assertFalse(result.isError)
        assertEquals(setOf(LocalContentSource.MAIL), result.localSources)
        assertEquals("abc", File(temp.root, "new.txt").readText())
        assertTrue(read.executor.execute(json).isError)
        assertTrue(read.executor.execute(json.replace("new.txt", "../escape.txt")).isError)
        val search = tools.getValue("mail_search").executor.execute("""{"account_id":"acc","query":"引用"}""")
        assertContains(search.content, "需要引用的原文")
        assertEquals(setOf(LocalContentSource.MAIL), search.localSources)
    }
}
