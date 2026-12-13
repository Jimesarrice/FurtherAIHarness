package dev.aiharness.ui

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.engine.LocalContentSource
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ChatDictationDraftStoreTest {
    @Test fun revisionMismatchRejectsEvenSameTextAndSuccessWritesOnlyDraftMetadata() = runBlocking {
        withDatabase { db ->
            val repository = repository(db)
            val old = repository.saveDraft("s", "existing", revision = "old")
            val current = repository.saveDraft("s", old.text, revision = "current")
            val proposed = current.copy(text = "existing\nsynthetic transcript",
                localSources = setOf(LocalContentSource.RECORDING), revision = "addition")
            assertNull(repository.saveDraftIfUnchanged("s", old, proposed))
            assertEquals(current, repository.draft("s"))
            assertEquals(proposed, repository.saveDraftIfUnchanged("s", current, proposed))
            assertEquals(proposed, SessionRepository(db).draft("s"))
            assertTrue(db.sessionDao().byId("s")!!.temporary)
            val events = db.eventDao().list("s")
            assertEquals(List(3) { "draft/sources" }, events.map { it.type })
            assertFalse(events.any { "synthetic transcript" in it.payloadJson })
        }
    }

    @Test fun conditionalAppendRollsBackBothTextAndSourcesOnWriteFailure() = runBlocking {
        withDatabase { db ->
            val repository = repository(db)
            val original = repository.saveDraft("s", "existing", revision = "original")
            val proposed = original.copy(text = "existing\nsynthetic transcript",
                localSources = setOf(LocalContentSource.RECORDING), revision = "addition")
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER synthetic_text_failure BEFORE UPDATE OF draft_text ON sessions " +
                    "BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END",
            )
            assertFails { repository.saveDraftIfUnchanged("s", original, proposed) }
            assertEquals(original, repository.draft("s"))
            assertEquals(1, db.eventDao().count("s"))
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER synthetic_text_failure")
            assertEquals(proposed, repository.saveDraftIfUnchanged("s", original, proposed))
        }
    }

    private suspend fun withDatabase(test: suspend (AiHarnessDatabase) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Application>(), AiHarnessDatabase::class.java,
        ).allowMainThreadQueries().build()
        try { test(db) } finally { db.close() }
    }

    private suspend fun repository(db: AiHarnessDatabase): SessionRepository {
        db.sessionDao().insert(SessionEntity("s", null, "Synthetic", null,
            createdAt = 1, updatedAt = 1, temporary = true))
        return SessionRepository(db)
    }
}
