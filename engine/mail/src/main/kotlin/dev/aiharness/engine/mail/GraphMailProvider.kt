package dev.aiharness.engine.mail

import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

class GraphMailProvider(
    client: OkHttpClient,
    private val tokens: MailTokenProvider,
    private val base: HttpUrl = "https://graph.microsoft.com/v1.0/".toHttpUrl(),
) : MailProvider {
    private val http = client.mailClient()

    override suspend fun folders(account: MailAccount): List<String> =
        collection(account, base.endpoint("me", "mailFolders"), "id").map { it.id() }

    override suspend fun fetch(account: MailAccount, folder: String, cursor: MailCursor, limit: Int): MailPage {
        val endpoint = base.endpoint("me", "mailFolders", folder, "messages", "delta")
        val initial = endpoint.newBuilder().addQueryParameter("\$select", MESSAGE_FIELDS)
            .addQueryParameter("\$top", limit.coerceIn(1, 50).toString()).build()
        val url = cursor.graphLink?.let { checkedLink(it, endpoint) } ?: initial
        val reset = try {
            return delta(account, folder, endpoint, url, limit, reset = false)
        } catch (e: ExpiredDelta) {
            if (cursor.graphLink == null) throw MailFailure(MailError.INVALID_RESPONSE)
            true
        }
        return try { delta(account, folder, endpoint, initial, limit, reset) }
        catch (_: ExpiredDelta) { throw MailFailure(MailError.INVALID_RESPONSE) }
    }

    private suspend fun delta(account: MailAccount, folder: String, endpoint: HttpUrl, url: HttpUrl, limit: Int, reset: Boolean): MailPage {
        val data = request(account, url, pageSize = limit) {
            if (it.code == 410) throw ExpiredDelta()
            it.checkedJson()
        }
        val next = data.text("@odata.nextLink")
        val link = checkedLink(next ?: data.text("@odata.deltaLink") ?: throw MailFailure(MailError.INVALID_RESPONSE), endpoint)
        val messages = linkedMapOf<String, MailMessage>()
        val removed = linkedSetOf<String>()
        data.objects().forEach { row ->
            val id = row.id()
            if ("@removed" in row) { messages.remove(id); removed += id }
            else { removed.remove(id); messages[id] = row.message(folder) }
        }
        return MailPage(messages.values.toList(), MailCursor(graphLink = link.toString()), next != null, reset, removed.toList())
    }

    override suspend fun read(account: MailAccount, key: MailKey): MailMessage =
        request(account, messageUrl(key), parse = Response::checkedJson).message(key.folder)

    override suspend fun attachments(account: MailAccount, key: MailKey): List<MailAttachment> = collection(
        account, messageUrl(key).endpoint("attachments"), "id,name,contentType,size",
    ).filter { it.text("@odata.type") == "#microsoft.graph.fileAttachment" }.map {
        MailAttachment(it.id(), it.text("name") ?: "attachment", it.text("contentType") ?: "application/octet-stream", it.text("size")?.toLongOrNull())
    }

    override suspend fun attachmentBytes(account: MailAccount, key: MailKey, attachmentId: String): ByteArray =
        request(account, messageUrl(key).endpoint("attachments", attachmentId, "\$value")) {
            it.checkMailStatus()
            it.body?.byteStream()?.readMailBytes(MAX_ATTACHMENT_BYTES) ?: throw MailFailure(MailError.INVALID_RESPONSE)
        }

    override suspend fun markRead(account: MailAccount, key: MailKey) {
        request(account, messageUrl(key), method = "PATCH", content = buildJsonObject { put("isRead", true) }) { it.checkMailStatus() }
    }

    override suspend fun send(account: MailAccount, mail: OutgoingMail) {
        // Simple Graph send supports small file attachments; large ones need an upload session.
        if (mail.attachments.sumOf { it.bytes.size.toLong() } > 2 * 1024 * 1024) throw MailFailure(MailError.LIMIT)
        val message = buildJsonObject {
            put("subject", mail.subject)
            put("body", buildJsonObject { put("contentType", "Text"); put("content", mail.body) })
            put("toRecipients", buildJsonArray { mail.to.forEach { address -> add(buildJsonObject {
                put("emailAddress", buildJsonObject { put("address", address) })
            }) } })
            if (mail.attachments.isNotEmpty()) put("attachments", buildJsonArray { mail.attachments.forEach { file -> add(buildJsonObject {
                put("@odata.type", "#microsoft.graph.fileAttachment")
                put("name", file.name); put("contentType", file.contentType)
                put("contentBytes", Base64.getEncoder().encodeToString(file.bytes))
            }) } })
        }
        // Use the exact approved recipient list. Graph /reply can derive recipients from server-side Reply-To.
        request(account, base.endpoint("me", "sendMail"), method = "POST", content = buildJsonObject { put("message", message) }, send = true) {
            it.checkMailStatus(send = true)
            if (it.code != 202) throw MailFailure(MailError.SEND_UNCERTAIN)
        }
    }

    private suspend fun collection(account: MailAccount, endpoint: HttpUrl, fields: String): List<JsonObject> {
        var url: HttpUrl? = endpoint.newBuilder().addQueryParameter("\$select", fields).build()
        val objects = mutableListOf<JsonObject>()
        val visited = hashSetOf<HttpUrl>()
        while (url != null) {
            if (!visited.add(url) || visited.size > 100) throw MailFailure(MailError.LIMIT)
            val page = request(account, url, parse = Response::checkedJson)
            objects += page.objects()
            url = page.text("@odata.nextLink")?.let { checkedLink(it, endpoint) }
        }
        return objects
    }

    private fun checkedLink(link: String, endpoint: HttpUrl): HttpUrl {
        val parsed = link.toHttpUrlOrNull() ?: throw MailFailure(MailError.INVALID_RESPONSE)
        if (link.length > 16_384 || parsed.scheme != endpoint.scheme || parsed.host != endpoint.host || parsed.port != endpoint.port ||
            parsed.encodedPath != endpoint.encodedPath || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
            parsed.fragment != null || parsed.queryParameterNames.any { it.equals("access_token", ignoreCase = true) }
        ) throw MailFailure(MailError.INVALID_RESPONSE)
        return parsed
    }

    private fun messageUrl(key: MailKey): HttpUrl {
        if (key.id.isBlank() || key.id == "." || key.id == "..") throw MailFailure(MailError.NOT_FOUND)
        return base.endpoint("me", "messages", key.id)
    }

    private suspend fun <T> request(account: MailAccount, url: HttpUrl, method: String = "GET", content: JsonObject? = null,
        send: Boolean = false, pageSize: Int? = null, parse: (Response) -> T,
    ): T = withContext(Dispatchers.IO) {
        val token = tokens.accessToken(account)
        if (token.isBlank() || token.any { it !in '!'..'~' }) throw MailFailure(MailError.AUTH)
        val prefer = listOfNotNull("IdType=\"ImmutableId\"", "outlook.body-content-type=\"text\"", pageSize?.let { "odata.maxpagesize=${it.coerceIn(1, 50)}" })
        val body = content?.toString()?.toRequestBody(JSON)?.let { delegate ->
            if (!send) delegate else object : RequestBody() {
                override fun contentType() = delegate.contentType()
                override fun contentLength() = delegate.contentLength()
                override fun writeTo(sink: okio.BufferedSink) = delegate.writeTo(sink)
                override fun isOneShot() = true
            }
        }
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").header("Prefer", prefer.joinToString(", "))
            .method(method, body).build()
        http.mailRequest(req, send, parse)
    }

    private class ExpiredDelta : RuntimeException()
    private fun JsonObject.id() = text("id")?.takeIf(String::isNotBlank) ?: throw MailFailure(MailError.INVALID_RESPONSE)
    private fun JsonObject.address() = objectAt("emailAddress")?.text("address")
    private fun JsonObject.message(folder: String): MailMessage {
        val body = objectAt("body")
        val content = body?.text("content").orEmpty().take(MAX_MAIL_BODY_CHARS)
        val replyAddresses = this["replyTo"] as? JsonArray
        return MailMessage(MailKey(folder, id()), text("subject").orEmpty().take(1000),
            objectAt("from")?.address() ?: objectAt("sender")?.address().orEmpty(),
            if (body?.text("contentType").equals("html", true)) plainMailHtml(content) else content,
            text("receivedDateTime")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0,
            text("isRead") == "true", text("internetMessageId"), (replyAddresses?.firstOrNull() as? JsonObject)?.address())
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val MESSAGE_FIELDS = "id,subject,from,sender,body,receivedDateTime,isRead,internetMessageId,replyTo"
    }
}
