package dev.aiharness.engine.mail

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test
import kotlin.test.*

class GraphMailTest {
    @Test fun graphRequests() = runTest {
        MockWebServer().use { server ->
            val account = MailAccount("a", "合成", "sender@example.test", MailPreset.OUTLOOK)
            val graph = GraphMailProvider(OkHttpClient(), MailTokenProvider { "fixture-bearer" }, server.url("/v1.0/"))
            val delta = server.url("/v1.0/me/mailFolders/inbox/messages/delta?cursor=fixture")
            val message = """{"id":"msg/1","subject":"合成主题","body":{"contentType":"text","content":"合成正文"},"from":{"emailAddress":{"address":"author@example.test"}}}"""
            fun json(body: String) = server.enqueue(MockResponse().setBody(body))
            json("""{"value":[$message],"@odata.deltaLink":"$delta"}""")
            val page = graph.fetch(account, "inbox", MailCursor(), 20)
            val key = page.messages.single().key
            assertEquals("合成正文", page.messages.single().body)
            assertEquals(delta.toString(), page.cursor.graphLink)
            val list = server.takeRequest()
            assertEquals("Bearer fixture-bearer", list.getHeader("Authorization"))
            assertTrue(list.path!!.startsWith("/v1.0/me/mailFolders/inbox/messages/delta?"))
            json(message)
            assertEquals("author@example.test", graph.read(account, key).from)
            assertEquals("/v1.0/me/messages/msg%2F1", server.takeRequest().path)
            json("""{"value":[{"@odata.type":"#microsoft.graph.fileAttachment","id":"att/1","name":"a.txt","size":3}]}""")
            val attachment = graph.attachments(account, key).single()
            assertEquals("a.txt", attachment.name)
            assertTrue(server.takeRequest().path!!.startsWith("/v1.0/me/messages/msg%2F1/attachments"))
            json("abc")
            assertContentEquals("abc".toByteArray(), graph.attachmentBytes(account, key, attachment.id))
            assertEquals("/v1.0/me/messages/msg%2F1/attachments/att%2F1/\$value", server.takeRequest().path)
            server.enqueue(MockResponse().setResponseCode(202))
            graph.send(account, OutgoingMail(listOf("to@example.test"), "标题", "内容", listOf(OutgoingAttachment("a.txt", "text/plain", "abc".toByteArray()))))
            val send = server.takeRequest()
            assertEquals("POST", send.method)
            assertEquals("/v1.0/me/sendMail", send.path)
            assertContains(send.body.readUtf8(), "YWJj")
            assertFailsWith<MailFailure> { graph.fetch(account, "inbox", MailCursor(graphLink = "https://example.test/v1.0/me/messages"), 20) }
        }
    }

    @Test fun pkceExchangeAndRefresh() = runTest {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", GraphOAuth.challenge(verifier))
        MockWebServer().use { server ->
            val oauth = GraphOAuth(OkHttpClient(), GraphOAuthConfig("fixture-client", "fixture-app://oauth"), server.url("/tenant/"), now = { 1000 })
            val pkce = PkceRequest(verifier, "fixture-state")
            val auth = oauth.authorizationUrl(pkce)
            assertEquals("fixture-state", auth.queryParameter("state"))
            assertEquals("S256", auth.queryParameter("code_challenge_method"))
            assertFalse(verifier in auth.toString())
            assertFailsWith<MailFailure> { oauth.exchange("fixture-code", pkce, "wrong") }
            server.enqueue(MockResponse().setBody("""{"access_token":"fixture-access","refresh_token":"fixture-refresh","expires_in":3600}"""))
            val tokens = oauth.exchange("fixture-code", pkce, "fixture-state")
            val exchange = server.takeRequest().body.readUtf8()
            assertContains(exchange, "grant_type=authorization_code")
            assertContains(exchange, "code_verifier=$verifier")
            assertEquals(3_601_000L, tokens.expiresAt)
            server.enqueue(MockResponse().setBody("""{"access_token":"fixture-new","expires_in":3600}"""))
            val refreshed = oauth.refresh(tokens.refreshToken!!)
            val refresh = server.takeRequest().body.readUtf8()
            assertContains(refresh, "grant_type=refresh_token")
            assertContains(refresh, "refresh_token=fixture-refresh")
            assertEquals("fixture-refresh", refreshed.refreshToken)
            assertFalse(refreshed.toString().contains("fixture-new"))
        }
    }
}
