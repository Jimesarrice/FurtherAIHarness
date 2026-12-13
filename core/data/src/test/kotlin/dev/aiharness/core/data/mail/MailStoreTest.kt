package dev.aiharness.core.data.mail

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.engine.mail.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MailStoreTest {
    @Test fun resumesFromCommittedUidAndDoesNotDuplicate() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AiHarnessDatabase::class.java).build()
        try {
            val vault = MemoryVault()
            val store = RoomMailStore(db, vault)
            val account = MailAccount("a", "合成账户", "sender@example.test", MailPreset.QQ)
            store.addImapAccount(account, "fixture-private")
            assertEquals("fixture-private", store.password(account))
            val row = db.mailDao().account("a")!!
            assertFalse(row.toString().contains("fixture-private"))
            assertEquals(setOf(row.keyRef), vault.values.keys)
            assertEquals(account, store.account("a"))

            val seen = mutableListOf<Long>()
            var offline = true
            fun message(uid: Long) = MailMessage(MailKey("INBOX", "5:$uid"), "合成主题", "author@example.test", "一段需要检索的正文 AlphaBeta", uid)
            val transport = object : MailTransport by UnusedTransport {
                override suspend fun fetch(account: MailAccount, folder: String, cursor: MailCursor, limit: Int): MailPage {
                    seen += cursor.lastUid
                    return when {
                        cursor.lastUid == 0L -> MailPage(listOf(message(1), message(1)), MailCursor(5, 1), hasMore = true)
                        offline -> throw MailFailure(MailError.NETWORK, retryable = true)
                        cursor.lastUid == 1L -> MailPage(listOf(message(2)), MailCursor(5, 2))
                        else -> MailPage(emptyList(), cursor)
                    }
                }
            }
            val provider = ImapMailProvider(transport)
            val sync = MailSynchronizer(store, wait = {})
            assertEquals(MailError.NETWORK, sync.sync(account, "INBOX", provider).error)
            assertEquals(1L, store.syncStatus("a", "INBOX")!!.cursor.lastUid)
            assertEquals(3, store.syncStatus("a", "INBOX")!!.failures)
            offline = false
            assertNull(sync.sync(account, "INBOX", provider).error)
            assertNull(sync.sync(account, "INBOX", provider).error)
            assertEquals(listOf(0L, 1L, 1L, 1L, 1L, 2L), seen)
            assertEquals(listOf("5:2", "5:1"), store.list("a", "INBOX", 10, 0).map { it.key.id })
            assertEquals(2, store.search("a", "检索的正文", 10).size)
            assertEquals(2, store.search("a", "habEt", 10).size)
            assertEquals(2, store.search("a", "AlphaBeta", 10).size)
            assertFalse(store.search("a", "OR \"*", 10).any())
            assertNull(store.syncStatus("a", "INBOX")!!.error)
            val reset = object : MailTransport by UnusedTransport {
                override suspend fun fetch(account: MailAccount, folder: String, cursor: MailCursor, limit: Int) =
                    MailPage(listOf(message(1).copy(key = MailKey("INBOX", "6:1"), subject = "新邮件", body = "新正文")), MailCursor(6, 1), reset = true)
            }
            assertNull(sync.sync(account, "INBOX", reset).error)
            assertEquals(listOf("6:1"), store.list("a", "INBOX", 10, 0).map { it.key.id })
            assertTrue(store.search("a", "AlphaBeta", 10).isEmpty())
        } finally { db.close() }
    }

    @Test fun removesOnlySelectedAccountIncludingOrphanableFtsRowsAndVaultEntry() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AiHarnessDatabase::class.java).build()
        try {
            val vault = MemoryVault()
            val store = RoomMailStore(db, vault)
            val first = MailAccount("a", "Fixture A", "first@example.test", MailPreset.QQ)
            val second = MailAccount("b", "Fixture B", "second@example.test", MailPreset.OUTLOOK)
            store.addImapAccount(first, "fixture-only")
            store.addGraphAccount(second, GraphOAuthConfig("fixture", "fixture://callback"), GraphTokens("synthetic", null, 1))
            for (account in listOf(first, second)) {
                for (folder in listOf("INBOX", "Archive")) {
                    val msg = MailMessage(MailKey(folder, "1"), "fixture subject", "author@example.test", "indexed sample", 1)
                    store.commitPage(account.id, folder, MailPage(listOf(msg), MailCursor(5, 1)), 10)
                }
            }
            val removedRef = db.mailDao().account(first.id)!!.keyRef
            val keptRef = db.mailDao().account(second.id)!!.keyRef
            assertTrue(store.removeAccount(first.id))
            assertFalse(store.removeAccount(first.id))
            assertEquals(listOf(second), store.accounts())
            assertTrue(store.list(first.id, null, 10, 0).isEmpty())
            assertTrue(store.search(first.id, "sample", 10).isEmpty())
            assertNull(store.syncStatus(first.id, "INBOX"))
            assertNull(store.syncStatus(first.id, "Archive"))
            assertFalse(vault.contains(removedRef))
            assertTrue(vault.contains(keptRef))
            assertEquals(2, store.search(second.id, "sample", 10).size)
            db.openHelper.readableDatabase.query("SELECT count(*) FROM mail_index").use {
                assertTrue(it.moveToFirst())
                assertEquals(2, it.getInt(0))
            }
        } finally { db.close() }
    }

    private class MemoryVault : SecretVault {
        val values = mutableMapOf<String, String>()
        override suspend fun put(keyRef: String, secret: String) { values[keyRef] = secret }
        override suspend fun get(keyRef: String) = values[keyRef]
        override suspend fun delete(keyRef: String) { values.remove(keyRef) }
        override suspend fun contains(keyRef: String) = keyRef in values
    }

    private object UnusedTransport : MailTransport {
        override suspend fun folders(account: MailAccount): List<String> = error("unused")
        override suspend fun fetch(account: MailAccount, folder: String, cursor: MailCursor, limit: Int): MailPage = error("unused")
        override suspend fun read(account: MailAccount, key: MailKey): MailMessage = error("unused")
        override suspend fun attachments(account: MailAccount, key: MailKey): List<MailAttachment> = error("unused")
        override suspend fun attachmentBytes(account: MailAccount, key: MailKey, attachmentId: String): ByteArray = error("unused")
        override suspend fun markRead(account: MailAccount, key: MailKey): Unit = error("unused")
        override suspend fun send(account: MailAccount, mail: OutgoingMail): Unit = error("unused")
    }
}
