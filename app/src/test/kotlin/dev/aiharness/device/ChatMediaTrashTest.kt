package dev.aiharness.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.session.RoomEventStore
import dev.aiharness.core.engine.ChatMedia
import dev.aiharness.core.session.SessionEvent
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlin.test.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class ChatMediaTrashTest {
    @Test fun confirmsExactFilesAndRestoresContextWithoutRemovingExportsOrBranchFiles() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        val events = RoomEventStore(db)
        val files = MeetingFiles(context, db)
        val storeRoot = File(context.filesDir,"agent-files")
        val generated = File(storeRoot,"generated/${UUID.randomUUID()}.png").apply { parentFile!!.mkdirs(); writeText("generated") }
        val imported = File(storeRoot,"chat-media/${UUID.randomUUID()}.mp4").apply { parentFile!!.mkdirs(); writeText("shared") }
        val exported = File(context.filesDir,"export-${UUID.randomUUID()}.png").apply{writeText("exported")}
        val job = SessionEvent.ToolResult("result","downloaded",media=listOf(ChatMedia(generated.path,"image/png",true),ChatMedia(exported.path,"image/png")))
        val photo = SessionEvent.UserMessage("视频",media=listOf(ChatMedia(imported.path,"video/mp4",true)))
        val id = UUID.randomUUID().toString()
        val branch = UUID.randomUUID().toString()
        val ops = FileOperations(SafeFileSystem(storeRoot))
        try {
            for(key in listOf(id,branch)) db.sessionDao().insert(SessionEntity(key,null,"验收",null,createdAt=1,updatedAt=1))
            events.append(id,photo); events.append(id,job); events.append(branch,photo)
            val preview = files.previewDeletion(id)
            assertEquals(1,preview.originals); assertEquals(1,preview.shared)
            assertFailsWith<IllegalStateException>{files.trashSession(id,requireMediaConsent=true)}
            events.append(id,SessionEvent.UserMessage("新消息"))
            assertFailsWith<IllegalStateException>{files.trashSession(id,preview.fingerprint,true)}
            assertTrue(generated.isFile)
            assertTrue(files.trashSession(id,files.previewDeletion(id).fingerprint,true))
            assertNull(db.sessionDao().byId(id)); assertTrue(events.events(id).isEmpty())
            assertFalse(generated.exists()); assertTrue(imported.isFile); assertTrue(exported.isFile)
            val token=ops.trashEntries().single{File(it.target).name==id}.token
            generated.writeText("replacement")
            val restarted = MeetingFiles(context, db)
            assertTrue(restarted.restoreFileUndo(ops, token).isError)
            assertEquals("replacement", generated.readText())
            assertNull(db.sessionDao().byId(id))
            assertEquals(token, ops.trashEntries().single { File(it.target).name == id }.token)
            assertTrue(generated.delete())
            val restored=restarted.restoreFileUndo(ops,token)
            assertFalse(restored.isError,restored.content)
            assertContains(restored.content,"会话已恢复")
            assertNotNull(db.sessionDao().byId(id)); assertEquals(job,events.events(id)[1].event)
            assertEquals("generated",generated.readText()); assertEquals("shared",imported.readText())
        } finally {
            ops.trashEntries().filter{File(it.target).name==id}.forEach{ops.purgeTrash(it.token,true)}
            listOf(generated,imported,exported).forEach{it.delete()}
            db.close()
        }
        Unit
    }
}
