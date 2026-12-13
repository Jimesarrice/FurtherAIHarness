package dev.aiharness.engine.mail

import jakarta.activation.DataHandler
import jakarta.mail.*
import jakarta.mail.internet.ContentType
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.util.ByteArrayDataSource
import java.io.IOException
import java.util.Properties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.IMAPStore
import org.eclipse.angus.mail.smtp.SMTPTransport

class AngusMailTransport(
    private val passwords: MailPasswordProvider,
    private val serversFor: (MailAccount) -> MailServers? = { it.preset.servers },
) : MailTransport {
    override suspend fun folders(account: MailAccount): List<String> = imap(account) { store ->
        store.defaultFolder.list("*").filter { it.type and Folder.HOLDS_MESSAGES != 0 }.map { it.fullName }
    }

    override suspend fun fetch(account: MailAccount, folder: String, cursor: MailCursor, limit: Int): MailPage =
        inFolder(account, folder) { box ->
            val validity = box.uidValidity
            val reset = cursor.uidValidity != null && cursor.uidValidity != validity
            val after = if (reset) 0 else cursor.lastUid
            val pageLimit = limit.coerceIn(1, 50)
            val last = (box.uidNext - 1).takeIf { box.uidNext > 0 } ?: UIDFolder.LASTUID
            val profile = FetchProfile().apply { add(UIDFolder.FetchProfileItem.UID) }
            val candidates = if (last != UIDFolder.LASTUID && last <= after) emptyList() else {
                val items = box.getMessagesByUID(after + 1, last)
                box.fetch(items, profile)
                items.map { box.getUID(it) to it }.filter { it.first > after }.sortedBy { it.first }
            }
            val selected = candidates.take(pageLimit)
            val messages = selected.map { (uid, msg) -> msg.toMail(folder, validity, uid) }
            MailPage(messages, MailCursor(validity, selected.lastOrNull()?.first ?: after), candidates.size > pageLimit, reset)
        }

    override suspend fun read(account: MailAccount, key: MailKey): MailMessage = byKey(account, key) { box, msg, uid ->
        msg.toMail(key.folder, box.uidValidity, uid)
    }

    override suspend fun attachments(account: MailAccount, key: MailKey): List<MailAttachment> = byKey(account, key) { _, msg, _ ->
        attachmentParts(msg).map { (id, part) ->
            MailAttachment(id, part.fileName?.take(500) ?: "attachment-$id", ContentType(part.contentType).baseType,
                part.size.toLong().takeIf { it >= 0 })
        }
    }

    override suspend fun attachmentBytes(account: MailAccount, key: MailKey, attachmentId: String): ByteArray = byKey(account, key) { _, msg, _ ->
        val part = attachmentParts(msg).firstOrNull { it.first == attachmentId }?.second ?: throw MailFailure(MailError.NOT_FOUND)
        part.inputStream.use { it.readMailBytes(MAX_ATTACHMENT_BYTES) }
    }

    override suspend fun markRead(account: MailAccount, key: MailKey) {
        byKey(account, key, write = true) { _, msg, _ -> msg.setFlag(Flags.Flag.SEEN, true) }
    }

    override suspend fun send(account: MailAccount, mail: OutgoingMail) = withContext(Dispatchers.IO) {
        val servers = serversFor(account) ?: throw MailFailure(MailError.UNAVAILABLE)
        val secret = passwords.password(account)
        val session = session("smtp") {
            setProperty("mail.smtp.ssl.enable", (servers.smtpTls == SmtpTls.SSL).toString())
            setProperty("mail.smtp.starttls.enable", (servers.smtpTls == SmtpTls.STARTTLS).toString())
            setProperty("mail.smtp.starttls.required", (servers.smtpTls == SmtpTls.STARTTLS).toString())
            setProperty("mail.smtp.auth", "true")
            setProperty("mail.smtp.auth.mechanisms", "LOGIN PLAIN")
        }
        var submitting = false
        try {
            val message = MimeMessage(session).apply {
                setFrom(InternetAddress(account.address, true))
                setRecipients(Message.RecipientType.TO, mail.to.map { InternetAddress(it, true) }.toTypedArray())
                setSubject(mail.subject, "UTF-8")
                sentDate = java.util.Date()
                mail.inReplyTo?.takeIf { it.matches(Regex("<[^<>\\s]{1,512}>")) }?.let {
                    setHeader("In-Reply-To", it); setHeader("References", it)
                }
                if (mail.attachments.isEmpty()) setText(mail.body, "UTF-8") else {
                    val parts = MimeMultipart()
                    parts.addBodyPart(MimeBodyPart().apply { setText(mail.body, "UTF-8") })
                    mail.attachments.forEach { file -> parts.addBodyPart(MimeBodyPart().apply {
                        dataHandler = DataHandler(ByteArrayDataSource(file.bytes, file.contentType))
                        fileName = file.name
                        disposition = Part.ATTACHMENT
                    }) }
                    setContent(parts)
                }
                saveChanges()
            }
            SMTPTransport(session, URLName("smtp", servers.smtpHost, servers.smtpPort, null, null, null)).use { smtp ->
                smtp.connect(servers.smtpHost, servers.smtpPort, account.address, secret)
                submitting = true
                smtp.sendMessage(message, message.allRecipients)
            }
        } catch (_: AuthenticationFailedException) {
            throw MailFailure(MailError.AUTH)
        } catch (_: MessagingException) {
            throw MailFailure(if (submitting) MailError.SEND_UNCERTAIN else MailError.NETWORK)
        }
    }

    private suspend fun <T> imap(account: MailAccount, operation: (IMAPStore) -> T): T = withContext(Dispatchers.IO) {
        val servers = serversFor(account) ?: throw MailFailure(MailError.UNAVAILABLE)
        val secret = passwords.password(account)
        val session = session("imap") {
            setProperty("mail.imap.ssl.enable", "true")
            setProperty("mail.imap.peek", "true")
            setProperty("mail.imap.auth.mechanisms", "LOGIN")
        }
        try {
            IMAPStore(session, URLName("imap", servers.imapHost, servers.imapPort, null, null, null)).use {
                it.connect(servers.imapHost, servers.imapPort, account.address, secret)
                operation(it)
            }
        } catch (_: AuthenticationFailedException) {
            throw MailFailure(MailError.AUTH)
        } catch (_: FolderNotFoundException) {
            throw MailFailure(MailError.NOT_FOUND)
        } catch (_: MessageRemovedException) {
            throw MailFailure(MailError.NETWORK, retryable = true)
        } catch (_: jakarta.mail.internet.ParseException) {
            throw MailFailure(MailError.INVALID_RESPONSE)
        } catch (_: MessagingException) {
            throw MailFailure(MailError.NETWORK, retryable = true)
        } catch (_: IOException) {
            throw MailFailure(MailError.NETWORK, retryable = true)
        }
    }

    private suspend fun <T> inFolder(account: MailAccount, folder: String, write: Boolean = false, block: (IMAPFolder) -> T): T =
        imap(account) { store ->
            val box = store.getFolder(folder) as IMAPFolder
            box.open(if (write) Folder.READ_WRITE else Folder.READ_ONLY)
            try { block(box) } finally { if (box.isOpen) box.close(false) }
        }

    private suspend fun <T> byKey(account: MailAccount, key: MailKey, write: Boolean = false, block: (IMAPFolder, Message, Long) -> T): T =
        inFolder(account, key.folder, write) { box ->
            val validity = key.id.substringBefore(':').toLongOrNull()
            val uid = key.id.substringAfter(':', "").toLongOrNull()?.takeIf { it > 0 }
            if (validity != box.uidValidity || uid == null) throw MailFailure(MailError.NOT_FOUND)
            val msg = box.getMessageByUID(uid) ?: throw MailFailure(MailError.NOT_FOUND)
            block(box, msg, uid)
        }

    private fun Message.toMail(folder: String, validity: Long, uid: Long): MailMessage {
        fun address(entries: Array<out Address>?) = (entries?.firstOrNull() as? InternetAddress)?.address
        val part = bodyPart(this, "text/plain") ?: bodyPart(this, "text/html")
        val body = part?.let {
            val charsetName = ContentType(it.contentType).getParameter("charset") ?: "US-ASCII"
            val charset = runCatching { charset(jakarta.mail.internet.MimeUtility.javaCharset(charsetName)) }.getOrDefault(Charsets.UTF_8)
            val chars = CharArray(MAX_MAIL_BODY_CHARS)
            val count = it.inputStream.bufferedReader(charset).use { reader ->
                var size = 0
                while (size < chars.size) {
                    val n = reader.read(chars, size, chars.size - size)
                    if (n < 0) break
                    size += n
                }
                size
            }
            String(chars, 0, count).let { text -> if (it.isMimeType("text/html")) plainMailHtml(text) else text }
        }.orEmpty()
        return MailMessage(MailKey(folder, "$validity:$uid"), subject.orEmpty().take(1000), address(from).orEmpty(), body,
            (receivedDate ?: sentDate)?.time ?: 0, isSet(Flags.Flag.SEEN), getHeader("Message-ID")?.firstOrNull(), address(replyTo))
    }

    private fun bodyPart(part: Part, mime: String, depth: Int = 0): Part? {
        if (depth > 16 || attachment(part)) return null
        if (part.isMimeType(mime)) return part
        if (!part.isMimeType("multipart/*")) return null
        val parts = part.content as? Multipart ?: return null
        for (i in 0 until parts.count) bodyPart(parts.getBodyPart(i), mime, depth + 1)?.let { return it }
        return null
    }

    private fun attachmentParts(message: Message): List<Pair<String, Part>> = buildList {
        fun visit(part: Part, id: String, depth: Int) {
            if (depth > 16 || size >= 200) return
            if (attachment(part)) add(id to part)
            else if (part.isMimeType("multipart/*")) (part.content as? Multipart)?.let { items ->
                for (i in 0 until items.count) visit(items.getBodyPart(i), "$id.${i + 1}", depth + 1)
            }
        }
        visit(message, "1", 0)
    }

    private fun attachment(part: Part) = Part.ATTACHMENT.equals(part.disposition, true) || !part.fileName.isNullOrBlank()
    private fun session(protocol: String, configure: Properties.() -> Unit): Session = Session.getInstance(Properties().apply {
        setProperty("mail.debug", "false")
        setProperty("mail.debug.auth", "false")
        setProperty("mail.$protocol.ssl.checkserveridentity", "true")
        setProperty("mail.$protocol.connectiontimeout", "15000")
        setProperty("mail.$protocol.timeout", "30000")
        setProperty("mail.$protocol.writetimeout", "30000")
        configure()
    })
}
