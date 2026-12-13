package dev.aiharness.ui.mail

import android.content.Context
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.device.MailServices
import dev.aiharness.engine.mail.*
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Android only wires dependencies and navigation lifetime; the screen models have no Android dependencies. */
@HiltViewModel
internal class MailRouteViewModel @Inject constructor(
    private val services: MailServices,
    val callbacks: OutlookCallbackBroker,
    @ApplicationContext context: Context,
) : ViewModel() {
    private val store = services.store
    private val fs = SafeFileSystem(File(context.filesDir, "agent-files"))
    private suspend fun sync(account: MailAccount, folder: String) =
        services.synchronizer.sync(account, folder, services.provider(account))

    val accounts = MailAccountsModel(
        loadAccounts = { store.accounts().map { MailAccountStatus(it, store.latestSyncStatus(it.id)) } },
        remove = store::removeAccount,
        sync = ::sync,
    )
    val form = MailAccountFormModel(
        testConnection = { account, code ->
            // Use a one-shot password provider. A connection test has no persisted account or secret.
            ImapMailProvider(AngusMailTransport(passwords = { code })).folders(account)
        },
        saveAccount = store::addImapAccount,
    )
    /** The redirect arrives through OutlookCallbackActivity; this model checks state and does the exchange in the foreground. */
    val outlook = OutlookAuthorizationModel(
        buildUrl = { config, pkce -> services.oauth(config).authorizationUrl(pkce).toString() },
        exchange = { config, code, pkce, state -> services.oauth(config).exchange(code, pkce, state) },
        save = store::addGraphAccount,
    )
    val inbox = MailInboxModel(object : MailInboxData {
        override suspend fun accounts() = store.accounts()
        override suspend fun localFolders(accountId: String) = store.syncedFolders(accountId)
        override suspend fun list(accountId: String, folder: String?, offset: Int) =
            store.list(accountId, folder, MAIL_LIST_PAGE_SIZE, offset)
        override suspend fun search(accountId: String, query: String, folder: String?) =
            store.search(accountId, query, 50, folder)
        override suspend fun remoteFolders(account: MailAccount) = services.provider(account).folders(account)
        override suspend fun sync(account: MailAccount, folder: String) = this@MailRouteViewModel.sync(account, folder)
    })
    val reader = MailReaderModel(
        read = store::read,
        markRead = store::markLocalRead,
        listAttachments = { accountId, key ->
            val account = store.account(accountId) ?: throw MailFailure(MailError.AUTH)
            services.provider(account).attachments(account, key)
        },
        saveAttachment = { accountId, key, id, path ->
            withContext(Dispatchers.IO) { check(fs.workspace.isDirectory || fs.workspace.mkdirs()) }
            val readTool = services.tools(fs).definitions.single { it.name == "mail_read" }
            val args = buildJsonObject {
                put("account_id", accountId)
                put("folder", key.folder)
                put("message_id", key.id)
                put("attachment_id", id)
                put("destination", path)
            }
            if (readTool.executor.execute(args.toString()).isError) throw MailFailure(MailError.UNAVAILABLE)
        },
    )
    val draft = MailDraftModel(store::account, store::read, ::workspaceFiles)

    /** Uses the same one-shot snapshot as the mail_send / mail_reply tools, so validation, audit and limits are shared. */
    val send = MailSendModel { reply, arguments ->
        withContext(Dispatchers.IO) { check(fs.workspace.isDirectory || fs.workspace.mkdirs()) }
        val name = if (reply) "mail_reply" else "mail_send"
        checkNotNull(services.tools(fs).definitions.single { it.name == name }.prepareApproval).invoke(arguments)
    }

    private suspend fun workspaceFiles(relativeDirectory: String) = withContext(Dispatchers.IO) {
        val directory = fs.resolve(relativeDirectory)
        val root = fs.workspace.canonicalFile
        if (!directory.exists() && directory == root) return@withContext emptyList()
        require(directory.isDirectory)
        directory.listFiles().orEmpty().mapNotNull { entry ->
            val relative = entry.relativeTo(root).invariantSeparatorsPath
            val resolved = runCatching { fs.resolve(relative) }.getOrNull() ?: return@mapNotNull null
            // Never list paths escaping via a symlink or expose inaccessible workspace paths.
            if (resolved != entry.absoluteFile || !SafeFileSystem.contains(root, resolved) ||
                (!entry.isFile && !entry.isDirectory)) return@mapNotNull null
            MailWorkspaceEntry(relative, entry.name, entry.isDirectory)
        }.sortedWith(compareBy<MailWorkspaceEntry> { !it.isDirectory }.thenBy { it.name.lowercase() }).take(250)
    }
}
