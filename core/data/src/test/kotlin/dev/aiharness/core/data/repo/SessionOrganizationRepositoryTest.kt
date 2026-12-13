package dev.aiharness.core.data.repo

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionOrganizationRepositoryTest {
    @Test
    fun `manual orders survive reopen and reject stale lists`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Robolectric includes the test name in the Windows database path.
        val file = "order-${UUID.randomUUID().toString().take(8)}.db"
        fun open() = Room.databaseBuilder(context, AiHarnessDatabase::class.java, file).build()
        try {
            val first = open()
            val ids = try {
                val repo = SessionRepository(first) { 5 }
                val groupA = repo.createGroup("Alpha")
                val groupB = repo.createGroup("Beta")
                first.sessionDao().insert(SessionEntity("a", null, "First", null, pinned = true, createdAt = 1, updatedAt = 2))
                first.sessionDao().insert(SessionEntity("b", null, "Second", null, createdAt = 1, updatedAt = 3))
                assertEquals(1, repo.setGroup("a", groupA.id))
                assertTrue(repo.saveSessionOrder(listOf("b", "a")))
                assertTrue(repo.saveGroupOrder(listOf(groupB.id, groupA.id)))
                assertFalse(repo.saveSessionOrder(listOf("a")))
                assertFalse(repo.saveSessionOrder(listOf("b", "b")))
                assertFalse(repo.saveSessionOrder(listOf("b", "missing")))
                assertFalse(repo.saveGroupOrder(listOf(groupA.id)))
                assertEquals(1, repo.renameGroup(groupA.id, "Renamed"))
                assertEquals(1, repo.setGroup("a", groupB.id))
                listOf(groupB.id, groupA.id)
            } finally { first.close() }

            val reopened = open()
            try {
                val repo = SessionRepository(reopened)
                assertEquals(ids, repo.observeGroups().first().map { it.id })
                assertEquals(listOf("Beta", "Renamed"), repo.observeGroups().first().map { it.name })
                val a = checkNotNull(repo.byId("a"))
                assertEquals(1, a.manualPosition)
                assertEquals(0, repo.byId("b")?.manualPosition)
                assertEquals(ids.first(), a.groupId)
                assertTrue(a.pinned)
                assertEquals(2L, a.lastUsedAt)
                assertEquals(1, repo.deleteGroup(ids.first()))
                assertNull(repo.byId("a")?.groupId)
                assertEquals(1, repo.byId("a")?.manualPosition)
            } finally { reopened.close() }
        } finally { context.deleteDatabase(file) }
    }

    @Test
    fun `metadata writes and exact drafts do not touch recency`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        try {
            var now = 10L
            val repo = SessionRepository(db) { now }
            val session = repo.create("Fixture", temporary = true)
            now = 20
            val group = repo.createGroup("Group")
            repo.rename(session.id, "Renamed")
            repo.setModel(session.id, "fixture-model")
            repo.setGroup(session.id, group.id)
            assertTrue(repo.saveSessionOrder(listOf(session.id)))
            repo.saveDraft(session.id, "草稿  ")
            assertEquals(10L, repo.byId(session.id)?.lastUsedAt)
            assertEquals(20L, repo.byId(session.id)?.updatedAt)
            assertEquals("草稿  ", repo.draft(session.id).text)
            now = 21
            repo.markUsed(session.id)
            assertEquals(21L, repo.byId(session.id)?.lastUsedAt)
            assertEquals(20L, repo.byId(session.id)?.updatedAt)
        } finally { db.close() }
    }

    @Test
    fun `history times include existing conversation edits but ignore opens and recovery metadata`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        try {
            var now = 10L
            val repo = SessionRepository(db) { now }
            val first = repo.create("First")
            val second = repo.create("Second")
            val events = dev.aiharness.core.data.session.RoomEventStore(db) { now }

            now = 20
            events.append(first.id, dev.aiharness.core.session.SessionEvent.AssistantStep("Reply"))
            now = 25
            repo.rename(second.id, "Renamed")
            now = 30
            repo.markUsed(first.id)
            events.append(first.id, dev.aiharness.core.session.SessionEvent.ToolResult("call", "Recovered", isError = true))
            events.append(first.id, dev.aiharness.core.session.SessionEvent.TurnEnd("turn", "interrupted_recovered"))

            assertEquals(mapOf(first.id to 20L, second.id to 25L),
                repo.observeHistory().first().associate { it.id to it.updatedAt })
            assertEquals(10L, repo.byId(first.id)?.updatedAt)

            now = 40
            events.append(first.id, dev.aiharness.core.session.SessionEvent.HistoryRewind(0))
            assertEquals(40L, repo.observeHistory().first().single { it.id == first.id }.updatedAt)
        } finally {
            db.close()
        }
    }

    @Test
    fun `new chat grouping follows durable input not title draft or permanence`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        try {
            val repo = SessionRepository(db)
            val a = repo.create("Fixture", temporary = true)
            val b = repo.create("Fixture with queue", temporary = true)
            val group = repo.createGroup("Fixture group")
            repo.rename(a.id, "Already renamed")
            repo.markPermanent(a.id)
            repo.saveDraft(a.id, "Not yet sent")
            assertFalse(repo.observeHasUserInput(a.id).first())
            assertEquals(1, repo.setGroupBeforeFirstInput(a.id, group.id))
            val events = dev.aiharness.core.data.session.RoomEventStore(db)
            events.appendUserInput(a.id, dev.aiharness.core.session.SessionEvent.UserMessage("Sent"))
            events.appendUserInput(b.id, dev.aiharness.core.session.SessionEvent.InboxPut(
                dev.aiharness.core.session.PendingInput("queued", "Queued")))
            events.append(b.id, dev.aiharness.core.session.SessionEvent.InboxRemove("queued"))
            for (id in listOf(a.id, b.id)) {
                assertTrue(repo.observeHasUserInput(id).first())
                assertEquals(0, repo.setGroupBeforeFirstInput(id, null))
            }
            assertEquals(group.id, repo.byId(a.id)?.groupId)
            assertEquals(1, repo.setGroup(a.id, null)) // Drawer editing still works.
        } finally { db.close() }
    }

}
