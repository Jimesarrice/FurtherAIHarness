package dev.aiharness.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.db.*
import dev.aiharness.core.data.repo.SessionDeletionHandler
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class MeetingSessionTrashTest{
    @Test fun repositoryDeletionTrashesAllFilesAndRestoreRecoversSessionEventsDraftAndSummary()=runBlocking{
        val context=ApplicationProvider.getApplicationContext<Context>();val db=Room.inMemoryDatabaseBuilder(context,AiHarnessDatabase::class.java).allowMainThreadQueries().build();val files=MeetingFiles(context,db);val id=UUID.randomUUID().toString();val ops=FileOperations(SafeFileSystem(File(context.filesDir,"agent-files")));var token:String?=null
        val cacheFile=File(context.cacheDir,"chat-attachments/fixture-$id.txt").apply{parentFile!!.mkdirs();writeText("导入附件正文")};val payload=buildJsonObject{put("text","保留对话");put("path",cacheFile.path)}.toString()
        try{
            db.sessionDao().insert(SessionEntity(id,null,"会议删除回归",null,createdAt=1,updatedAt=2,draftText="未发送草稿"));files.create(id);db.sessionDao().rename(id,"会议删除回归",3);files.append(id,"speech","保留真实转写",4000,speech=true);files.project(id)
            db.eventDao().insert(EventEntity(sessionId=id,seq=0,type="user/message",payloadJson=payload,createdAt=3));val meeting=db.meetingDao().byId("meeting-$id")!!;db.meetingDao().update(meeting.copy(summaryMd="已有纪要"))
            File(files.dir(id),"audio-0000.wav").writeBytes(byteArrayOf(1,2,3));File(files.dir(id),"attachments").mkdirs();File(files.dir(id),"attachments/note.txt").writeText("附件")
            val repo=SessionRepository(db.sessionDao(),SessionDeletionHandler{files.trashSession(it)});repo.delete(id)
            assertNull(db.sessionDao().byId(id));assertTrue(db.eventDao().list(id).isEmpty());assertNull(db.documentDao().byId("meeting-$id"));assertNull(db.meetingDao().byId("meeting-$id"));assertFalse(files.exists(id));assertFalse(cacheFile.exists())
            val entry=ops.trashEntries().single{File(it.target).canonicalFile==File(context.filesDir,"agent-files/meetings/$id").canonicalFile};token=entry.token;assertTrue(entry.bytes>3)
            val restarted=MeetingFiles(context,db);restarted.reconcileWorkspace();assertNull(db.documentDao().byId("meeting-$id"));assertNull(db.sessionDao().byId(id))
            val restored=restarted.restoreFileUndo(ops,entry.token)
            assertFalse(restored.isError,restored.content);assertContains(restored.content,"会话已恢复");token=null
            assertEquals("会议删除回归",db.sessionDao().byId(id)!!.title);assertEquals("未发送草稿",db.sessionDao().byId(id)!!.draftText);assertEquals(payload,db.eventDao().list(id).single().payloadJson);assertEquals("导入附件正文",cacheFile.readText());assertEquals("已有纪要",db.meetingDao().byId("meeting-$id")!!.summaryMd);assertTrue(db.documentDao().byId("meeting-$id")!!.contentMd.contains("保留真实转写"));assertContentEquals(byteArrayOf(1,2,3),File(files.dir(id),"audio-0000.wav").readBytes());assertEquals("附件",File(files.dir(id),"attachments/note.txt").readText());restarted.reconcileWorkspace();assertEquals(1,db.eventDao().list(id).size)
        }finally{token?.let{ops.purgeTrash(it,true)};files.dir(id).deleteRecursively();cacheFile.delete();db.close()}
    }
    @Test fun sameUndoSurvivesAttachmentRoomAndLateTransactionConflicts() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).allowMainThreadQueries().build()
        val id = UUID.randomUUID().toString()
        val rowId = "meeting-$id"
        val files = MeetingFiles(context, db)
        val workspace = File(context.filesDir, "agent-files").canonicalFile
        val ops = FileOperations(SafeFileSystem(workspace))
        val directory = File(workspace, "meetings/$id")
        val attachment = File(context.cacheDir, "chat-attachments/fixture-$id.txt").apply { parentFile!!.mkdirs(); writeText("original") }
        val payload = buildJsonObject { put("path", attachment.path) }.toString()
        val session = SessionEntity(id, null, "原会话", null, createdAt=1, updatedAt=1)
        try {
            db.sessionDao().insert(session)
            files.create(id)
            files.append(id, "speech", "合成转写", 1000, speech=true)
            files.project(id)
            db.eventDao().insert(EventEntity(sessionId=id, seq=0, type="user/message", payloadJson=payload, createdAt=2))
            db.eventDao().insert(EventEntity(sessionId=id, seq=1, type="tool/approval", payloadJson="{}", createdAt=3))
            assertTrue(files.trashSession(id))
            val token = ops.trashEntries().single { it.target == directory.path }.token
            attachment.writeText("new data")
            assertTrue(files.restoreFileUndo(ops, token).isError)
            assertEquals("new data", attachment.readText())
            assertFalse(directory.exists())
            assertTrue(attachment.delete())
            val newDoc = DocumentEntity(rowId, null, "新文档", "新内容", 3, 3)
            db.documentDao().insert(newDoc)
            assertTrue(files.restoreFileUndo(ops, token).isError)
            assertEquals(newDoc, db.documentDao().byId(rowId))
            assertFalse(directory.exists() || attachment.exists())
            db.documentDao().delete(newDoc)
            db.sessionDao().insert(session.copy(title="新会话"))
            assertTrue(files.restoreFileUndo(ops, token).isError)
            assertEquals("新会话", db.sessionDao().byId(id)?.title)
            db.sessionDao().delete(checkNotNull(db.sessionDao().byId(id)))
            assertEquals(token, ops.trashEntries().single { it.target == directory.path }.token)

            // A late Room failure happens after the file copies, but the live meeting stays fenced.
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_restore_event BEFORE INSERT ON events BEGIN SELECT RAISE(ABORT, 'synthetic restore failure'); END")
            assertTrue(files.restoreFileUndo(ops, token).isError)
            val undo = assertNotNull(ops.directoryUndo(token))
            assertEquals(FileOperations.UndoPhase.RESTORING, undo.phase)
            assertTrue(undo.backup.isDirectory)
            assertTrue(File(directory, "deleted-session.json").isFile)
            assertNull(db.sessionDao().byId(id))
            assertFails { ops.purgeTrash(token, immediate = true) }
            val restarted = MeetingFiles(context, db)
            restarted.restoreRecoveredSessions()
            restarted.reconcileWorkspace()
            assertNull(db.sessionDao().byId(id))
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_restore_event")
            val result = restarted.restoreFileUndo(ops, token)
            assertFalse(result.isError, result.content)
            assertEquals("original", attachment.readText())
            assertEquals(payload, db.eventDao().list(id).single().payloadJson)
            assertNotNull(db.documentDao().byId(rowId))
            assertTrue(restarted.playbackMetadata.entries(id).isEmpty())
            assertFalse(File(directory, "deleted-session.json").exists())
            assertTrue(restarted.restoreFileUndo(ops, token).isError)
        } finally { directory.deleteRecursively(); attachment.delete(); db.close() }
    }

    @Test fun deletedLegacySessionFilesGoToTrashRatherThanRecreatingWorkspaceEntries()=runBlocking{
        val context=ApplicationProvider.getApplicationContext<Context>();val db=Room.inMemoryDatabaseBuilder(context,AiHarnessDatabase::class.java).allowMainThreadQueries().build();val files=MeetingFiles(context,db);val id=UUID.randomUUID().toString();val ops=FileOperations(SafeFileSystem(File(context.filesDir,"agent-files")))
        try{
            db.sessionDao().insert(SessionEntity(id,null,"历史会议",null,createdAt=1,updatedAt=1));files.create(id);files.append(id,"speech","孤立转写",2000,speech=true);files.project(id);db.sessionDao().delete(db.sessionDao().byId(id)!!)
            files.reconcileWorkspace();assertFalse(files.exists(id));assertNull(db.documentDao().byId("meeting-$id"));assertNull(db.meetingDao().byId("meeting-$id"));val entry=ops.trashEntries().single{File(it.target).name==id};assertTrue(entry.bytes>0);ops.purgeTrash(entry.token,true);Unit
        }finally{files.dir(id).deleteRecursively();db.close()}
    }
    @Test fun attachmentReferencedByAnotherSessionRemainsAvailable()=runBlocking{
        val context=ApplicationProvider.getApplicationContext<Context>();val db=Room.inMemoryDatabaseBuilder(context,AiHarnessDatabase::class.java).allowMainThreadQueries().build();val files=MeetingFiles(context,db);val id=UUID.randomUUID().toString();val other=UUID.randomUUID().toString();val attachment=File(context.cacheDir,"chat-attachments/shared-$id.txt").apply{parentFile!!.mkdirs();writeText("shared")};val ops=FileOperations(SafeFileSystem(File(context.filesDir,"agent-files")))
        try{
            for(session in listOf(id,other)){db.sessionDao().insert(SessionEntity(session,null,"共享引用",null,createdAt=1,updatedAt=1));db.eventDao().insert(EventEntity(sessionId=session,seq=0,type="user/message",payloadJson=buildJsonObject{put("path",attachment.path)}.toString(),createdAt=1))}
            files.create(id);files.append(id,"speech","正文",1000,speech=true);files.project(id);assertTrue(files.trashSession(id));assertEquals("shared",attachment.readText());assertNotNull(db.sessionDao().byId(other));val token=ops.trashEntries().single{File(it.target).name==id}.token;ops.purgeTrash(token,true)
        }finally{attachment.delete();files.dir(id).deleteRecursively();db.close()};Unit
    }
    @Test fun activeRecordingIsNeverDeletedAndOrdinarySessionStillDeletes()=runBlocking{
        val context=ApplicationProvider.getApplicationContext<Context>();val db=Room.inMemoryDatabaseBuilder(context,AiHarnessDatabase::class.java).allowMainThreadQueries().build();val files=MeetingFiles(context,db);val id=UUID.randomUUID().toString()
        try{
            db.sessionDao().insert(SessionEntity(id,null,"录音中",null,createdAt=1,updatedAt=1));files.create(id);files.update(id,"status" to JsonPrimitive("recording"));val repo=SessionRepository(db.sessionDao(),SessionDeletionHandler{files.trashSession(it)})
            assertFailsWith<IllegalStateException>{repo.delete(id)};assertNotNull(db.sessionDao().byId(id));assertTrue(files.exists(id))
            val ordinary=repo.create("普通会话");repo.delete(ordinary.id);assertNull(repo.byId(ordinary.id))
        }finally{files.dir(id).deleteRecursively();db.close()};Unit
    }
}
