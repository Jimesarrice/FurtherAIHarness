package dev.aiharness.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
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
class MeetingFilesTest {
    @Test fun journalRecoversTornTailAndProjectsOneDocument()=runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val db=Room.inMemoryDatabaseBuilder(context,AiHarnessDatabase::class.java).allowMainThreadQueries().build()
        try {
            val id=UUID.randomUUID().toString()
            db.sessionDao().insert(SessionEntity(id=id,assistantId=null,modelRef=null,title="新会话",temporary=true,createdAt=1,updatedAt=1))
            val files=MeetingFiles(context,db);files.create(id)
            files.append(id,"chunk-1","[00:00:01] 说话人1：确认明天上线")
            File(files.dir(id),"events.jsonl").appendText("{broken")
            files.append(id,"chunk-2","[00:00:03] 说话人2：我来验证")
            files.append(id,"chunk-2","SHOULD NOT DUPLICATE")
            assertEquals("parsed journal records",3,files.readJournal(id).size)
            assertEquals("parsed last text","[00:00:03] 说话人2：我来验证",files.readJournal(id).last()["text"]!!.jsonPrimitive.content)
            files.project(id);files.project(id)
            val body=files.transcript(id)
            assertTrue("transcript=$body journal=${File(files.dir(id),"events.jsonl").readText()}",body.contains("确认明天上线"));assertFalse(body.contains("SHOULD NOT"))
            assertEquals(body,db.documentDao().byId("meeting-$id")!!.contentMd)
            assertFalse(db.sessionDao().byId(id)!!.temporary)
            files.update(id,"status" to JsonPrimitive("recording"))
            assertEquals(listOf(id),files.recover())
            assertEquals("interrupted",files.meta(id)["status"]!!.jsonPrimitive.content)
            assertTrue(files.reference(id).contains("<meeting_transcript>"))
            assertTrue(files.recover().isEmpty())
            val pending=File(files.dir(id),"pending-00000000001000-1.wav")
            pending.writeBytes(PcmWav.encode(ShortArray(16000)))
            assertEquals(2000L,files.reconcileOffset(id))
            files.append(id,"long","正文".repeat(3000))
            val short=files.reference(id,512)
            assertTrue(short.contains("中间内容未注入"));assertTrue(short.length<1200)
            assertTrue(files.committed(id,"chunk-1"));assertFalse(files.committed(id,"missing"))
        } finally {db.close()}
    }
    @Test fun repetitiveDecoderOutputIsFlaggedWithoutRejectingNormalSpeech(){
        assertTrue(SpeechResultQuality.repetitive("líng "+"yīn ".repeat(45)))
        assertTrue(SpeechResultQuality.repetitive("我是".repeat(20)))
        assertFalse(SpeechResultQuality.repetitive("和你们一起走过很多很多的路，坚持到底。"))
        assertFalse(SpeechResultQuality.repetitive(""))
    }
    @Test fun pcmWavRoundTripPreservesSignedSamples(){
        val a=shortArrayOf(Short.MIN_VALUE,-1,0,1,Short.MAX_VALUE)
        val wav=PcmWav.encode(a)
        assertEquals("RIFF",String(wav,0,4));assertArrayEquals(a,PcmWav.decode(wav))
    }
}
