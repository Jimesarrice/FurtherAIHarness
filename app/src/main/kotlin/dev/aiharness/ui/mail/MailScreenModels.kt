package dev.aiharness.ui.mail

import dev.aiharness.core.data.mail.MailSyncResult
import dev.aiharness.core.data.mail.MailSyncStatus
import dev.aiharness.engine.mail.*
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface MailFormResult {
    data object Success : MailFormResult
    data object Invalid : MailFormResult
    data class Failed(val error: MailError) : MailFormResult
}

internal fun Exception.mailError() = (this as? MailFailure)?.error ?: MailError.UNAVAILABLE

private val mailAddress = Regex("[A-Za-z0-9.!#%&'*+/=?^_`{|}~$-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")
private fun validAccount(account: MailAccount) = account.alias.isNotBlank() && account.alias.length <= 120 &&
    account.alias.none(Char::isISOControl) && account.address.length <= 254 && mailAddress.matches(account.address)

internal class MailAccountFormModel(
    private val testConnection: suspend (MailAccount, String) -> Unit,
    private val saveAccount: suspend (MailAccount, String) -> Unit,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    var alias = ""
    var address = ""
    var preset = MailPreset.QQ

    suspend fun submit(test: Boolean, takeCode: () -> String): MailFormResult {
        val code = takeCode().trim()
        val account = MailAccount(newId(), alias.trim(), address.trim(), preset)
        if (!validAccount(account) || preset.servers == null || code.isBlank() || code.length > 512 || code.any(Char::isISOControl)) {
            return MailFormResult.Invalid
        }
        return mailFormAction { if (test) testConnection(account, code) else saveAccount(account, code) }
    }
}

