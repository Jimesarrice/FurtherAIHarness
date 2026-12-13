package dev.aiharness.ui.mail

import dev.aiharness.engine.mail.*
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class MailScreenModelsTest {
    private val account = MailAccount("fixture", "Mailbox", "owner@example.test", MailPreset.QQ)
    private val key = MailKey("INBOX", "one")

    @Test fun `imap validates fields and clears input before testing or saving`() = runBlocking {
        var tested = 0
        var saved = 0
        var editor = "synthetic-input"
        val model = MailAccountFormModel(
            testConnection = { _, _ ->
                tested++
                assertTrue(editor.isEmpty())
                throw MailFailure(MailError.AUTH)
            },
            saveAccount = { _, _ ->
                saved++
                assertTrue(editor.isEmpty())
            },
            newId = { account.id },
        )
        fun consume() = editor.also { editor = "" }
        assertEquals(MailFormResult.Invalid, model.submit(test = true, takeCode = ::consume))
        assertEquals(0, tested)
        assertTrue(editor.isEmpty())
        model.alias = account.alias
        model.address = account.address
        editor = "synthetic-input"
        assertEquals(MailFormResult.Failed(MailError.AUTH), model.submit(test = true, takeCode = ::consume))
        assertEquals(1, tested)
        assertEquals(0, saved)
        editor = "synthetic-input"
        assertEquals(MailFormResult.Success, model.submit(test = false, takeCode = ::consume))
        assertEquals(1, saved)
    }

    @Test fun `unexpected connection failures expose only stable error`() = runBlocking {
        val model = MailAccountFormModel({ _, _ -> throw IllegalStateException("untrusted server details") }, { _, _ -> error("unused") })
        model.alias = account.alias
        model.address = account.address
        assertEquals(MailFormResult.Failed(MailError.UNAVAILABLE), model.submit(test = true, takeCode = { "synthetic-input" }))
    }

    @Test fun `outlook rejects wrong missing and replayed state and saves only once`() = runBlocking {
        val request = PkceRequest("v".repeat(43), "synthetic-state")
        val config = GraphOAuthConfig("fixture", "test-harness://oauth/mail")
        var exchanged = 0
        var saved = 0
        val model = OutlookAuthorizationModel(
            buildUrl = { _, _ -> "https://example.test/authorize" },
            exchange = { _, _, proof, state ->
                exchanged++
                assertSame(request, proof)
                assertEquals(request.state, state)
                GraphTokens("synthetic-token", null, 1)
            },
            save = { added, _, _ ->
                saved++
                assertEquals(MailPreset.OUTLOOK, added.preset)
            },
            newRequest = { request },
        )
        assertEquals(MailFormResult.Invalid, model.complete("synthetic-code", request.state))
        assertNotNull(model.begin(account.copy(preset = MailPreset.OUTLOOK), config))
        for (bad in listOf(null, "", "other")) {
            assertEquals(MailFormResult.Invalid, model.complete("synthetic-code", bad))
        }
        assertEquals(0, exchanged)
        assertEquals(0, saved)
        assertEquals(MailFormResult.Success, model.complete("synthetic-code", request.state))
        assertEquals(MailFormResult.Invalid, model.complete("synthetic-code", request.state))
        assertEquals(1, exchanged)
        assertEquals(1, saved)
        assertNotNull(model.begin(account.copy(preset = MailPreset.OUTLOOK), config))
        model.cancel()
        assertEquals(MailFormResult.Invalid, model.complete("synthetic-code", request.state))
        assertEquals(1, saved)
    }

    @Test fun `outlook cancellation during exchange prevents saving and expired callbacks never exchange`() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        var time = 0L
        var exchanged = 0
        var saved = 0
        val model = OutlookAuthorizationModel(
            buildUrl = { _, _ -> "fixture" },
            exchange = { _, _, _, _ ->
                exchanged++
                started.complete(Unit)
                finish.await()
                GraphTokens("synthetic-token", null, 0)
            },
            save = { _, _, _ -> saved++ },
            newRequest = { PkceRequest("v".repeat(43), "fixture-state") },
            now = { time },
        )
        val outlook = account.copy(preset = MailPreset.OUTLOOK)
        val config = GraphOAuthConfig("fixture", "test-harness://oauth/mail")
        assertNotNull(model.begin(outlook, config))
        val authorization = async { model.complete("synthetic-code", "fixture-state") }
        started.await()
        model.cancel()
        finish.complete(Unit)
        assertEquals(MailFormResult.Invalid, authorization.await())
        assertEquals(0, saved)
        assertNotNull(model.begin(outlook, config))
        time += 11 * 60_000
        assertEquals(MailFormResult.Invalid, model.complete("synthetic-code", "fixture-state"))
        assertEquals(1, exchanged)
        assertEquals(0, saved)
    }

    @Test fun `outlook matching callback without code ends request without writing`() = runBlocking {
        val model = OutlookAuthorizationModel({ _, _ -> "fixture" }, { _, _, _, _ -> error("unused") }, { _, _, _ -> error("unused") },
            newRequest = { PkceRequest("v".repeat(43), "fixture-state") })
        assertNotNull(model.begin(account.copy(preset = MailPreset.OUTLOOK), GraphOAuthConfig("fixture", "test-harness://oauth/mail")))
        assertEquals(MailFormResult.Invalid, model.complete(null, "fixture-state"))
        assertEquals(MailFormResult.Invalid, model.complete("synthetic-code", "fixture-state"))
    }

    @Test fun `inbox reads the local list or search for selected account and folder`() = runBlocking {
        val other = account.copy(id = "second", preset = MailPreset.OUTLOOK)
        val listed = mutableListOf<Triple<String, String?, Int>>()
        val backend = object : MailInboxData {
            override suspend fun accounts() = listOf(account, other)
            override suspend fun localFolders(accountId: String) = listOf("Archive")
            override suspend fun list(accountId: String, folder: String?, offset: Int): List<MailMessage> {
                listed += Triple(accountId, folder, offset)
                return listOf(MailMessage(key, "Subject", account.address, ""))
            }
            override suspend fun search(accountId: String, query: String, folder: String?): List<MailMessage> {
                assertEquals(other.id, accountId)
                assertEquals("token", query)
                assertEquals("Archive", folder)
                return listOf(MailMessage(MailKey("Archive", "two"), "Found", account.address, "private body"))
            }
        }
        val model = MailInboxModel(backend)
        model.load()
        assertEquals(listOf(Triple<String, String?, Int>(account.id, null, 0)), listed)
        model.selectAccount(other.id)
        model.selectFolder("Archive")
        model.search(" token ")
        assertEquals(Triple(other.id, "Archive", 0), listed.last())
        assertEquals("Found", model.state.value.messages.single().subject)
        assertEquals("", model.state.value.messages.single().body)
    }

    @Test fun `draft replies use the local sender subject and quote, and selection accepts files only`() = runBlocking {
        val message = MailMessage(key, "Subject", "author@example.test", "first\nsecond", replyTo = "reply@example.test")
        val file = MailWorkspaceEntry("folder/a.txt", "a.txt", false)
        val folder = MailWorkspaceEntry("folder", "folder", true)
        val model = MailDraftModel({ account }, { _, _ -> message }, { listOf(file, folder) })
        model.open(account.id, key)
        assertEquals("reply@example.test", model.state.value.recipient)
        assertEquals("Re: Subject", model.state.value.subject)
        assertEquals("> first\n> second", model.state.value.replyQuote)
        model.editBody("local reply")
        model.filesAt("folder").forEach(model::addAttachment)
        model.addAttachment(file)
        assertEquals(listOf(file), model.state.value.attachments)
        assertEquals("local reply", model.state.value.body)
        model.removeAttachment(file.path)
        assertTrue(model.state.value.attachments.isEmpty())
    }

    @Test fun `reading uses a plain text value and only marks read on explicit action`() = runBlocking {
        val body = "<img src=https://example.test/image>\nType and markup stay literal."
        var marked = 0
        val model = MailReaderModel(
            read = { _, _ -> MailMessage(key, "Subject", account.address, body) },
            markRead = { _, _ -> marked++; true },
        )
        model.open(account.id, key)
        assertEquals(body, model.state.value.message?.plainBody)
        assertEquals(0, marked)
        model.markRead()
        assertTrue(model.state.value.message?.isRead == true)
        assertEquals(1, marked)
    }
}
