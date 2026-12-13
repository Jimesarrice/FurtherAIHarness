package dev.aiharness.device

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.archive.ArchiveFileKey
import dev.aiharness.core.data.archive.RoomSessionArchives
import dev.aiharness.core.data.archive.SessionArchiveZip
import dev.aiharness.core.data.archive.SessionWriteBarrier
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.DocVersionEntity
import dev.aiharness.core.data.db.EventEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.session.SessionEventCodec
import dev.aiharness.core.session.PendingInput
import dev.aiharness.core.session.SessionEvent
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionArchiveIntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private fun database() = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
        .allowMainThreadQueries().build()

    private suspend fun withDatabase(action: suspend (AiHarnessDatabase) -> Unit) {
        val db = database()
        try { action(db) } finally { db.close() }
    }

    @Test fun `missing legacy and typed attachment paths stay required and independent files stay references`() = runBlocking {
        withDatabase { db ->
            val id = UUID.randomUUID().toString()
            val cache = File(context.cacheDir.canonicalFile, "chat-attachments").apply { mkdirs() }
            val typed = File(cache, "$id-typed.docx").apply { writeText("typed fixture") }
            val legacy = File(cache, "$id-legacy.pdf") // Deliberately absent.
            val pendingLegacy = File(cache, "$id-pending.pdf")
            val independent = File(context.filesDir.canonicalFile, "agent-files/keep.md")
            val media = SessionMediaFiles(context, db)
            val pending = SessionEventCodec.encode(SessionEvent.InboxPut(PendingInput(
                "pending", "read document\n[附件] pending：${pendingLegacy.path}（1 KB）", attachmentPaths = listOf(typed.path, independent.path),
            )))
            val old = SessionEventCodec.encode(SessionEvent.UserMessage("read\n[附件] legacy：${legacy.path}（1 KB）；使用本地doc_parse读取，云端上传需单独审批。"))
            val sources = media.archiveSources(listOf(
                EventEntity(sessionId = id, seq = 0, type = pending.type, payloadJson = pending.payloadJson, createdAt = 2),
                EventEntity(sessionId = id, seq = 1, type = old.type, payloadJson = old.payloadJson, createdAt = 3),
            ))
            assertEquals(setOf(typed, legacy, pendingLegacy), sources.values.toSet())
            assertFalse(legacy.exists())
        }
    }

    @Test fun `archived meeting does not become a legacy orphan and restore preserves edited document and versions`() = runBlocking {
        withDatabase { db ->
            val id = UUID.randomUUID().toString()
            db.sessionDao().insert(SessionEntity(id, null, "Meeting fixture", null, createdAt = 1, updatedAt = 1))
            val meetings = MeetingFiles(context, db)
            meetings.create(id)
            meetings.append(id, "speech", "synthetic transcript", speech = true)
            meetings.project(id)
            val doc = assertNotNull(db.documentDao().byId("meeting-$id"))
            val edited = doc.copy(contentMd = "edited draft")
            val version = DocVersionEntity("version-$id", doc.id, 1, doc.contentMd, doc.updatedAt)
            db.documentDao().insertVersion(version)
            db.documentDao().update(edited)
            val sources = meetings.archiveSources(id)
            assertTrue(ArchiveFileKey("meeting", "events.jsonl") in sources)
            val origin = assertNotNull(meetings.archiveOrigin(id, sources))
            val archive = RoomSessionArchives(db)
            val zip = SessionArchiveZip(File(context.noBackupFilesDir.canonicalFile, "test-archives-$id"))
            val snapshot = archive.snapshot(id, origin)
            val index = zip.publish(snapshot, sources, 2)
            archive.commitArchive(index, snapshot, origin)
            assertNull(db.meetingDao().byId(doc.id))
            assertNull(db.documentDao().byId(doc.id))
            meetings.recover()
            meetings.project(id)
            assertFalse(meetings.deleteIfEmpty(id))
            assertNull(db.sessionDao().byId(id))
            assertTrue(sources.values.all { it.isFile })
            zip.stage(index).use { staged ->
                for (entry in staged.files) staged.install(entry, meetings.archiveTarget(id, entry.key))
                staged.installMarker("session-archive-restored-v1\n".encodeToByteArray(), meetings.restoredMarker(id))
                archive.commitRestore(index, staged.rows, staged.hasMeeting)
            }
            meetings.reconcileWorkspace()
            assertEquals(edited, db.documentDao().byId(doc.id))
            assertEquals(listOf(version), db.documentDao().listVersions(doc.id))
            assertTrue(File(meetings.dir(id), "meeting.json").isFile)
        }
    }

    @Test fun `ZIP restore preserves playback and only the new explicit delete undo recovers Room`() = withPlaybackFixture {
        val oldPage = assertNotNull(openPlayback())
        val oldFence = assertNotNull(meetings.playbackMetadata.snapshotForVerification(id))
        service.archive(id)
        assertTrue(oldPage.state.value.closed)
        assertNull(oldFence.withCurrentFence(meetings.playbackMetadata) { true })
        assertContentEquals(indexBytes, playbackIndex.readBytes())
        assertNull(openPlayback())
        val cold = freshMeetings()
        cold.recover()
        cold.reconcileWorkspace()
        assertDeleted()

        // Force ZIP restore to install the audio instead of reusing the equal destination.
        assertTrue(audio.delete())
        assertEquals(id, service.restore(id).sessionId)
        assertContentEquals(wav, audio.readBytes())
        assertContentEquals(indexBytes, playbackIndex.readBytes())
        assertPlayback(cold)
        assertTrue(oldPage.state.value.closed)
        assertTrue(meetings.restoredMarker(id).isFile)

        assertTrue(meetings.trashSession(id))
        assertTrue(meetings.playbackMetadata.entries(id).isEmpty())
        assertDeleted()
        val token = ops.trashEntries().single { File(it.target) == directory }.token
        // E's file partition reads this same undo catalog; an existing ZIP is not a second row.
        val unifiedPreview = ops.previewTrash()
        assertEquals(listOf(token), unifiedPreview.entries.map { it.token })
        assertDeleted()
        // A copied recovery directory must not be replayed by startup/projection, nor by
        // a generic delete+undo that uses a different token for the same path and bytes.
        assertTrue(File(workspace, ".tool-state/trash/$token").copyRecursively(directory))
        val afterDelete = freshMeetings()
        afterDelete.recover()
        afterDelete.reconcileWorkspace()
        assertFalse(afterDelete.deleteIfEmpty(id))
        assertDeleted()
        val genericDelete = ops.definitions.single { it.name == "file_delete" }.executor.execute(
            buildJsonObject { put("path", directory.path) }.toString(),
        )
        assertFalse(genericDelete.isError, genericDelete.content)
        val wrongUndo = afterDelete.restoreFileUndo(ops, genericDelete.content.substringAfter("undo_token="))
        assertTrue(wrongUndo.isError, wrongUndo.content)
        assertContains(wrongUndo.content, "快照不属于本次删除")
        assertDeleted()
        assertFalse(directory.exists()) // The mismatched token does not even reinstall bytes.

        val undone = afterDelete.restoreFileUndo(ops, token)
        assertFalse(undone.isError, undone.content)
        assertContains(undone.content, "会话已恢复")
        assertNotNull(db.sessionDao().byId(id))
        val event = db.eventDao().list(id).single()
        assertEquals("synthetic chat history", assertIs<SessionEvent.UserMessage>(
            SessionEventCodec.decode(event.type, event.payloadJson),
        ).content)
        assertEquals(transcript, db.meetingDao().byId(meetingId)?.transcriptJson)
        assertEquals(transcript, db.documentDao().byId(meetingId)?.contentMd)
        assertFalse(File(directory, "deleted-session.json").exists())
        assertTrue(meetings.restoredMarker(id).isFile)
        assertNull(openPlayback(afterDelete)) // Delete/undo never reissues eligibility from the ZIP or WAV.
        assertTrue(afterDelete.playbackMetadata.entries(id).isEmpty())
    }

    @Test fun `archive transaction failure closes old page but active meeting can still play`() = withPlaybackFixture {
        val oldPage = assertNotNull(openPlayback())
        val oldFence = assertNotNull(meetings.playbackMetadata.snapshotForVerification(id))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_archive BEFORE DELETE ON sessions BEGIN SELECT RAISE(ABORT, 'synthetic archive failure'); END",
        )
        assertFails { service.archive(id) }
        assertTrue(oldPage.state.value.closed) // The failure was after the archive fence.
        assertNull(oldFence.withCurrentFence(meetings.playbackMetadata) { true })
        assertNull(db.sessionArchiveDao().bySessionId(id))
        assertNotNull(db.sessionDao().byId(id))
        assertContentEquals(indexBytes, playbackIndex.readBytes())
        assertPlayback(meetings)
    }

    private fun withPlaybackFixture(action: suspend PlaybackFixture.() -> Unit) = runBlocking {
        withDatabase { db ->
            val filesDir = temp.newFolder("private-files")
            val noBackup = temp.newFolder("no-backup")
            val local = object : ContextWrapper(context) {
                override fun getFilesDir(): File = filesDir
                override fun getNoBackupFilesDir(): File = noBackup
            }
            val fixture = PlaybackFixture(local, db)
            fixture.seed()
            fixture.action()
        }
    }

    private class PlaybackFixture(private val localContext: Context, val db: AiHarnessDatabase) {
        val id = UUID.randomUUID().toString()
        val meetingId = "meeting-$id"
        fun freshMeetings() = MeetingFiles(localContext, db,
            MeetingPlaybackMetadata({ localContext.noBackupFilesDir }, syncParent = {}))
        val meetings = freshMeetings()
        val workspace = File(localContext.filesDir.canonicalFile, "agent-files")
        val directory = File(workspace, "meetings/$id")
        val ops = FileOperations(SafeFileSystem(workspace))
        val service = SessionArchiveService(localContext, db, meetings, object : SessionArchiveService.RuntimeFence {
            override suspend fun <T> withIdle(id: String, action: suspend () -> T): T =
                SessionWriteBarrier.exclusive(id).use { action() }
        })
        private val pending = "pending-00000000000000-1.wav"
        private val pcm = ShortArray(1_600) { it.toShort() }
        val wav = PcmWav.encode(pcm)
        val audio = File(directory, "audio-00000000000000-1.wav")
        val playbackIndex = File(localContext.noBackupFilesDir, MeetingPlaybackMetadata.FILE_NAME)
        lateinit var indexBytes: ByteArray
        lateinit var transcript: String
        private val played = mutableListOf<ShortArray>()

        suspend fun seed() {
            db.sessionDao().insert(SessionEntity(id, null, "Synthetic meeting", null, createdAt = 1, updatedAt = 1))
            meetings.create(id)
            val utterance = MeetingUtterance(10, 30, "Synthetic speaker", "synthetic transcript")
            val rendered = assertNotNull(MeetingJournalUtteranceSpans.render(pending, 0, 100, listOf(utterance)))
            meetings.append(id, pending, rendered.text, 100, speech = true)
            meetings.project(id)
            transcript = assertNotNull(db.meetingDao().byId(meetingId)).transcriptJson
            val message = SessionEventCodec.encode(SessionEvent.UserMessage("synthetic chat history"))
            db.eventDao().insert(EventEntity(sessionId = id, seq = 0, type = message.type, payloadJson = message.payloadJson, createdAt = 2))
            audio.writeBytes(wav)
            val run = MeetingPendingChunks().begin(id)
            val metadata = meetings.playbackMetadata
            metadata.begin(run)
            metadata.publish(run) {
                MeetingPlaybackChunk(id, pending, 100, FileOperations.hash(audio),
                    listOf(MeetingPlaybackUtterance(0, 10, 30)), rendered.candidate)
            }
            metadata.end(run)
            indexBytes = playbackIndex.readBytes()
        }

        suspend fun openPlayback(files: MeetingFiles = meetings) = files.openPlayback(meetingId, transcript) { clip, _ ->
            played += clip
            object : MeetingPlaybackOutput {
                override val frame = 0
                override fun start(onFocusLost: () -> Unit) = true
                override fun pause() = Unit
                override fun seek(frame: Int) = Unit
                override fun close() = Unit
            }
        }

        suspend fun assertPlayback(files: MeetingFiles) {
            played.clear()
            assertNotNull(openPlayback(files)).use { it.playBlock(it.playableBlocks.single()) }
            assertContentEquals(pcm.copyOfRange(160, 480), played.single())
        }

        suspend fun assertDeleted() {
            assertNull(db.sessionDao().byId(id))
            assertNull(db.meetingDao().byId(meetingId))
            assertNull(db.documentDao().byId(meetingId))
        }
    }
}
