package dev.aiharness.device

import dev.aiharness.agent.PreparedToolCall
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.data.mail.MailSynchronizer
import dev.aiharness.core.data.mail.RoomMailStore
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundRecipient
import dev.aiharness.core.engine.fingerprint
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.engine.mail.*
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient

/** App composition root; account configuration and sync are callable but never model tools. */
@Singleton
class MailServices @Inject constructor(db: AiHarnessDatabase, vault: SecretVault, private val audit: ToolAuditStore) {
    val store = RoomMailStore(db, vault)
    val synchronizer = MailSynchronizer(store)
    private val http = OkHttpClient()
    fun oauth(config: GraphOAuthConfig) = GraphOAuth(http, config)
    private val imap = ImapMailProvider(AngusMailTransport(store))
    private val graph = GraphMailProvider(http, store.graphTokens(::oauth))
    fun provider(account: MailAccount): MailProvider = if (account.preset == MailPreset.OUTLOOK) graph else imap
    internal fun tools(fs: SafeFileSystem) = MailTools(fs, store::accounts, store::account, store::list, store::read,
        store::search, ::provider, audit::recordMail)
}

internal enum class MailAuditResult { APPROVED, DENIED, ACCEPTED, FAILED, UNCERTAIN }

internal class MailTools(
    private val fs: SafeFileSystem,
    private val accounts: suspend () -> List<MailAccount>,
    private val accountById: suspend (String) -> MailAccount?,
    private val list: suspend (String, String?, Int, Int) -> List<MailMessage>,
    private val read: suspend (String, MailKey) -> MailMessage?,
    private val search: suspend (String, String, Int) -> List<MailMessage>,
    private val provider: (MailAccount) -> MailProvider,
    private val audit: (String, List<String>, MailAuditResult) -> Unit,
) {
    val definitions = listOf(
        reader("mail_list", "列出本机已同步的邮件头，不联网；不填 account_id 时列出账户 ID 与别名。", LIST_SCHEMA) { a ->
            val id = a.string("account_id")
            if (id == null) {
                buildJsonArray { accounts().forEach { account -> add(buildJsonObject { put("account_id", account.id); put("alias", account.alias) }) } }
            } else {
                val account = requireAccount(id)
                buildJsonArray { list(account.id, a.string("folder"), a.limit(), (a["offset"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0)
                    .forEach { add(it.header()) } }
            }
        },
        reader("mail_read", "读取已同步邮件正文，不标记已读。可用 include_attachments 获取附件清单；用 attachment_id 和 destination 将单个附件保存到工作区的新文件，不覆盖。仅附件操作访问该邮箱。", READ_SCHEMA) { a ->
            val account = requireAccount(a.required("account_id"))
            val message = read(account.id, a.key()) ?: throw MailFailure(MailError.NOT_FOUND)
            val id = a.string("attachment_id")
            val destination = a.string("destination")
            require((id == null) == (destination == null)) { "保存附件需同时指定 attachment_id 和 destination" }
            val path = destination?.let { workspaceFile(it, write = true) }
            val attachments = if (path != null || (a["include_attachments"] as? JsonPrimitive)?.booleanOrNull == true) {
                OutboundPrivacy.check(mailRecipient(account, send = false), fingerprint(message.key.folder, message.key.id), setOf(LocalContentSource.MAIL))
                provider(account).attachments(account, message.key)
            } else null
            if (path != null && id != null) {
                val entry = attachments?.singleOrNull { it.id == id } ?: throw MailFailure(MailError.NOT_FOUND)
                if (entry.size != null && entry.size!! > MAX_ATTACHMENT_BYTES) throw MailFailure(MailError.LIMIT)
                OutboundPrivacy.check(mailRecipient(account, send = false), fingerprint(message.key.folder, message.key.id, entry.id), setOf(LocalContentSource.MAIL))
                val bytes = provider(account).attachmentBytes(account, message.key, entry.id)
                if (bytes.size > MAX_ATTACHMENT_BYTES) throw MailFailure(MailError.LIMIT)
                Files.write(path.toPath(), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            }
            buildJsonObject {
                message.header().forEach { (k, v) -> put(k, v) }
                put("body", message.body.take(12_000))
                if (message.body.length > 12_000) put("truncated", true)
                attachments?.let { entries -> put("attachments", buildJsonArray { entries.take(50).forEach { item -> add(buildJsonObject {
                    put("attachment_id", item.id); put("name", item.name.take(500)); put("content_type", item.contentType)
                    item.size?.let { put("size", it) }
                }) } }) }
                if (destination != null) put("saved_to", destination)
            }
        },
        reader("mail_search", "在指定账户的本地邮件索引中搜索主题、发件人和正文；返回邮件头与匹配摘要，不联网。", SEARCH_SCHEMA) { a ->
            val account = requireAccount(a.required("account_id"))
            val query = a.required("query").also { require(it.length <= 200) { "查询过长" } }
            buildJsonArray { search(account.id, query, a.limit()).forEach { mail -> add(buildJsonObject {
                mail.header().forEach { (k, v) -> put(k, v) }
                val index = mail.body.indexOf(query.trim(), ignoreCase = true)
                put("snippet", mail.body.drop((index - 60).coerceAtLeast(0)).take(240))
            }) } }
        },
        sender("mail_send", "按账户和收件人起草邮件；展示预览，经 L2 两轮确认及生物识别后才发送。附件仅可选取工作区文件。不要提供密码或令牌。", SEND_SCHEMA, false),
        sender("mail_reply", "起草对已同步邮件的回复并引用原文；展示预览，经 L2 两轮确认及生物识别后才发送。附件仅可选取工作区文件。", REPLY_SCHEMA, true),
    )

    private fun reader(name: String, description: String, schema: String, action: suspend (JsonObject) -> JsonElement) = ToolDefinition(
        ToolSchema(name, description, schema), isReadOnly = true, approvalLevel = { 0 },
        executor = ToolExecutor { raw -> withContext(Dispatchers.IO) {
            val sources = LocalContentSource.forTool(name, raw)
            try { ToolResult(action(ToolArguments.parseObject(raw)).toString(), localSources = sources) }
            catch (e: CancellationException) { throw e }
            catch (e: OutboundPrivacyDenied) { throw e }
            catch (e: Exception) { ToolResult(publicError(e), isError = true, localSources = sources) }
        } },
    )

    private fun sender(name: String, description: String, schema: String, reply: Boolean) = ToolDefinition(
        ToolSchema(name, description, schema), isReadOnly = false, approvalLevel = { 2 },
        requiresConfirmation = true, requiresBiometric = true,
        executor = ToolExecutor { ToolResult("邮件未发送：缺少经审批的发送快照。", isError = true) },
        prepareApproval = { raw -> withContext(Dispatchers.IO) {
            try { prepare(ToolArguments.parseObject(raw), reply) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { throw IllegalArgumentException(publicError(e)) }
        } },
    )

    private suspend fun prepare(a: JsonObject, reply: Boolean): PreparedToolCall {
        val account = requireAccount(a.required("account_id"))
        val original = if (reply) read(account.id, a.key()) ?: throw MailFailure(MailError.NOT_FOUND) else null
        val destinations = if (original != null) listOf(original.replyTo?.ifBlank { original.from } ?: original.from) else a.strings("to")
        require(destinations.size in 1..20 && destinations.all(::validAddress)) { "收件人无效" }
        val subject = if (original != null) original.subject.let { if (it.startsWith("Re:", true)) it else "Re: $it" } else a.required("subject")
        require(subject.length <= 1000 && subject.none { it.isISOControl() }) { "主题无效" }
        val bodyInput = a.required("body")
        require(bodyInput.length <= 32_000) { "正文过长" }
        val quote = original?.body?.take(12_000)?.lineSequence()?.joinToString("\n") { "> $it" }
        val body = if (quote != null) "$bodyInput\n\n--- 原文 ---\n$quote" else bodyInput
        val paths = a.strings("attachment_paths")
        require(paths.size <= 5) { "最多五个附件" }
        val limit = if (account.preset == MailPreset.OUTLOOK) 2 * 1024 * 1024 else MAX_ATTACHMENT_BYTES
        var remaining = limit
        val attachments = paths.map { path ->
            val file = workspaceFile(path)
            require(file.isFile && file.name.length <= 255 && file.name.none { it.isISOControl() }) { "附件不可用" }
            val bytes = file.inputStream().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > remaining) throw MailFailure(MailError.LIMIT)
                    remaining -= n
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
            OutgoingAttachment(file.name, "application/octet-stream", bytes)
        }
        val draft = OutgoingMail(destinations, subject, body, attachments, original?.internetMessageId)
        val domains = destinations.map { it.substringAfterLast('@').lowercase() }.distinct().sorted()
        val summary = "发件账户：${display(account.alias)}\n收件人：${destinations.joinToString(", ")}\n主题：${display(subject)}\n正文摘要：${display(bodyInput.take(700))}" +
            (if (bodyInput.length > 700) "…（已截断）" else "") +
            (if (original != null) "\n引用原文：${display(original.body.take(300))}${if (original.body.length > 300) "…" else ""}" else "") +
            "\n附件：${attachments.joinToString(", ") { display(it.name) }.ifEmpty { "无" }}"
        val used = AtomicBoolean(false)
        fun record(status: MailAuditResult) = audit(account.alias, domains, status)
        return PreparedToolCall(summary, execute = {
            withContext(Dispatchers.IO) {
                if (!used.compareAndSet(false, true)) return@withContext ToolResult("发送确认已使用；不重复发送。", isError = true)
                val requestKey = fingerprint(draft.subject, draft.body, *attachments.map {
                    it.name + ":" + java.security.MessageDigest.getInstance("SHA-256").digest(it.bytes).contentToString()
                }.toTypedArray())
                OutboundPrivacy.check(mailRecipient(account, send = true, destinations = destinations), requestKey,
                    if (attachments.isEmpty()) emptySet() else setOf(LocalContentSource.DOCUMENT, LocalContentSource.FILE_PATH))
                try { record(MailAuditResult.APPROVED) } catch (_: Exception) {
                    return@withContext ToolResult("无法记录发送审计；未发送。", isError = true)
                }
                try {
                    provider(account).send(account, draft)
                } catch (e: CancellationException) {
                    runCatching { record(MailAuditResult.UNCERTAIN) }
                    throw e
                } catch (e: Exception) {
                    val status = if ((e as? MailFailure)?.error == MailError.SEND_UNCERTAIN || e !is MailFailure)
                        MailAuditResult.UNCERTAIN else MailAuditResult.FAILED
                    runCatching { record(status) }
                    return@withContext ToolResult(if (status == MailAuditResult.UNCERTAIN) "提交结果不明确，请先检查发件箱，不要自动重发。" else publicError(e), isError = true)
                }
                val written = runCatching { record(MailAuditResult.ACCEPTED) }.isSuccess
                ToolResult(if (written) "邮件服务器已接受提交。" else "邮件服务器已接受提交，但结果审计写入失败；不要重发。", awaitUser = true)
            }
        }, declined = {
            if (used.compareAndSet(false, true)) withContext(Dispatchers.IO) { runCatching { record(MailAuditResult.DENIED) } }
        })
    }

    private fun mailRecipient(account: MailAccount, send: Boolean, destinations: List<String> = emptyList()): OutboundRecipient {
        val server = account.preset.servers?.let { if (send) "${it.smtpHost}:${it.smtpPort}" else "${it.imapHost}:${it.imapPort}" }
            ?: "graph.microsoft.com"
        val domains = destinations.map { it.substringAfterLast('@').lowercase() }.distinct().sorted()
        return OutboundRecipient.named((listOf(server) + domains).joinToString(" · "),
            if (send) "mail-send" else "mail-read", server, account.id, account.address, *destinations.sorted().toTypedArray())
    }

    private fun workspaceFile(path: String, write: Boolean = false) = (if (write) fs.mutable(path) else fs.resolve(path)).also {
        require(it != fs.workspace.canonicalFile && SafeFileSystem.contains(fs.workspace.canonicalFile, it)) { "附件路径必须在工作区内" }
        if (write) require(!it.exists() && it.parentFile?.isDirectory == true) { "目标已存在或父目录不存在" }
    }

    private suspend fun requireAccount(id: String) = accountById(id) ?: throw MailFailure(MailError.AUTH)
    private fun JsonObject.string(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.required(name: String) = string(name)?.takeIf(String::isNotBlank) ?: throw IllegalArgumentException("缺少参数")
    private fun JsonObject.key() = MailKey(required("folder"), required("message_id"))
    private fun JsonObject.limit() = ((this["limit"] as? JsonPrimitive)?.intOrNull ?: 20).coerceIn(1, 50)
    private fun JsonObject.strings(name: String): List<String> = when (val value = this[name]) {
        null -> emptyList()
        is JsonArray -> value.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString && p.content.isNotBlank() }?.content ?: throw IllegalArgumentException("列表参数无效") }
        else -> throw IllegalArgumentException("列表参数无效")
    }
    private fun MailMessage.header() = buildJsonObject {
        put("folder", key.folder); put("message_id", key.id); put("subject", subject.take(1000)); put("from", from.take(500))
        put("received_at", receivedAt); put("is_read", isRead)
    }
    private fun display(text: String) = text.map { if (it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()) ' ' else it }.joinToString("")
    private fun validAddress(value: String): Boolean = value.length <= 254 && ADDRESS.matches(value)
    private fun publicError(e: Exception) = when ((e as? MailFailure)?.error) {
        MailError.AUTH -> "账户未配置、未授权或授权失效；可使用系统邮件草稿交接。"
        MailError.NETWORK, MailError.UNAVAILABLE -> "邮件服务暂时不可用。"
        MailError.NOT_FOUND -> "未找到已同步邮件或附件。"
        MailError.LIMIT -> "操作超过邮件大小或数量限制。"
        MailError.SEND_UNCERTAIN -> "提交结果不明确，请检查发件箱。"
        else -> "邮件操作失败；请检查参数和工作区。"
    }

    companion object {
        val READERS = setOf("mail_list", "mail_read", "mail_search")
        val SENDERS = setOf("mail_send", "mail_reply")
        private val ADDRESS = Regex("[A-Za-z0-9.!#%&'*+/=?^_`{|}~$-]+@[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)+")
        private const val LIST_SCHEMA = """{"type":"object","properties":{"account_id":{"type":"string"},"folder":{"type":"string"},"limit":{"type":"integer"},"offset":{"type":"integer"}},"additionalProperties":false}"""
        private const val READ_SCHEMA = """{"type":"object","properties":{"account_id":{"type":"string"},"folder":{"type":"string"},"message_id":{"type":"string"},"include_attachments":{"type":"boolean"},"attachment_id":{"type":"string"},"destination":{"type":"string"}},"required":["account_id","folder","message_id"],"additionalProperties":false}"""
        private const val SEARCH_SCHEMA = """{"type":"object","properties":{"account_id":{"type":"string"},"query":{"type":"string"},"limit":{"type":"integer"}},"required":["account_id","query"],"additionalProperties":false}"""
        private const val SEND_SCHEMA = """{"type":"object","properties":{"account_id":{"type":"string"},"to":{"type":"array","items":{"type":"string"}},"subject":{"type":"string"},"body":{"type":"string"},"attachment_paths":{"type":"array","items":{"type":"string"}}},"required":["account_id","to","subject","body"],"additionalProperties":false}"""
        private const val REPLY_SCHEMA = """{"type":"object","properties":{"account_id":{"type":"string"},"folder":{"type":"string"},"message_id":{"type":"string"},"body":{"type":"string"},"attachment_paths":{"type":"array","items":{"type":"string"}}},"required":["account_id","folder","message_id","body"],"additionalProperties":false}"""
    }
}
