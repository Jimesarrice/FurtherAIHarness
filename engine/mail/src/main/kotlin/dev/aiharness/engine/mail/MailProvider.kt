package dev.aiharness.engine.mail

import java.io.InputStream

const val MAX_MAIL_BODY_CHARS = 256 * 1024
const val MAX_ATTACHMENT_BYTES = 16 * 1024 * 1024

/** Configuration only. Credentials are supplied through separate providers. */
data class MailAccount(val id: String, val alias: String, val address: String, val preset: MailPreset)

enum class SmtpTls { SSL, STARTTLS }
data class MailServers(val imapHost: String, val imapPort: Int, val smtpHost: String, val smtpPort: Int, val smtpTls: SmtpTls)
enum class MailPreset(val servers: MailServers?) {
    QQ(MailServers("imap.qq.com", 993, "smtp.qq.com", 465, SmtpTls.SSL)),
    NETEASE_163(MailServers("imap.163.com", 993, "smtp.163.com", 465, SmtpTls.SSL)),
    OUTLOOK(null),
}

data class MailKey(val folder: String, val id: String)
data class MailAttachment(val id: String, val name: String, val contentType: String, val size: Long?)
data class MailMessage(
    val key: MailKey,
    val subject: String,
    val from: String,
    val body: String,
    val receivedAt: Long = 0,
    val isRead: Boolean = false,
    val internetMessageId: String? = null,
    val replyTo: String? = null,
)

/** IMAP uses UIDVALIDITY + last UID. Graph uses a same-origin delta continuation, never an access token. */
data class MailCursor(val uidValidity: Long? = null, val lastUid: Long = 0, val graphLink: String? = null)
data class MailPage(
    val messages: List<MailMessage>, val cursor: MailCursor, val hasMore: Boolean = false,
    val reset: Boolean = false, val removedIds: List<String> = emptyList(),
)
data class OutgoingAttachment(val name: String, val contentType: String, val bytes: ByteArray)
data class OutgoingMail(
    val to: List<String>, val subject: String, val body: String,
    val attachments: List<OutgoingAttachment> = emptyList(), val inReplyTo: String? = null,
)

enum class MailError { AUTH, NETWORK, UNAVAILABLE, INVALID_RESPONSE, NOT_FOUND, LIMIT, SEND_UNCERTAIN }
/** Only stable codes cross the boundary. Protocol exceptions may contain server responses or secrets. */
class MailFailure(val error: MailError, val retryable: Boolean = false) : Exception(error.name)

fun interface MailTokenProvider { suspend fun accessToken(account: MailAccount): String }
fun interface MailPasswordProvider { suspend fun password(account: MailAccount): String }

interface MailProvider {
    suspend fun folders(account: MailAccount): List<String>
    suspend fun fetch(account: MailAccount, folder: String, cursor: MailCursor, limit: Int): MailPage
    suspend fun read(account: MailAccount, key: MailKey): MailMessage
    suspend fun attachments(account: MailAccount, key: MailKey): List<MailAttachment>
    suspend fun attachmentBytes(account: MailAccount, key: MailKey, attachmentId: String): ByteArray
    suspend fun markRead(account: MailAccount, key: MailKey)
    suspend fun send(account: MailAccount, mail: OutgoingMail)
}

/** IMAP/SMTP seam. Tests supply an in-memory transport; it never receives a real account. */
interface MailTransport : MailProvider
class ImapMailProvider(private val transport: MailTransport) : MailProvider by transport

internal fun InputStream.readMailBytes(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val read = read(buffer)
        if (read < 0) return out.toByteArray()
        if (out.size() + read > limit) throw MailFailure(MailError.LIMIT)
        out.write(buffer, 0, read)
    }
}

/** Text fallback for HTML-only messages. Never loads remote resources. */
internal fun plainMailHtml(html: String): String = html
    .replace(Regex("(?is)<(script|style|head)\\b[^>]*>.*?</\\1\\s*>"), "")
    .replace(Regex("(?i)<(?:br\\b[^>]*|/p|/div|/li)\\s*/?>"), "\n")
    .replace(Regex("<[^>]*>"), "")
    .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
    .replace("&quot;", "\"").replace("&amp;", "&").trim().take(MAX_MAIL_BODY_CHARS)
