package dev.aiharness.ui.mail

import dev.aiharness.engine.mail.MailAccount
import dev.aiharness.engine.mail.MailKey
import dev.aiharness.engine.mail.MailMessage
import dev.aiharness.engine.mail.MailPreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** The UI builds the same arguments a model would pass to mail_send / mail_reply, so the tool's validation still applies. */
class MailDraftArgumentsTest {
    private val account = MailAccount("acc-1", "合成别名", "me@example.test", MailPreset.QQ)
    private val original = MailMessage(MailKey("INBOX", "7"), "合成主题", "sender@example.test", "原文第一行\n原文第二行")

    private fun model() = MailDraftModel(
        account = { id -> account.takeIf { it.id == id } },
        read = { _, key -> original.takeIf { it.key == key } },
        files = { emptyList() },
    )

    private fun parse(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    @Test fun `new mail arguments split recipients and carry the attachments`() = runBlocking {
        val m = model()
        m.open("acc-1", null)
        m.editTo("a@example.test, b@example.test；c@example.test")
        m.editSubject("合成标题")
        m.editBody("合成正文")
        m.addAttachment(MailWorkspaceEntry("docs/a.txt", "a.txt", false))
        val json = parse(m.arguments(null)!!)
        assertEquals("acc-1", (json["account_id"] as JsonPrimitive).content)
        assertEquals(listOf("a@example.test", "b@example.test", "c@example.test"), (json["to"] as JsonArray).map { (it as JsonPrimitive).content })
        assertEquals("合成标题", (json["subject"] as JsonPrimitive).content)
        assertEquals("合成正文", (json["body"] as JsonPrimitive).content)
        assertEquals(listOf("docs/a.txt"), (json["attachment_paths"] as JsonArray).map { (it as JsonPrimitive).content })
    }

    @Test fun `reply arguments name the original and never include the quote or recipient`() = runBlocking {
        val m = model()
        m.open("acc-1", original.key)
        m.editBody("我的回复")
        val json = parse(m.arguments(original.key)!!)
        assertEquals("INBOX", (json["folder"] as JsonPrimitive).content)
        assertEquals("7", (json["message_id"] as JsonPrimitive).content)
        assertEquals("我的回复", (json["body"] as JsonPrimitive).content)
        assertFalse(json.containsKey("to"))
        assertFalse(json.containsKey("subject"))
        assertFalse(json.toString().contains("原文第一行"), "the tool quotes the original itself")
    }

    @Test fun `no arguments before a sender is loaded or when the body is blank`() = runBlocking {
        val m = model()
        assertEquals(null, m.arguments(null))
        m.open("acc-1", null)
        m.editTo("a@example.test")
        m.editSubject("标题")
        m.editBody("   ")
        assertEquals(null, m.arguments(null))
        m.editBody("有内容")
        assertTrue(m.arguments(null) != null)
    }
}
