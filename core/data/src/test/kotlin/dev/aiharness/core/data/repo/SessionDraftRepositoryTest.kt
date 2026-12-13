package dev.aiharness.core.data.repo

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.session.RoomEventStore
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.session.MessageProjection
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.session.SessionInbox
import dev.aiharness.core.session.PendingInput
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionDraftRepositoryTest {
    private lateinit var db: AiHarnessDatabase
    private lateinit var repository: SessionRepository
    private val recording = setOf(LocalContentSource.RECORDING)

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AiHarnessDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = SessionRepository(db)
        db.sessionDao().insert(SessionEntity("s", null, "合成测试", null, createdAt = 1, updatedAt = 1, temporary = true))
    }
    @After fun tearDown() = db.close()

    @Test fun `draft metadata survives repository recreation without entering model history`() = runBlocking {
        val text = "  合成听写\n正文不变  "
        repository.saveDraft("s", text, recording, "voice")
        val reopened = SessionRepository(db)
        assertEquals(text, reopened.draft("s").text)
        assertEquals(recording, reopened.draft("s").localSources)
        val edited = reopened.saveDraft("s", "$text typed", revision = "edit")
        assertEquals(recording, edited.localSources)
        val rows = db.eventDao().list("s")
        assertTrue(rows.all { it.type == "draft/sources" && !it.payloadJson.contains("正文不变") })
        assertTrue(MessageProjection.deriveMessages(RoomEventStore(db).events("s")).isEmpty())
        reopened.saveDraft("s", "", revision = "empty")
        assertTrue(reopened.saveDraft("s", "unrelated", revision = "typed").localSources.isEmpty())
    }

    @Test fun `file backed synthetic draft restores after database close without schema migration`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "s5-draft-${java.util.UUID.randomUUID()}.db"
        try {
            val first = Room.databaseBuilder(context, AiHarnessDatabase::class.java, name).allowMainThreadQueries().build()
            try {
                first.sessionDao().insert(SessionEntity("fixture", null, "合成草稿", null, createdAt = 1, updatedAt = 1))
                SessionRepository(first).saveDraft("fixture", "  合成转写\n正文  ", recording, "persisted")
            } finally { first.close() }
            val reopened = Room.databaseBuilder(context, AiHarnessDatabase::class.java, name).allowMainThreadQueries().build()
            try {
                val draft = SessionRepository(reopened).draft("fixture")
                assertEquals("  合成转写\n正文  ", draft.text)
                assertEquals(recording, draft.localSources)
                assertEquals("persisted", draft.revision)
                assertEquals(7, reopened.openHelper.readableDatabase.version)
            } finally { reopened.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun `source insert failure rolls back text and sources atomically`() = runBlocking {
        repository.saveDraft("s", "original", revision = "original")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER synthetic_source_failure BEFORE INSERT ON events WHEN NEW.type = 'draft/sources' BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END")
        assertFails { repository.saveDraft("s", "voice", recording, "failed") }
        assertEquals("original", repository.draft("s").text)
        assertTrue(repository.draft("s").localSources.isEmpty())
        assertEquals("original", repository.draft("s").revision)
    }

    @Test fun `text update failure rolls back newly appended source metadata`() = runBlocking {
        repository.saveDraft("s", "original", revision = "original")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER synthetic_text_failure BEFORE UPDATE OF draft_text ON sessions BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END")
        assertFails { repository.saveDraft("s", "voice", recording, "failed") }
        assertEquals("original", repository.draft("s").text)
        assertTrue(repository.draft("s").localSources.isEmpty())
        assertEquals(1, db.eventDao().count("s"))
    }

    @Test fun `consume protects new same-text revision and clears matching metadata only`() = runBlocking {
        val old = repository.saveDraft("s", "same", recording, "old")
        repository.saveDraft("s", "", revision = "empty")
        val newer = repository.saveDraft("s", "same", recording, "new")
        assertFalse(repository.consumeDraft("s", old))
        assertEquals(newer, repository.draft("s"))
        assertTrue(repository.consumeDraft("s", newer))
        assertEquals("", repository.draft("s").text)
        assertTrue(repository.draft("s").localSources.isEmpty())
        assertTrue(repository.saveDraft("s", "next").localSources.isEmpty())
        assertFalse(db.sessionDao().byId("s")!!.temporary)
    }

    @Test fun `draft metadata alone does not prevent temporary empty session cleanup`() = runBlocking {
        repository.saveDraft("s", "synthetic", recording)
        repository.saveDraft("s", "")
        repository.deleteEmptyTemporary("s")
        assertNull(repository.byId("s"))
        assertTrue(db.eventDao().list("s").isEmpty())
    }

    @Test fun `pending sources recover from persisted codec and steering copy`() {
        val store = RoomEventStore(db)
        val input = PendingInput("q", "synthetic voice", localSources = recording)
        store.append("s", SessionEvent.InboxPut(input))
        val reopened = RoomEventStore(db)
        assertEquals(listOf(input), SessionInbox.derive(reopened.events("s")))
        reopened.append("s", SessionEvent.InboxPut(input.copy(nextStep = true)))
        val claimed = SessionInbox.derive(RoomEventStore(db).events("s")).single()
        assertEquals(recording, claimed.localSources)
        assertTrue(claimed.nextStep)
        reopened.append("s", SessionEvent.UserMessage(claimed.text, inboxId = claimed.id, localSources = claimed.localSources))
        assertTrue(SessionInbox.derive(reopened.events("s")).isEmpty())
        assertEquals(recording, MessageProjection.deriveMessages(reopened.events("s")).single().localSources)
    }
}
