package dev.aiharness.device.interpret

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.workspace.DocReadTool
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import dev.aiharness.core.engine.LocalContentSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InterpretWorkspaceTest {
    @Test fun recordingDocumentNeverOverwritesAndReadsAsRecording() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        try {
            val store = RoomWorkspaceStore(db)
            val original = store.writeDoc("collision", "original")
            assertTrue(runCatching { store.createRecordingDoc("collision", "changed") }.isFailure)
            assertEquals("original", store.readDoc(original.id)?.content)
            val doc = store.createRecordingDoc("same day", "# Synthetic text")
            assertEquals(1, doc.version)
            assertTrue(doc.id.startsWith("meeting-"))
            val read = DocReadTool(store).run("""{"id_or_title":"same day"}""")
            assertFalse(read.isError)
            assertEquals(setOf(LocalContentSource.RECORDING), read.localSources)
        } finally { db.close() }
    }
}