/** No codes or tokens are stored in state. Call these methods on the UI dispatcher. */
internal class OutlookAuthorizationModel(
    private val buildUrl: (GraphOAuthConfig, PkceRequest) -> String,
    private val exchange: suspend (GraphOAuthConfig, String, PkceRequest, String) -> GraphTokens,
    private val save: suspend (MailAccount, GraphOAuthConfig, GraphTokens) -> Unit,
    private val newRequest: () -> PkceRequest = { GraphOAuth.newRequest() },
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Pending(val account: MailAccount, val config: GraphOAuthConfig, val proof: PkceRequest, val expires: Long)
    private var pending: Pending? = null
    private var exchanging = false
    private var cancelled = false

    fun begin(account: MailAccount, config: GraphOAuthConfig): String? {
        if (exchanging || !validAccount(account) || account.preset != MailPreset.OUTLOOK) return null
        pending = null
        cancelled = false
        val request = newRequest()
        val url = buildUrl(config, request)
        pending = Pending(account, config, request, now() + 10 * 60_000)
        return url
    }

    fun cancel() { pending = null; cancelled = true }

    suspend fun complete(code: String?, returnedState: String?): MailFormResult {
        val active = pending ?: return MailFormResult.Invalid
        if (now() >= active.expires) {
            cancel()
            return MailFormResult.Invalid
        }
        if (returnedState.isNullOrBlank() || returnedState.length > 128 || !MessageDigest.isEqual(
                active.proof.state.toByteArray(), returnedState.toByteArray(),
            )) return MailFormResult.Invalid
        pending = null
        if (code.isNullOrBlank() || code.length > 8192 || code.any(Char::isISOControl)) return MailFormResult.Invalid
        exchanging = true
        return try {
            val tokens = exchange(active.config, code, active.proof, returnedState)
            if (cancelled) return MailFormResult.Invalid
            currentCoroutineContext().ensureActive()
            save(active.account, active.config, tokens)
            MailFormResult.Success
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { MailFormResult.Failed(e.mailError()) }
        finally { exchanging = false }
    }
}

private suspend fun mailFormAction(action: suspend () -> Unit): MailFormResult = try {
    action()
    MailFormResult.Success
} catch (e: CancellationException) { throw e }
catch (e: Exception) { MailFormResult.Failed(e.mailError()) }

internal data class MailAccountStatus(val account: MailAccount, val status: MailSyncStatus?)

internal class MailAccountsModel(
    private val loadAccounts: suspend () -> List<MailAccountStatus>,
    private val remove: suspend (String) -> Boolean,
    private val sync: suspend (MailAccount, String) -> MailSyncResult,
) {
    suspend fun load() = loadAccounts()
    suspend fun removeConfirmed(accountId: String) = mailFormAction {
        if (!remove(accountId)) throw MailFailure(MailError.NOT_FOUND)
    }
    suspend fun syncInbox(account: MailAccount) = sync(account, account.inboxFolder)
}

internal val MailAccount.inboxFolder get() = if (preset == MailPreset.OUTLOOK) "inbox" else "INBOX"

internal const val MAIL_LIST_PAGE_SIZE = 40

internal interface MailInboxData {
    suspend fun accounts(): List<MailAccount>
    suspend fun localFolders(accountId: String): List<String>
    suspend fun list(accountId: String, folder: String?, offset: Int): List<MailMessage>
    suspend fun search(accountId: String, query: String, folder: String?): List<MailMessage>
    suspend fun remoteFolders(account: MailAccount): List<String> = emptyList()
    suspend fun sync(account: MailAccount, folder: String): MailSyncResult = error("No sync backend")
}

internal data class MailInboxState(
    val accounts: List<MailAccount> = emptyList(),
    val account: MailAccount? = null,
    val folders: List<String> = emptyList(),
    val folder: String? = null,
    val query: String = "",
    val messages: List<MailMessage> = emptyList(),
    val busy: Boolean = false,
    val hasMore: Boolean = false,
    val syncResult: MailSyncResult? = null,
    val error: MailError? = null,
)

internal class MailInboxModel(private val data: MailInboxData) {
    private val lock = Mutex()
    private val mutableState = MutableStateFlow(MailInboxState())
    val state = mutableState.asStateFlow()

    suspend fun load() = update {
        val accounts = data.accounts()
        val selected = accounts.firstOrNull { it.id == account?.id } ?: accounts.firstOrNull()
        val sameAccount = selected != null && selected.id == account?.id
        copy(accounts = accounts, account = selected, folder = folder.takeIf { sameAccount },
            folders = if (sameAccount) folders else emptyList(), syncResult = syncResult.takeIf { sameAccount })
            .loadFolders().loadMessages()
    }
    suspend fun selectAccount(id: String) = update {
        val selected = accounts.firstOrNull { it.id == id } ?: return@update this
        copy(account = selected, folder = null, folders = emptyList(), query = "", syncResult = null).loadFolders().loadMessages()
    }
    suspend fun selectFolder(folder: String?) = update {
        if (folder != null && folder !in folders) this
        else copy(folder = folder, syncResult = null).loadMessages()
    }
    suspend fun search(query: String) = update { copy(query = query.trim().take(200)).loadMessages() }
    suspend fun nextPage() = update { if (hasMore) loadMessages(append = true) else this }
    suspend fun discoverFolders() = update {
        account?.let { copy(folders = (folders + data.remoteFolders(it)).distinct()) } ?: this
    }
    suspend fun sync() = update {
        val target = account ?: return@update this
        val result = data.sync(target, folder ?: target.inboxFolder)
        copy(syncResult = result).loadFolders().loadMessages()
    }

    private suspend fun update(block: suspend MailInboxState.() -> MailInboxState) = lock.withLock {
        val previous = mutableState.value
        mutableState.value = previous.copy(busy = true, error = null)
        try {
            mutableState.value = previous.copy(error = null).block().copy(busy = false)
        } catch (e: CancellationException) {
            mutableState.value = previous.copy(busy = false)
            throw e
        } catch (e: Exception) {
            mutableState.value = previous.copy(error = e.mailError(), busy = false)
        }
    }

    private suspend fun MailInboxState.loadFolders(): MailInboxState = account?.let {
        copy(folders = (listOf(it.inboxFolder) + data.localFolders(it.id) + folders).distinct())
    } ?: copy(folders = emptyList())

    private suspend fun MailInboxState.loadMessages(append: Boolean = false): MailInboxState {
        val selected = account ?: return copy(messages = emptyList(), hasMore = false)
        val loaded = if (query.isBlank()) data.list(selected.id, folder, if (append) messages.size else 0)
        else data.search(selected.id, query, folder)
        val headers = loaded.map { it.copy(body = "") }
        return copy(messages = if (append) messages + headers else headers,
            hasMore = query.isEmpty() && headers.size == MAIL_LIST_PAGE_SIZE)
    }
}

internal data class MailPlainMessage(val subject: String, val sender: String, val receivedAt: Long, val plainBody: String, val isRead: Boolean)
internal data class MailReaderState(
    val message: MailPlainMessage? = null,
    val attachments: List<MailAttachment>? = null,
    val saved: Boolean = false,
    val busy: Boolean = false,
    val error: MailError? = null,
)

internal class MailReaderModel(
    private val read: suspend (String, MailKey) -> MailMessage?,
    private val markRead: suspend (String, MailKey) -> Boolean,
    private val listAttachments: suspend (String, MailKey) -> List<MailAttachment> = { _, _ -> emptyList() },
    private val saveAttachment: suspend (String, MailKey, String, String) -> Unit = { _, _, _, _ -> error("No attachment backend") },
) {
    private var target: Pair<String, MailKey>? = null
    private val lock = Mutex()
    private val mutableState = MutableStateFlow(MailReaderState())
    val state = mutableState.asStateFlow()

    suspend fun open(accountId: String, key: MailKey) = update(reset = true) {
        target = null
        val mail = read(accountId, key) ?: throw MailFailure(MailError.NOT_FOUND)
        target = accountId to key
        copy(message = MailPlainMessage(mail.subject, mail.from, mail.receivedAt, mail.body, mail.isRead))
    }
    suspend fun markRead() = update {
        val (account, key) = target ?: return@update this
        if (message?.isRead != false) return@update this
        if (!markRead(account, key)) throw MailFailure(MailError.NOT_FOUND)
        copy(message = message.copy(isRead = true))
    }
    suspend fun attachments() = update {
        val (account, key) = target ?: return@update this
        copy(attachments = listAttachments(account, key).take(50))
    }
    suspend fun save(id: String, path: String) = update {
        val (account, key) = target ?: return@update this
        if (attachments.orEmpty().none { it.id == id }) throw MailFailure(MailError.NOT_FOUND)
        saveAttachment(account, key, id, path)
        copy(saved = true)
    }

    private suspend fun update(reset: Boolean = false, block: suspend MailReaderState.() -> MailReaderState) = lock.withLock {
        val last = (if (reset) MailReaderState() else mutableState.value).copy(error = null, saved = false)
        mutableState.value = last.copy(busy = true)
        try { mutableState.value = last.block() }
        catch (e: CancellationException) { mutableState.value = last; throw e }
        catch (e: Exception) { mutableState.value = last.copy(error = e.mailError()) }
    }
}
