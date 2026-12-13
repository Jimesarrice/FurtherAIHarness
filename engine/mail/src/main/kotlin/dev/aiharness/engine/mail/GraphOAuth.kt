package dev.aiharness.engine.mail

import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl

class GraphOAuthConfig(val clientId: String, val redirectUri: String) {
    init { require(clientId.isNotBlank() && java.net.URI(redirectUri).isAbsolute) { "OAuth 配置无效" } }
}
class PkceRequest(val verifier: String, val state: String)
class GraphTokens(val accessToken: String, val refreshToken: String?, val expiresAt: Long)

class GraphOAuth(
    client: OkHttpClient,
    private val config: GraphOAuthConfig,
    private val authority: HttpUrl = "https://login.microsoftonline.com/common/oauth2/v2.0/".toHttpUrl(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val http = client.mailClient()

    fun authorizationUrl(pkce: PkceRequest): HttpUrl = authority.endpoint("authorize").newBuilder()
        .addQueryParameter("response_type", "code").addQueryParameter("response_mode", "query")
        .addQueryParameter("client_id", config.clientId).addQueryParameter("redirect_uri", config.redirectUri)
        .addQueryParameter("scope", SCOPES).addQueryParameter("state", pkce.state)
        .addQueryParameter("code_challenge_method", "S256").addQueryParameter("code_challenge", challenge(pkce.verifier)).build()

    suspend fun exchange(code: String, pkce: PkceRequest, returnedState: String): GraphTokens {
        if (code.isBlank() || pkce.state.isBlank() || !MessageDigest.isEqual(pkce.state.toByteArray(), returnedState.toByteArray())) {
            throw MailFailure(MailError.AUTH)
        }
        challenge(pkce.verifier)
        return token(form().add("grant_type", "authorization_code").add("redirect_uri", config.redirectUri)
            .add("code", code).add("code_verifier", pkce.verifier).build(), null)
    }

    suspend fun refresh(refreshToken: String): GraphTokens = token(form().add("grant_type", "refresh_token")
        .add("refresh_token", refreshToken).build(), refreshToken)

    private fun form() = FormBody.Builder().add("client_id", config.clientId).add("scope", SCOPES)
    private suspend fun token(form: FormBody, previousRefresh: String?): GraphTokens = withContext(Dispatchers.IO) {
        val data = http.mailRequest(Request.Builder().url(authority.endpoint("token")).post(form).build()) {
            if (it.code in 400..499 && it.code != 429) throw MailFailure(MailError.AUTH)
            it.checkedJson()
        }
        val access = data.text("access_token")?.takeIf(String::isNotBlank) ?: throw MailFailure(MailError.INVALID_RESPONSE)
        val seconds = data.text("expires_in")?.toLongOrNull()?.takeIf { it in 1..604800 }
            ?: throw MailFailure(MailError.INVALID_RESPONSE)
        GraphTokens(access, data.text("refresh_token")?.takeIf(String::isNotBlank) ?: previousRefresh, now() + seconds * 1000)
    }

    companion object {
        private const val SCOPES = "offline_access https://graph.microsoft.com/Mail.ReadWrite https://graph.microsoft.com/Mail.Send"
        private val encoder = Base64.getUrlEncoder().withoutPadding()
        private val random = SecureRandom()
        fun newRequest(): PkceRequest {
            fun nonce() = encoder.encodeToString(ByteArray(32).also(random::nextBytes))
            return PkceRequest(nonce(), nonce())
        }
        fun challenge(verifier: String): String {
            require(verifier.matches(Regex("[A-Za-z0-9._~-]{43,128}"))) { "PKCE verifier 格式无效" }
            return encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        }
    }
}

// A dedicated client must not inherit body/header logging interceptors or an HTTP authenticator.
internal fun OkHttpClient.mailClient(): OkHttpClient = newBuilder().apply {
    interceptors().clear()
    networkInterceptors().clear()
}.eventListener(EventListener.NONE).authenticator(Authenticator.NONE).cache(null)
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()

internal fun HttpUrl.endpoint(vararg segments: String): HttpUrl = newBuilder().apply {
    segments.forEach(::addPathSegment)
}.build()

internal inline fun <T> OkHttpClient.mailRequest(request: Request, send: Boolean = false, parse: (Response) -> T): T = try {
    newCall(request).execute().use(parse)
} catch (_: IOException) {
    if (send) throw MailFailure(MailError.SEND_UNCERTAIN)
    throw MailFailure(MailError.NETWORK, retryable = true)
} catch (_: IllegalArgumentException) {
    throw MailFailure(MailError.INVALID_RESPONSE)
}

internal fun Response.checkMailStatus(send: Boolean = false) {
    if (isSuccessful) return
    throw when (code) {
        401, 403 -> MailFailure(MailError.AUTH)
        404 -> MailFailure(MailError.NOT_FOUND)
        429 -> MailFailure(MailError.UNAVAILABLE, retryable = !send)
        in 500..599 -> if (send) MailFailure(MailError.SEND_UNCERTAIN) else MailFailure(MailError.NETWORK, retryable = true)
        else -> MailFailure(MailError.INVALID_RESPONSE)
    }
}

internal fun Response.checkedJson(): JsonObject {
    checkMailStatus()
    val bytes = body?.byteStream()?.readMailBytes(12 * 1024 * 1024) ?: throw MailFailure(MailError.INVALID_RESPONSE)
    return (Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject) ?: throw MailFailure(MailError.INVALID_RESPONSE)
}
internal fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.objectAt(name: String): JsonObject? = this[name] as? JsonObject
internal fun JsonObject.objects(): List<JsonObject> = (this["value"] as? JsonArray)?.map {
    it as? JsonObject ?: throw MailFailure(MailError.INVALID_RESPONSE)
} ?: throw MailFailure(MailError.INVALID_RESPONSE)
