package dev.aiharness.engine.cloud

import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.InetAddress
import java.net.Proxy
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenAiUrlPolicyTest {
    @Test fun acceptsOnlyUnambiguousLocalHttpAndValidHttps() {
        listOf(
            "http://10.0.0.1:8080/v1", "http://10.0.2.2:8080/v1", "http://172.16.0.12/v1",
            "http://172.31.255.253/v1", "http://192.168.100.1/v1", "http://127.0.0.1:11434/v1",
            "http://localhost:11434/v1", "http://[::1]:8000/v1", "http://[FC01::30]:8000/v1",
            "http://[fd00:db8::a]:8000/v1", "https://example.org/v1", "https://8.8.8.8/v1",
        ).forEach { assertTrue(OpenAiUrlPolicy.isAllowed(it), it) }
        listOf(
            "http://8.8.8.8/v1", "http://example.org/v1", "http://model.local/v1", "http://localhost./v1",
            "http://localhost.example.org/v1", "http://100.64.0.1/v1", "http://169.254.169.254/v1",
            "http://172.15.1.2/v1", "http://172.32.1.2/v1", "http://0.0.0.0/v1",
            "http://127.1/v1", "http://2130706433/v1", "http://0x7f000001/v1", "http://0177.0.0.1/v1",
            "http://127.00.0.1/v1", "http://192.168.257/v1", "http://192.168.1.256/v1", "http://192.168.1.2./v1",
            "http://%31%32%37.0.0.1/v1", "http://１２７.０.０.１/v1", "http://[::ffff:c0a8:3]/v1",
            "http://[::ffff:192.168.0.3]/v1", "http://[fe80::2%25eth0]/v1", "http://[2001:db8::1]/v1",
            "http://fd00::2/v1", "http://[fd00::2%25eth0]/v1", "http://192.168.1.2:65536/v1", "http://192.168.1.2:0/v1",
            "http://192.168.1.2:00080/v1", "http://192.168.1.2:/v1", "http://192.168.1.2:-1/v1",
            "http://user@192.168.1.2/v1", "http://192.168.1.2@public.example/v1", "https://@example.org/v1",
            "https://user:secret@example.org/v1", "https://example.org/v1?auth=x", "https://example.org/v1#fragment",
            "http://192.168.1.2\\@example.org/v1", "http:\\\\192.168.1.2/v1",
        ).forEach { assertFalse(OpenAiUrlPolicy.isAllowed(it), it) }
    }

    @Test fun localTransportPinsTheLiteralAndPreservesPortAndAuthority() {
        for (base in listOf("http://192.168.3.25:8079/v1", "http://[FD00::12]:8079/v1")) {
            val endpoint = assertNotNull(OpenAiUrlPolicy.parse(base))
            val client = endpoint.client(OkHttpClient())
            val request = endpoint.route(Request.Builder().url("$base/models").build())
            assertEquals(Proxy.NO_PROXY, client.proxy)
            assertEquals("localhost", request.url.host)
            assertEquals(8079, request.url.port)
            assertEquals(base.removePrefix("http://").removeSuffix("/v1"), request.header("Host"))
            assertEquals(InetAddress.getByName(endpoint.url.host), client.dns.lookup("localhost").single())
            assertFailsWith<java.net.UnknownHostException> { client.dns.lookup("elsewhere.example") }
            assertFailsWith<IllegalStateException> { endpoint.route(Request.Builder().url("http://192.168.3.26:8079/v1/models").build()) }
        }
    }

    @Test fun httpsTransportDisablesRedirectsAndRejectsAnExplicitDowngrade() {
        val endpoint = assertNotNull(OpenAiUrlPolicy.parse("https://gateway.example/v1"))
        val client = endpoint.client(OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build())
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFailsWith<IllegalStateException> {
            endpoint.route(Request.Builder().url("http://gateway.example:443/v1/models").build())
        }
    }

    @Test fun discoveryAndAdapterListShareDirectTransportWithoutRequiringAKey() = runTest {
        MockWebServer().use { server ->
            val base = "http://127.0.0.1:${server.port}/v1"
            val inherited = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)))
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = error("unexpected external DNS")
                }).build()
            repeat(2) { server.enqueue(MockResponse().setBody("""{"data":[{"id":"m1"}]}""")) }
            val discovered = ModelDiscovery(inherited).discover(base, ProviderProtocol.OPENAI)
            assertEquals("m1", discovered.models.single().id)
            assertEquals(base, discovered.baseUrlUsed)
            assertEquals("m1", OpenAiCompatAdapter(OpenAiCompatConfig(base), inherited).listModels().single().id)
            repeat(2) {
                val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("/v1/models", request.path)
                assertEquals("127.0.0.1:${server.port}", request.getHeader("Host"))
                assertNull(request.getHeader("Authorization"))
            }
        }
    }

    @Test fun crossOriginRedirectNeverReceivesCredentials() = runTest {
        MockWebServer().use { source -> MockWebServer().use { target ->
            val base = "http://127.0.0.1:${source.port}/v1"
            val key = "private-key"
            val extraHeaders = mapOf("X-Provider-Key" to "custom-key")
            target.enqueue(MockResponse().setBody("""{"data":[{"id":"not-local"}]}"""))
            repeat(2) {
                source.enqueue(MockResponse().setResponseCode(307).setHeader("Location", target.url("/stolen")))
            }
            val discovered = ModelDiscovery().discover(base, ProviderProtocol.OPENAI, { key }, extraHeaders)
            assertTrue(discovered.manualFallback)
            val adapter = OpenAiCompatAdapter(OpenAiCompatConfig(base, { key }, extraHeaders = extraHeaders))
            assertEquals(307, assertFailsWith<OpenAiCompatException> { adapter.listModels() }.failure.rawStatus)
            assertEquals(0, target.requestCount)
            assertEquals(2, source.requestCount)
            repeat(2) {
                val request = assertNotNull(source.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("Bearer $key", request.getHeader("Authorization"))
                assertEquals("custom-key", request.getHeader("X-Provider-Key"))
            }
        } }
    }
}
