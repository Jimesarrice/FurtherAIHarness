package dev.aiharness.engine.cloud

import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException

/** OpenAI-compatible bases only. HTTP requires an explicit, unambiguous local address. */
object OpenAiUrlPolicy {
    fun isAllowed(baseUrl: String): Boolean = parse(baseUrl) != null

    internal fun parse(baseUrl: String): OpenAiEndpoint? {
        val raw = baseUrl.trim()
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("https", "http") || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || '\\' in raw) return null
        val host = uri.host ?: return null
        val authority = uri.rawAuthority ?: return null
        val port = uri.port
        if (port != -1 && port !in 1..65535) return null
        if (authority != host + (if (port == -1) "" else ":$port")) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (uri.scheme == "https") return OpenAiEndpoint(url, null, authority)

        val address = when {
            host.equals("localhost", ignoreCase = true) -> InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            ipv4.matches(host) -> {
                val octets = host.split('.').map(String::toInt)
                if (octets.any { it > 255 }) return null
                val (a, b) = octets
                val local = a == 10 || a == 172 && b in 16..31 || a == 192 && b == 168 || host == "127.0.0.1"
                if (!local || url.host != host) return null
                InetAddress.getByAddress(octets.map(Int::toByte).toByteArray())
            }
            ipv6.matches(host) -> {
                // URI has already parsed the literal. No DNS names, zone IDs, or mapped IPv4.
                val literal = host.removeSurrounding("[", "]")
                val ip = runCatching { InetAddress.getByName(literal) as? Inet6Address }.getOrNull() ?: return null
                if (!ip.isLoopbackAddress && (ip.address[0].toInt() and 0xfe) != 0xfc) return null
                ip
            }
            else -> return null
        }
        return OpenAiEndpoint(url, address, authority)
    }

    private val ipv4 = Regex("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}")
    private val ipv6 = Regex("\\[[0-9a-fA-F:]+]")
}

internal class OpenAiEndpoint(
    val url: HttpUrl,
    private val localAddress: InetAddress?,
    private val authority: String,
) {
    val baseUrl = "${url.scheme}://$authority${url.encodedPath.trimEnd('/')}"

    fun client(template: OkHttpClient): OkHttpClient {
        val builder = template.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE)
        localAddress?.let { address ->
            // Android's existing cleartext rule matches the URL host, not the socket address.
            // Use its localhost slot ONLY on this per-origin client. The socket is pinned to
            // the validated literal, not system DNS, and can never go through an HTTP proxy.
            builder.proxy(Proxy.NO_PROXY)
                .proxyAuthenticator(Authenticator.NONE)
                .cache(null)
                .cookieJar(CookieJar.NO_COOKIES)
                .connectionPool(ConnectionPool())
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        if (hostname != POLICY_HOST) throw UnknownHostException(hostname)
                        return listOf(address)
                    }
                })
        }
        return builder.build()
    }

    fun route(request: Request): Request {
        val target = request.url
        check(target.scheme == url.scheme && target.host == url.host && target.port == url.port)
        if (localAddress == null) return request
        return request.newBuilder()
            .url(target.newBuilder().host(POLICY_HOST).build())
            .header("Host", authority)
            .build()
    }

    private companion object {
        const val POLICY_HOST = "localhost"
    }
}
