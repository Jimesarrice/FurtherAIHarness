package dev.aiharness.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.workspace.MeetingReadTool
import dev.aiharness.core.data.db.*
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class RecordedWorkspaceStoreTest {
    @Test fun deletingTranscriptDocumentSurvivesProjectionAppendAndRestart()=runBlocking{
        val context=ApplicationProvider.getApplicationContext<Context>();val db=Room.inMemoryDatabaseBuilder(context,AiHarnessDatabase::class.java).allowMainThreadQueries().build()
        val files=MeetingFiles(context,db);val id=UUID.randomUUID().toString()
        try{
            db.sessionDao().insert(SessionEntity(id,null,"文档删除回归",null,createdAt=1,updatedAt=1));files.create(id);files.append(id,"speech","真实转写",2000,speech=true);files.project(id)
            val store=RecordedWorkspaceStore(RoomWorkspaceStore(db),files);assertNotNull(store.readDoc("meeting-$id"));store.deleteDoc("meeting-$id");assertNull(store.readDoc("meeting-$id"))
            files.append(id,"later","后续转写",3000,speech=true);files.project(id);assertNull(store.readDoc("meeting-$id"));assertNotNull(store.readMeeting("meeting-$id"));assertNull(store.readDoc("meeting-$id"))
            val restarted=RecordedWorkspaceStore(RoomWorkspaceStore(db),MeetingFiles(context,db));restarted.listMeetings();assertNull(restarted.readDoc("meeting-$id"));assertTrue(files.transcript(id).contains("真实转写"));assertTrue(files.transcript(id).contains("后续转写"));assertNotNull(db.sessionDao().byId(id))
            val ordinary=store.writeDoc("普通文档","正文");store.deleteDoc(ordinary.id);assertNull(store.readDoc(ordinary.id))
        }finally{files.dir(id).deleteRecursively();db.close()}
    }
    @Test fun legacyRecordingReadsByAllIdsAndRenameKeepsSummaryAndDraft()=runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val db=Room.inMemoryDatabaseBuilder(context,AiHarnessDatabase::class.java).allowMainThreadQueries().build()
        val files=MeetingFiles(context,db);val id=UUID.randomUUID().toString()
        try{
            db.sessionDao().insert(SessionEntity(id,null,"录音会议",null,createdAt=1,updatedAt=1))
            files.create(id);db.sessionDao().rename(id,"中文评审",2);db.sessionDao().setDraft(id,"尚未发送",2)
            files.append(id,"old","[00:00:01] 说话人1：周五验收",2000)
            assertNull(db.meetingDao().byId("meeting-$id")) // legacy file with no meeting table registration
            val store=RecordedWorkspaceStore(RoomWorkspaceStore(db),files)
            val tool=MeetingReadTool(store)
            assertTrue(tool.run("{}").content.contains("周五验收"))
            assertEquals("meeting-$id",store.readMeeting(id)!!.id)
            assertEquals("中文评审",store.readMeeting("meeting-$id")!!.title)
            assertEquals("meeting-$id",store.readMeeting("中文评审")!!.id)
            store.updateMeetingSummary("meeting-$id","周五验收决定")
            db.sessionDao().rename(id,"发布验收",3);files.append(id,"new","[00:00:02] 说话人2：同意",3000,speech=true)
            val renamed=store.readMeeting("发布验收")!!
            assertEquals("周五验收决定",renamed.summary);assertTrue(renamed.transcript.contains("同意"))
            assertEquals("尚未发送",db.sessionDao().byId(id)!!.draftText)
            assertEquals(1,store.listMeetings().size)
            store.deleteMeeting("meeting-$id");assertTrue(store.listMeetings().isEmpty())
            assertTrue(files.exists(id));assertTrue(files.transcript(id).contains("周五验收"))
            val restarted=RecordedWorkspaceStore(RoomWorkspaceStore(db),MeetingFiles(context,db))
            assertTrue(restarted.listMeetings().isEmpty()) // removed workspace entry does not reappear
        }finally{files.dir(id).deleteRecursively();db.close()}
    }
    @Test fun silentRecordingIsNotPublishedAndImportedMeetingStillReads()=runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val db=Room.inMemoryDatabaseBuilder(context,AiHarnessDatabase::class.java).allowMainThreadQueries().build()
        val files=MeetingFiles(context,db);val id=UUID.randomUUID().toString()
        try{
            db.sessionDao().insert(SessionEntity(id,null,"空会议",null,createdAt=1,updatedAt=1));files.create(id)
            files.append(id,"silent","",5000);val store=RecordedWorkspaceStore(RoomWorkspaceStore(db),files)
            assertTrue(store.listMeetings().isEmpty());assertNull(store.readMeeting(id))
            val imported=store.createMeeting("导入会议","已有转写")
            assertEquals(imported.id,store.readMeeting(null)!!.id);assertEquals(imported,store.readMeeting("导入会议"))
        }finally{files.dir(id).deleteRecursively();db.close()}
    }
}
