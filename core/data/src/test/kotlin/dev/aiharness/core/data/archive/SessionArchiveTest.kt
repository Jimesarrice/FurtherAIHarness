package dev.aiharness.core.data.archive

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.DocVersionEntity
import dev.aiharness.core.data.db.DocumentEntity
import dev.aiharness.core.data.db.EventEntity
import dev.aiharness.core.data.db.MeetingEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.data.session.RoomEventStore
import dev.aiharness.core.data.session.SessionEventCodec
import dev.aiharness.core.data.session.SessionEventTypes
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.session.PendingInput
import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.session.SessionInbox
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionArchiveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val id = "session-A"
    private fun session() = SessionEntity(id, null, "Synthetic title", "local", pinned = true,
        createdAt = 1, updatedAt = 2, manualPosition = 9, lastUsedAt = 3)
    private fun database() = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(),
        AiHarnessDatabase::class.java).allowMainThreadQueries().build()

    private suspend fun withDatabase(action: suspend (AiHarnessDatabase) -> Unit) {
        val db = database()
        try { action(db) } finally { db.close() }
    }

    @Test fun `raw events draft and queued attachment round trip without replaying approvals`() = runBlocking {
        withDatabase { db ->
            val repo = SessionRepository(db)
            db.sessionDao().insert(session())
            val draft = repo.saveDraft(id, "local draft", setOf(LocalContentSource.RECORDING), "draft-rev")
            val shared = tmp.newFile("shared.pdf").canonicalFile.apply { writeText("shared synthetic bytes") }
            val sourceKey = ArchiveFileKey("cache", shared.name)
            val pending = PendingInput("inbox-fixture", "manual only", attachmentPaths = listOf(shared.path))
            val events = RoomEventStore(db) { 14 }
            events.appendUserInput(id, SessionEvent.InboxPut(pending))
            db.eventDao().insert(EventEntity(sessionId = id, seq = 10, type = "future/event", payloadJson = "{ \"keep\": true }", createdAt = 12))
            db.eventDao().insert(EventEntity(sessionId = id, seq = 13, type = SessionEventTypes.TOOL_APPROVAL, payloadJson = "{\"approval\":\"do not copy\"}", createdAt = 18))
            val independent = DocumentEntity("meeting-$id", null, "Independent", "never archive", 1, 2)
            db.documentDao().insert(independent)
            val archives = RoomSessionArchives(db)
            val zip = SessionArchiveZip(tmp.newFolder("archives").canonicalFile)
            val snapshot = archives.snapshot(id, null)
            val index = zip.publish(snapshot, mapOf(sourceKey to shared), 20)
            assertNotNull(db.sessionDao().byId(id)) // Publication alone is not removal authority.
            archives.commitArchive(index, snapshot, null)
            assertNull(db.sessionDao().byId(id))
            assertEquals(independent, db.documentDao().byId(independent.id))
            assertEquals("shared synthetic bytes", shared.readText())
            zip.stage(index).use { stage ->
                assertEquals(snapshot.session, stage.rows.session)
                assertEquals(snapshot.events.dropLast(1).map { it.copy(id = 0) }, stage.rows.events)
                stage.install(stage.files.single(), shared)
                archives.commitRestore(index, stage.rows, stage.hasMeeting)
            }
            assertEquals(draft, repo.draft(id))
            assertEquals(listOf(pending), SessionInbox.derive(events.events(id)))
            val raw = db.eventDao().list(id)
            assertEquals(snapshot.events.dropLast(1).map { it.copy(id = 0) }, raw.dropLast(1).map { it.copy(id = 0) })
            assertTrue(raw.none { restored -> snapshot.events.any { it.id == restored.id } })
            assertTrue(raw.none { it.type == SessionEventTypes.TOOL_APPROVAL || "do not copy" in it.payloadJson })
            assertEquals(14L, events.append(id, SessionEvent.UserMessage("next")).seq)
            assertNull(archives.index(id))
        }
    }

    @Test fun `archive commit rejects a stale snapshot and a missing source never removes rows`() = runBlocking {
        withDatabase { db ->
            db.sessionDao().insert(session())
            val zip = SessionArchiveZip(tmp.newFolder("archives").canonicalFile)
            val archives = RoomSessionArchives(db)
            val snapshot = archives.snapshot(id, null)
            val absent = File(tmp.root.canonicalFile, "absent")
            assertFails { zip.publish(snapshot, mapOf(ArchiveFileKey("cache", absent.name) to absent), 10) }
            assertEquals(session(), db.sessionDao().byId(id))
            assertNull(archives.index(id))
            val index = zip.publish(snapshot, emptyMap(), 10)
            db.eventDao().insert(EventEntity(sessionId = id, seq = 4, type = "changed", payloadJson = "{}", createdAt = 8))
            assertFailsWith<IllegalStateException> { archives.commitArchive(index, snapshot, null) }
            assertEquals(session(), db.sessionDao().byId(id))
            assertEquals(4, db.eventDao().list(id).single().seq)
            assertNull(archives.index(id))
            assertTrue(zip.verify(index).isEmpty())
        }
    }

    @Test fun `meeting versions are linked by evidence and restore cannot overwrite a conflicting row`() = runBlocking {
        withDatabase { db ->
            db.sessionDao().insert(session())
            val linked = "meeting-$id"
            val meeting = MeetingEntity(linked, "title", null, "transcript", "summary", "stopped", 5)
            val doc = DocumentEntity(linked, null, "title", "edited", 6, 9)
            val version = DocVersionEntity("v1", linked, 1, "transcript", 7)
            db.meetingDao().insert(meeting)
            db.documentDao().insert(doc)
            db.documentDao().insertVersion(version)
            val archives = RoomSessionArchives(db)
            assertFails { archives.snapshot(id, ArchiveMeetingOrigin(4, "transcript", false, false)) }
            val origin = ArchiveMeetingOrigin(5, "transcript", false, false)
            val snapshot = archives.snapshot(id, origin)
            val zip = SessionArchiveZip(tmp.newFolder("archives").canonicalFile)
            val sources = listOf("meeting.json", "events.jsonl", "transcript.md", "pending-00000000001000-1.wav").associate { name ->
                ArchiveFileKey("meeting", name) to tmp.newFile(name).canonicalFile.apply { writeText(name) }
            }
            val index = zip.publish(snapshot, sources, 10)
            archives.commitArchive(index, snapshot, origin)
            assertNull(db.documentDao().byId(linked))
            assertNull(db.documentDao().versionById(version.id))
            assertNull(db.meetingDao().byId(linked))
            zip.stage(index).use { stage ->
                val conflict = doc.copy(contentMd = "independent replacement")
                db.documentDao().insert(conflict)
                assertFails { archives.commitRestore(index, stage.rows, true) }
                assertEquals(index, archives.index(id))
                assertEquals(conflict, db.documentDao().byId(linked))
                assertNull(db.sessionDao().byId(id))
                db.documentDao().delete(conflict)
                // Inject a late failure, after the session and linked rows have been inserted.
                db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_archive_consume BEFORE DELETE ON session_archives BEGIN SELECT RAISE(ABORT, 'synthetic'); END")
                assertFails { archives.commitRestore(index, stage.rows, true) }
                assertEquals(index, archives.index(id))
                assertNull(db.documentDao().byId(linked))
                assertNull(db.sessionDao().byId(id))
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_archive_consume")
                archives.commitRestore(index, stage.rows, true)
                assertEquals(doc, db.documentDao().byId(linked))
                assertEquals(listOf(version), db.documentDao().listVersions(linked))
                assertEquals(meeting, db.meetingDao().byId(linked))
                assertFails { archives.commitRestore(index, stage.rows, true) }
                Unit
            }
        }
    }

    @Test fun `rollback removes only created unchanged bytes and corrupt zip fails before install`() {
        val root = tmp.newFolder("archives").canonicalFile
        val zip = SessionArchiveZip(root)
        val source = tmp.newFile("source").canonicalFile.apply { writeText("original") }
        val keys = listOf("new", "reuse", "changed", "conflict").map { ArchiveFileKey("cache", it) }
        val index = zip.publish(SessionArchiveRows(session(), emptyList(), null, null, emptyList()), keys.associateWith { source }, 10)
        val dest = tmp.newFolder("dest").canonicalFile
        File(dest, "reuse").writeText("original")
        File(dest, "conflict").writeText("different")
        zip.stage(index).use { stage ->
            for (entry in stage.files.take(3)) stage.install(entry, File(dest, entry.key.name))
            File(dest, "changed").apply { assertTrue(delete()); writeText("replacement") }
            assertFails { stage.install(stage.files.last(), File(dest, "conflict")) }
            stage.rollback()
        }
        assertFalse(File(dest, "new").exists())
        assertEquals("original", File(dest, "reuse").readText())
        assertEquals("replacement", File(dest, "changed").readText())
        assertEquals("different", File(dest, "conflict").readText())
        File(root, index.fileName).appendText("changed zip")
        assertFails { zip.stage(index) }
        assertTrue(File(root, index.fileName).isFile)
    }

    @Test fun `cleanup exposes current stage and zip failures without deleting unexpected bytes`() {
        val root = tmp.newFolder("archives").canonicalFile
        val zip = SessionArchiveZip(root)
        val source = tmp.newFile("source").canonicalFile.apply { writeText("synthetic bytes") }
        val rows = SessionArchiveRows(session(), emptyList(), null, null, emptyList())
        val index = zip.publish(rows, mapOf(ArchiveFileKey("cache", source.name) to source), 10)
        val stage = zip.stage(index)
        val stageDir = stage.file(stage.files.single()).parentFile
        val unexpected = File(stageDir, "unexpected").apply { assertTrue(createNewFile()); writeText("keep") }
        assertFails { stage.close() }
        assertEquals("keep", unexpected.readText())
        assertTrue(unexpected.delete())
        stage.close()
        assertFalse(stageDir.exists())

        val archive = File(root, index.fileName).apply { appendText("changed fixture") }
        val changed = archive.readBytes()
        assertFails { zip.removeZip(index) }
        assertContentEquals(changed, archive.readBytes())
    }

    @Test fun `exclusive admission neither waits nor invalidates a reserved writer`() {
        val first = assertNotNull(SessionWriteBarrier.tryWrite(id))
        val second = assertNotNull(SessionWriteBarrier.tryWrite(id))
        assertFailsWith<SessionWriteBarrier.Busy> { SessionWriteBarrier.exclusive(id) }
        first.close()
        first.close()
        assertFailsWith<SessionWriteBarrier.Busy> { SessionWriteBarrier.exclusive(id) }
        second.close()
        SessionWriteBarrier.exclusive(id).use {
            assertNull(SessionWriteBarrier.tryWrite(id))
            assertFailsWith<SessionWriteBarrier.Busy> { SessionWriteBarrier.exclusive(id) }
            assertNotNull(SessionWriteBarrier.tryWrite("unrelated")).close()
        }
        assertNotNull(SessionWriteBarrier.tryWrite(id)).close()
    }
}
