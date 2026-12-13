package dev.aiharness.device

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.DirectoryArchive
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.DocumentEntity
import dev.aiharness.core.data.db.MeetingEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.device.MeetingTranscriptRowProjection.Block
import dev.aiharness.device.MeetingTranscriptRowProjection.RowLocation
import dev.aiharness.device.MeetingTranscriptRowProjection.Snapshot
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import dev.aiharness.feature.workspace.MeetingPlaybackProblem
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingTranscriptRowSourceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `managed source projects exact text and resolves the original journal ordinal`() = withFixture {
        val snapshot = assertNotNull(project())
        assertEquals(transcript, snapshot.transcript)
        assertEquals(transcript, snapshot.blocks.joinToString("") { it.text })
        assertEquals(HEADER, snapshot.blocks.first().text)
        val row = snapshot.blocks.filterIsInstance<Block.Utterance>().single()
        assertEquals(rendered.text, row.text)
        assertEquals(RowLocation(SESSION, KEY, 0), projection.resolveForTest(page, snapshot, row.id))
    }

    @Test fun `a different selected meeting with identical text never binds the open page`() = withFixture {
        seed(OTHER_SESSION)
        val otherPage = projection.open(OTHER_SESSION)
        val other = assertNotNull(project("meeting-$OTHER_SESSION", assertNotNull(projection.begin(otherPage))))
        val otherRow = other.blocks.filterIsInstance<Block.Utterance>().single()
        assertEquals(RowLocation(OTHER_SESSION, KEY, 0), projection.resolveForTest(otherPage, other, otherRow.id))

        val selectedPage = projection.open(SESSION)
        val reads = metadataReads.get()
        assertPlain(project("meeting-$OTHER_SESSION", assertNotNull(projection.begin(selectedPage))))
        assertPlain(project(SESSION, assertNotNull(projection.begin(selectedPage))))
        assertEquals(reads, metadataReads.get(), "mismatched or invalid selections must skip source reads")
    }

    @Test fun `workspace hidden source is plain even while Room still has the meeting`() = withFixture {
        writeManifest(SESSION, hidden = true)
        assertPlain(project())
    }

    @Test fun `pending restore marker keeps an otherwise valid source plain`() = withFixture {
        File(directory(SESSION), "deleted-session.json").writeText("{}")
        assertPlain(project())
    }

    @Test fun `malformed journal is not salvaged for display row binding`() = withFixture {
        journal(SESSION).appendText("{\n")
        assertPlain(project())
    }

    @Test fun `oversize journal is rejected even when its display text is unchanged`() = withFixture {
        val blankRecord = buildJsonObject {
            put("key", "blank")
            put("text", "")
            put("padding", "x".repeat(1024 * 1024))
        }
        journal(SESSION).appendText("$blankRecord\n")
        assertPlain(project())
    }

    @Test fun `revoked metadata leaves text plain and retires old row IDs`() = withFixture {
        val before = assertNotNull(project())
        val row = before.blocks.filterIsInstance<Block.Utterance>().single()
        assertNotNull(projection.resolveForTest(page, before, row.id))
        metadata.revoke(SESSION)
        assertEquals(emptyList(), metadata.entries(SESSION))
        assertPlain(project())
        assertNull(projection.resolveForTest(page, before, row.id))
    }

    @Test fun `superseded requests skip source reads and cannot replace the current snapshot`() = withFixture {
        val before = assertNotNull(project())
        val beforeRow = before.blocks.filterIsInstance<Block.Utterance>().single()
        val stale = assertNotNull(projection.begin(page))
        val latest = assertNotNull(projection.begin(page))
        val reads = metadataReads.get()

        assertNull(project(request = stale))
        assertEquals(reads, metadataReads.get())
        assertNotNull(projection.resolveForTest(page, before, beforeRow.id))
        val current = assertNotNull(project(request = latest))
        val currentRow = current.blocks.filterIsInstance<Block.Utterance>().single()
        assertNotEquals(beforeRow.id, currentRow.id)
        assertNull(project(request = stale))
        assertNull(projection.resolveForTest(page, before, beforeRow.id))
        assertEquals(RowLocation(SESSION, KEY, 0), projection.resolveForTest(page, current, currentRow.id))
    }

    @Test fun `production click delivers only the digest bound interval and rechecks on the next click`() = withFixture {
        val archive = archive(SESSION)
        archive.writeBytes(wav)
        val page = assertNotNull(openPlayback())
        page.use {
            val row = page.playableBlocks.single()
            assertEquals(rendered.text, page.blocks[row])
            assertTrue(samples.isEmpty())
            page.playBlock(row)
            assertContentEquals(pcm.copyOfRange(10 * 16, 30 * 16), samples.single())
            assertEquals(20, page.state.value.durationMs)
            archive.writeBytes(wav.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
            page.playBlock(row)
            assertEquals(MeetingPlaybackProblem.INTEGRITY, page.state.value.problem)
            assertEquals(1, samples.size)
            assertEquals(1, releases)
        }
    }

    @Test fun `archive absent at open is plain while disappearance at click is a refusal`() = withFixture {
        assertNull(openPlayback())
        val archive = archive(SESSION)
        archive.writeBytes(wav)
        assertNotNull(openPlayback()).use { page ->
            assertTrue(archive.delete())
            page.playBlock(page.playableBlocks.single())
            assertEquals(MeetingPlaybackProblem.MISSING, page.state.value.problem)
            assertEquals(page.playableBlocks, page.state.value.missingBlocks)
            assertTrue(samples.isEmpty())
        }
    }

    @Test fun `managed workspace hide closes output without revoking retained metadata`() = withFixture {
        archive(SESSION).writeBytes(wav)
        assertNotNull(openPlayback()).use { page ->
            page.playBlock(page.playableBlocks.single())
            hide()
            assertTrue(page.state.value.closed)
            assertEquals(1, releases)
            assertTrue(metadata.entries(SESSION).isNotEmpty())
            assertNull(openPlayback())
        }
    }

    @Test fun `archiving a meeting releases playback without changing generic undo`() = withFixture {
        archive(SESSION).writeBytes(wav)
        assertNotNull(openPlayback()).use { page ->
            page.playBlock(page.playableBlocks.single())
            archiveAndUndo(SESSION) {
                assertTrue(page.state.value.closed)
                assertEquals(1, releases)
                assertNull(openPlayback())
                assertTrue(metadata.entries(SESSION).isNotEmpty())
            }
            assertTrue(page.state.value.closed)
            assertContentEquals(wav, archive(SESSION).readBytes())
            assertNotNull(openPlayback()).close()
        }
    }

    private fun withFixture(test: suspend Fixture.() -> Unit) = runBlocking {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val filesDir = temp.newFolder("files")
        val context = object : ContextWrapper(base) {
            override fun getFilesDir(): File = filesDir
        }
        val db = Room.inMemoryDatabaseBuilder(base, AiHarnessDatabase::class.java).build()
        try {
            val fixture = Fixture(db, context, temp.newFolder("metadata"))
            fixture.seed(SESSION)
            fixture.test()
        } finally {
            db.close()
        }
    }

    private class Fixture(private val db: AiHarnessDatabase, context: Context, private val metadataDir: File) {
        private val filesDir = context.filesDir
        val metadataReads = AtomicInteger()
        val metadata = MeetingPlaybackMetadata({ metadataReads.incrementAndGet(); metadataDir }, syncParent = {})
        private val files = MeetingFiles(context, db, metadata)
        val projection = MeetingTranscriptRowProjection()
        val page = projection.open(SESSION)
        private val utterance = MeetingUtterance(10, 30, "Speaker", "café\r\nsecond line")
        val rendered = assertNotNull(MeetingJournalUtteranceSpans.render(KEY, 0, END, listOf(utterance)))
        val transcript = "$HEADER\n${rendered.text}"
        private val seededSessions = mutableListOf<String>()

        val pcm = ShortArray(16_000) { it.toShort() }
        val wav = PcmWav.encode(pcm)
        val samples = mutableListOf<ShortArray>()
        var releases = 0
            private set

        fun archive(id: String) = File(directory(id), "audio-00000000000000-1.wav")
        suspend fun hide() = files.hideWorkspaceMeeting(SESSION)
        suspend fun openPlayback() = files.openPlayback("meeting-$SESSION", transcript) { clip, _ ->
            samples += clip
            object : MeetingPlaybackOutput {
                override var frame = 0
                override fun start(onFocusLost: () -> Unit) = true
                override fun pause() = Unit
                override fun seek(frame: Int) { this.frame = frame }
                override fun close() { releases++ }
            }
        }

        fun directory(id: String) = File(filesDir, "agent-files/meetings/$id")

        suspend fun archiveAndUndo(id: String, onArchived: suspend () -> Unit) {
            val root = File(filesDir, "agent-files")
            val archive = DirectoryArchive(SafeFileSystem(root), onSourceMoved = files::onArchiveSourceMoved)
            val plan = archive.definitions.first { it.name == "archive_plan" }.executor.execute(buildJsonObject {
                put("path", directory(id).path)
                put("destination", File(root, "archived-$id").path)
            }.toString())
            assertTrue(!plan.isError, plan.content)
            val token = plan.content.substringAfter("plan_id=").substringBefore('\n')
            val applied = archive.definitions.first { it.name == "archive_apply" }.executor.execute(
                buildJsonObject { put("plan_id", token) }.toString(),
            )
            assertTrue(!applied.isError, applied.content)
            onArchived()
            val undone = archive.undo(token)
            assertTrue(!undone.isError, undone.content)
        }

        fun journal(id: String) = File(directory(id), "events.jsonl")

        fun writeManifest(id: String, hidden: Boolean = false) {
            File(directory(id), "meeting.json").writeText(buildJsonObject {
                put("session", id)
                put("created", CREATED)
                put("status", STATUS)
                put("workspaceHidden", hidden)
            }.toString())
        }

        suspend fun seed(id: String) {
            val meetingId = "meeting-$id"
            db.sessionDao().insert(SessionEntity(id, null, "Synthetic session", null,
                createdAt = CREATED, updatedAt = CREATED, draftText = "Synthetic draft"))
            db.meetingDao().insert(MeetingEntity(meetingId, "Synthetic meeting", null,
                transcriptJson = transcript, status = STATUS, createdAt = CREATED))
            db.documentDao().insert(DocumentEntity(meetingId, null, "Synthetic document",
                "Independent document", CREATED, CREATED))
            seededSessions += id

            check(directory(id).mkdirs())
            writeManifest(id)
            journal(id).writeText(record("create", HEADER) + record("blank", " \t") + record(KEY, rendered.text, END))
            File(directory(id), "transcript.md").writeText("Stale render sentinel")

            val chunks = MeetingPendingChunks()
            val run = chunks.begin(id)
            val digest = MessageDigest.getInstance("SHA-256").digest(wav).joinToString("") { "%02x".format(it) }
            val chunk = MeetingPlaybackChunk(id, KEY, END, digest,
                listOf(MeetingPlaybackUtterance(0, utterance.startMs, utterance.endMs)), rendered.candidate)
            metadata.begin(run)
            metadata.publish(run) { chunk }
            metadata.end(run)
            assertEquals(listOf(chunk), metadata.entries(id))
        }

        suspend fun project(
            selectedId: String = "meeting-$SESSION",
            request: MeetingTranscriptRowProjection.Request = assertNotNull(projection.begin(page)),
        ): Snapshot? {
            val beforeFiles = fileState()
            val beforeRows = roomState()
            val result = files.projectTranscriptRows(selectedId, transcript, projection, request)
            assertEquals(beforeFiles, fileState(), "projection changed fixture files")
            assertEquals(beforeRows, roomState(), "projection changed fixture Room rows")
            return result
        }

        fun assertPlain(result: Snapshot?) {
            val snapshot = assertNotNull(result)
            assertEquals(transcript, snapshot.transcript)
            assertEquals(listOf(Block.Plain(transcript)), snapshot.blocks)
        }

        private fun fileState() = listOf(filesDir, metadataDir).flatMap { root ->
            root.walkTopDown().map { file ->
                val hash = if (file.isFile) MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList() else null
                file.path to (file.lastModified() to hash)
            }.toList()
        }.toMap()

        private suspend fun roomState() = Triple(
            seededSessions.map { db.sessionDao().byId(it) },
            db.meetingDao().observeAll().first().sortedBy { it.id },
            db.documentDao().observeAll().first().sortedBy { it.id },
        )

        private fun record(key: String, text: String, end: Long? = null) = buildJsonObject {
            put("key", key)
            put("text", text)
            if (end != null) {
                put("speech", true)
                put("endOffset", end)
            }
        }.toString() + "\n"
    }

    private companion object {
        const val SESSION = "mt9n-source"
        const val OTHER_SESSION = "mt9n-other"
        const val CREATED = 100L
        const val STATUS = "stopped"
        const val END = 1000L
        const val KEY = "pending-00000000000000-1.wav"
        const val HEADER = "# Synthetic transcript"
    }
}
