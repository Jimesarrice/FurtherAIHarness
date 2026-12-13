package dev.aiharness.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.*
import dev.aiharness.core.engine.LocalInferenceGuard
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class MeetingLifecycleTest {
    private fun db()=Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(),AiHarnessDatabase::class.java).allowMainThreadQueries().build()
    private suspend fun create(db:AiHarnessDatabase,files:MeetingFiles):String {
        val id=UUID.randomUUID().toString()
        db.sessionDao().insert(SessionEntity(id,null,"新会话",null,createdAt=1,updatedAt=1,temporary=true))
        files.create(id);return id
    }
    @Test fun silentChunksAndLegacyPlaceholdersNeverEnterTranscript()=runBlocking {
        val db=db();try{
            val files=MeetingFiles(ApplicationProvider.getApplicationContext(),db);val id=create(db,files)
            assertNull(db.documentDao().byId("meeting-$id"))
            files.append(id,"pending-000-1.wav","",5000)
            files.append(id,"pending-5000-1.wav","[00:00:05] 未检测到可识别的语音。",10000)
            assertFalse(files.hasSpeech(id));assertFalse(files.transcript(id).contains("未检测到"))
            assertFalse(File(files.dir(id),"events.jsonl").readText().contains("未检测到"))
            assertTrue(files.committed(id,"pending-000-1.wav"));assertEquals(10000L,files.reconcileOffset(id))
            files.project(id);assertNull(db.documentDao().byId("meeting-$id"))
            assertTrue(files.deleteIfEmpty(id));assertNull(db.sessionDao().byId(id));assertFalse(files.exists(id))
        }finally{db.close()}
    }
    @Test fun activePendingArchivedAndDraftMeetingsArePreserved()=runBlocking {
        val db=db();try{
            val files=MeetingFiles(ApplicationProvider.getApplicationContext(),db)
            val active=create(db,files);files.update(active,"status" to JsonPrimitive("paused"));assertFalse(files.deleteIfEmpty(active))
            val pending=create(db,files);File(files.dir(pending),"pending-000-1.wav").writeBytes(PcmWav.encode(ShortArray(16000)));assertFalse(files.deleteIfEmpty(pending))
            val archive=create(db,files);File(files.dir(archive),"audio-000-1.wav").writeBytes(PcmWav.encode(ShortArray(16000)));assertFalse(files.deleteIfEmpty(archive))
            val draft=create(db,files);db.sessionDao().setDraft(draft,"还未发送的内容",2);assertFalse(files.deleteIfEmpty(draft))
            val chat=create(db,files);db.eventDao().insert(EventEntity(sessionId=chat,seq=0,type="user/message",payloadJson="{}",createdAt=2));assertFalse(files.deleteIfEmpty(chat))
        }finally{db.close()}
    }
    @Test fun speechAndRenamedTitleSurviveProjectionWithoutErasingDraft()=runBlocking {
        val db=db();try{
            val files=MeetingFiles(ApplicationProvider.getApplicationContext(),db);val id=create(db,files)
            db.sessionDao().rename(id,"发布讨论",2);db.sessionDao().setDraft(id,"下一个问题",3)
            files.append(id,"pending-000-1.wav","[00:00:01] 说话人1：明天发布",2000,speech=true)
            files.project(id);assertTrue(files.hasSpeech(id));assertFalse(files.deleteIfEmpty(id))
            assertEquals("发布讨论",db.documentDao().byId("meeting-$id")!!.title)
            assertEquals("下一个问题",db.sessionDao().byId(id)!!.draftText)
        }finally{db.close()}
    }
    @Test fun bundledSpeakerIsVerifiedAndCanBeRestoredOffline()=runBlocking {
        val assets=SpeechAssets(ApplicationProvider.getApplicationContext())
        assets.prepareBundledSpeaker()
        val a=SpeechAssets.speakers[1]
        assertEquals(a.bytes,assets.file(a.path).length())
        assertEquals(a.sha256,assets.file(a.path+".verified").readText())
        assets.delete(false);assertFalse(assets.file(a.path).exists())
        assets.prepareBundledSpeaker();assertEquals(a.bytes,assets.file(a.path).length())
    }
    @Test fun importCannotReplaceSpeechAssetsDuringActiveSpeechReservation()=runBlocking {
        val assets=SpeechAssets(ApplicationProvider.getApplicationContext())
        val missingSource=File(assets.root,"missing-import-source")
        LocalInferenceGuard.beginMeeting()
        try {
            val failure=runCatching{assets.importVerified(missingSource)}.exceptionOrNull()
            assertEquals("请先停止会议及语音验收",failure?.message)
            assertFalse(assets.running.value)
            assertTrue(LocalInferenceGuard.meetingActive)
        }finally{LocalInferenceGuard.endMeeting()}
    }
    @Test fun deletingSpeechModelsTouchesOnlyManifestFilesAndBlocksWhileRecording()=runBlocking {
        val assets=SpeechAssets(ApplicationProvider.getApplicationContext())
        val target=assets.file("speakers/segmentation.onnx");target.parentFile!!.mkdirs();target.writeText("test")
        val marker=assets.file("speakers/segmentation.onnx.verified");marker.writeText("test")
        val other=assets.file("unrelated.txt");other.writeText("keep")
        LocalInferenceGuard.beginMeeting()
        try{assertTrue(runCatching{assets.delete(false)}.isFailure);assertTrue(target.exists())}finally{LocalInferenceGuard.endMeeting()}
        assets.delete(false);assertFalse(target.exists());assertFalse(marker.exists());assertTrue(other.exists());assertTrue(assets.ready(false));assertFalse(assets.running.value)
    }
}
