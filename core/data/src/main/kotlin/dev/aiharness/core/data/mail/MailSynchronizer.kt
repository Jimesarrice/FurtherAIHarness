package dev.aiharness.core.data.mail

import dev.aiharness.engine.mail.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock

class MailSynchronizer(
    private val store: RoomMailStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun sync(account: MailAccount, folder: String, provider: MailProvider, maxAttempts: Int = 3): MailSyncResult =
        store.syncLock.withLock { syncLocked(account, folder, provider, maxAttempts) }

    private suspend fun syncLocked(account: MailAccount, folder: String, provider: MailProvider, maxAttempts: Int): MailSyncResult {
        require(maxAttempts in 1..8)
        require(store.account(account.id) == account) { "账户不存在或已变更" }
        for (attempt in 1..maxAttempts) {
            try {
                var cursor = store.syncStatus(account.id, folder)?.cursor ?: MailCursor()
                repeat(200) {
                    val page = provider.fetch(account, folder, cursor, 50)
                    if (page.hasMore && cursor == page.cursor) throw MailFailure(MailError.INVALID_RESPONSE)
                    store.commitPage(account.id, folder, page, now())
                    cursor = page.cursor
                    if (!page.hasMore) return MailSyncResult(complete = true, attempts = attempt)
                }
                // Persisted progress remains valid; the next caller can continue the initial catch-up.
                return MailSyncResult(complete = false, attempts = attempt)
            } catch (e: MailFailure) {
                store.recordFailure(account.id, folder, e.error, now())
                if (!e.retryable || attempt == maxAttempts) return MailSyncResult(false, e.error, e.retryable, attempt)
                wait(250L shl (attempt - 1))
            }
        }
        error("Unreachable")
    }
}

data class MailSyncStatus(val cursor: MailCursor, val error: MailError?, val failures: Int, val updatedAt: Long)
data class MailSyncResult(val complete: Boolean, val error: MailError? = null, val retryable: Boolean = false, val attempts: Int)
