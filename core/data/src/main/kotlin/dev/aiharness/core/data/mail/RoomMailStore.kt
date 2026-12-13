package dev.aiharness.core.data.mail

import androidx.room.withTransaction
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.engine.mail.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class RoomMailStore(private val db: AiHarnessDatabase, private val vault: SecretVault) : MailPasswordProvider {
    private val dao get() = db.mailDao()
    internal val syncLock = Mutex()
    private val refreshLock = Mutex()

    suspend fun addImapAccount(account: MailAccount, authorizationCode: String) {
        require(account.preset.servers != null && authorizationCode.isNotBlank()) { "IMAP 账户配置无效" }
        add(account, authorizationCode, null)
    }

    suspend fun addGraphAccount(account: MailAccount, config: GraphOAuthConfig, tokens: GraphTokens) {
        require(account.preset == MailPreset.OUTLOOK) { "Outlook 账户配置无效" }
        add(account, tokens.encode(), config)
    }

    private suspend fun add(account: MailAccount, secret: String, config: GraphOAuthConfig?) = withContext(Dispatchers.IO + NonCancellable) {
        require(account.id.isNotBlank() && account.alias.isNotBlank() && account.address.isNotBlank()) { "账户配置无效" }
        val ref = vault.newKeyRef()
        vault.put(ref, secret)
        try {
            dao.insertAccount(MailAccountRow(account.id, account.alias, account.address, account.preset.name, ref, config?.clientId, config?.redirectUri))
        } catch (e: Exception) {
            runCatching { vault.delete(ref) }
            throw e
        }
    }

    suspend fun removeAccount(id: String): Boolean = withContext(Dispatchers.IO) {
        syncLock.withLock {
            refreshLock.withLock {
                withContext(NonCancellable) {
                    db.withTransaction {
                        val row = dao.account(id) ?: return@withTransaction false
                        dao.deleteAccountIndex(id) // FTS has no foreign key cascade.
                        dao.deleteAccount(id) // Headers and cursors cascade.
                        // If the vault fails, roll back the DB changes so deletion can be retried.
                        vault.delete(row.keyRef)
                        true
                    }
                }
            }
        }
    }

    suspend fun localUnreadCount(): Int = dao.localUnreadCount()
    suspend fun localUnreadSubjects(limit: Int = 8): List<String> = dao.localUnreadSubjects(limit.coerceIn(1, 20))

    suspend fun accounts(): List<MailAccount> = dao.accounts().map { it.toAccount() }
    suspend fun syncedFolders(id: String): List<String> = dao.syncedFolders(id)
    suspend fun latestSyncStatus(id: String): MailSyncStatus? = dao.latestCursor(id)?.toStatus()
    suspend fun markLocalRead(id: String, key: MailKey): Boolean = dao.markLocalRead(id, key.folder, key.id) != 0
    suspend fun account(id: String): MailAccount? = dao.account(id)?.toAccount()
    override suspend fun password(account: MailAccount): String = withContext(Dispatchers.IO) {
        val row = dao.account(account.id)?.takeIf { it.toAccount() == account && account.preset.servers != null }
            ?: throw MailFailure(MailError.AUTH)
        secret(row.keyRef)
    }

    fun graphTokens(oauth: (GraphOAuthConfig) -> GraphOAuth, now: () -> Long = System::currentTimeMillis): MailTokenProvider =
        MailTokenProvider { account ->
            withContext(Dispatchers.IO) {
                refreshLock.withLock {
                    val row = dao.account(account.id)?.takeIf { it.toAccount() == account && account.preset == MailPreset.OUTLOOK }
                        ?: throw MailFailure(MailError.AUTH)
                    val tokens = decodeTokens(secret(row.keyRef))
                    if (tokens.expiresAt > now() + 60_000) return@withLock tokens.accessToken
                    val config = GraphOAuthConfig(row.oauthClientId ?: throw MailFailure(MailError.AUTH),
                        row.oauthRedirectUri ?: throw MailFailure(MailError.AUTH))
                    val refresh = tokens.refreshToken ?: throw MailFailure(MailError.AUTH)
                    // Keep refresh-token rotation and its vault write together, even if the caller cancels.
                    withContext(NonCancellable) {
                        val updated = oauth(config).refresh(refresh)
                        try { vault.put(row.keyRef, updated.encode()) }
                        catch (_: Exception) { throw MailFailure(MailError.AUTH) }
                        updated.accessToken
                    }
                }
            }
        }

    private suspend fun secret(ref: String): String = try {
        vault.get(ref)?.takeIf(String::isNotBlank) ?: throw MailFailure(MailError.AUTH)
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { throw MailFailure(MailError.AUTH) }

    suspend fun list(account: String, folder: String?, limit: Int, offset: Int): List<MailMessage> =
        dao.list(account, folder, limit.coerceIn(1, 50), offset.coerceAtLeast(0)).map { it.toMessage("") }

    suspend fun read(account: String, key: MailKey): MailMessage? = dao.indexed(account, key.folder, key.id)?.toMessage()

    suspend fun search(account: String, query: String, limit: Int): List<MailMessage> = search(account, query, limit, null)

    suspend fun search(account: String, query: String, limit: Int, folder: String?): List<MailMessage> {
        val q = query.trim().take(200).takeIf(String::isNotBlank) ?: return emptyList()
        val max = limit.coerceIn(1, 50)
        // Restrict FTS syntax to a quoted ASCII word; arbitrary queries still get literal title/body matching.
        val literal = dao.literalSearch(account, q, max, folder)
        val fts = if (literal.size < max && q.matches(Regex("[A-Za-z0-9]+"))) dao.ftsSearch(account, "\"$q*\"", q, max, folder) else emptyList()
        return (literal + fts).distinctBy { it.header.rowId }.take(max).map(IndexedMail::toMessage)
    }

    suspend fun syncStatus(account: String, folder: String): MailSyncStatus? = dao.cursor(account, folder)?.toStatus()

    internal suspend fun commitPage(account: String, folder: String, page: MailPage, now: Long) = db.withTransaction {
        if (page.reset) {
            dao.folderRows(account, folder).forEach { dao.deleteIndex(it) }
            dao.deleteFolder(account, folder)
        }
        page.removedIds.distinct().forEach { id ->
            dao.header(account, folder, id)?.rowId?.let { rowId -> dao.deleteIndex(rowId); dao.deleteHeader(rowId) }
        }
        page.messages.distinctBy { it.key.id }.forEach { msg ->
            require(msg.key.folder == folder && msg.key.id.isNotBlank()) { "同步邮件标识错误" }
            val previous = dao.header(account, folder, msg.key.id)
            val row = MailHeaderRow(previous?.rowId ?: 0, account, folder, msg.key.id, msg.subject, msg.from, msg.receivedAt,
                msg.isRead, msg.internetMessageId, msg.replyTo)
            val rowId = if (previous == null) dao.insertHeader(row) else {
                dao.updateHeader(row); dao.deleteIndex(row.rowId); row.rowId
            }
            dao.insertIndex(MailIndexRow(rowId, msg.subject, msg.from, msg.body.take(MAX_MAIL_BODY_CHARS)))
        }
        val cursor = page.cursor
        dao.saveCursor(MailCursorRow(account, folder, cursor.uidValidity, cursor.lastUid, cursor.graphLink, updatedAt = now))
    }

    internal suspend fun recordFailure(account: String, folder: String, error: MailError, now: Long) = db.withTransaction {
        val previous = dao.cursor(account, folder) ?: MailCursorRow(account, folder)
        dao.saveCursor(previous.copy(errorCode = error.name, failures = previous.failures + 1, updatedAt = now))
    }
}

private fun MailAccountRow.toAccount() = MailAccount(id, alias, address, MailPreset.valueOf(preset))
private fun MailHeaderRow.toMessage(body: String) = MailMessage(MailKey(folder, remoteId), subject, sender, body, receivedAt, isRead, internetMessageId, replyTo)
private fun IndexedMail.toMessage() = header.toMessage(body)
private fun MailCursorRow.toStatus() = MailSyncStatus(MailCursor(uidValidity, lastUid, graphLink), errorCode?.let(MailError::valueOf), failures, updatedAt)
private fun GraphTokens.encode() = buildJsonObject {
    put("access", accessToken); refreshToken?.let { put("refresh", it) }; put("expires", expiresAt)
}.toString()
private fun decodeTokens(raw: String): GraphTokens = try {
    val json = Json.parseToJsonElement(raw).jsonObject
    GraphTokens(json.getValue("access").jsonPrimitive.content, json["refresh"]?.jsonPrimitive?.contentOrNull, json.getValue("expires").jsonPrimitive.long)
} catch (_: Exception) { throw MailFailure(MailError.AUTH) }
