package dev.aiharness.ui

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.MeetingEntity
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class ProjectedChatMeetingReaderTest {
    @Test fun `metadata limit is tie-safe exact reads preserve raw data and the reader writes nothing`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        try {
            val dao = db.meetingDao()
            val rows = (0..52).reversed().map { index ->
                MeetingEntity("meeting-${index.toString().padStart(2, '0')}", "Duplicate synthetic title", null,
                    transcriptJson = "Fixture $index\r\n😀 ", summaryMd = "Not for review", status = "done", createdAt = 20)
            }
            rows.forEach { dao.insert(it) }
            val before = dao.observeAll().first()
            val reader = ProjectedChatMeetingReader(db)
            val list = reader.list()
            assertEquals(rows.map { it.id }.sorted().take(50), list.map { it.id })
            assertEquals(setOf("Duplicate synthetic title"), list.map { it.title }.toSet())
            assertEquals(setOf(20L), list.map { it.createdAt }.toSet())
            assertNull(reader.readExact("Duplicate synthetic title"))
            assertNull(reader.readExact(""))
            assertNull(reader.readExact("MEETING-03"))
            val exact = requireNotNull(reader.readExact("meeting-03"))
            assertEquals("Fixture 3\r\n😀 ", exact.transcript)
            assertEquals("meeting-03", exact.source.meetingId)
            assertEquals(exact.source, reader.observeExact("meeting-03").first()?.source)
            assertEquals(before, dao.observeAll().first())
        } finally {
            db.close()
        }
    }
}
