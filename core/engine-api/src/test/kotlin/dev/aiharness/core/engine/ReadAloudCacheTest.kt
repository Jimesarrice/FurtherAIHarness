package dev.aiharness.core.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ReadAloudCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val now = 200_000_000L
    private val old = FileTime.fromMillis(now - 90_000_000L)
    private val fixture = byteArrayOf(1, 2, 3)

    private fun owned(root: File) = File(root, ReadAloudCache.DIRECTORY).apply { mkdir() }
    private fun audio(dir: File, name: String, bytes: ByteArray = fixture) = File(dir, name).apply {
        writeBytes(bytes)
        Files.setLastModifiedTime(toPath(), old)
    }
    private fun syntheticCache(root: File, beforeStage: (Path) -> Unit = {}) =
        ReadAloudCache(root, { path, _ -> path.fileName.toString() }, beforeStage)

    @Test fun `missing directory or file identity fails closed even on lease release`() {
        for (missingDirectory in listOf(false, true)) {
            val root = temp.newFolder()
            val cache = ReadAloudCache(root, { path, attrs ->
                if (attrs.isDirectory == missingDirectory) null else path.fileName.toString()
            }, {})
            val prior = audio(owned(root), "chat-tts-9.wav")
            val lease = cache.create(ReadAloudCache.Source.MEETING, "wav", fixture)
            lease.close()
            Files.setLastModifiedTime(lease.file.toPath(), old)
            val plan = cache.preview(now)
            assertTrue(plan.entries.isEmpty())
            assertEquals(ReadAloudCache.Result(0, 0, 0), cache.clear(plan))
            assertContentEquals(fixture, prior.readBytes())
            assertContentEquals(fixture, lease.file.readBytes())
        }
    }

    @Test fun `leases are visible across instances and close is idempotent`() {
        val root = temp.newFolder()
        val writer = syntheticCache(root)
        val cleaner = syntheticCache(root)
        val lease = writer.create(ReadAloudCache.Source.CHAT, "mp3", fixture)
        val other = audio(owned(root), "meeting-tts-10.wav")
        val plan = cleaner.preview(Long.MAX_VALUE)
        assertEquals(listOf(other.name), plan.entries.map { it.name })
        assertEquals(ReadAloudCache.Result(1, 3, 0), cleaner.clear(plan))
        assertContentEquals(fixture, lease.file.readBytes())
        lease.close()
        assertFalse(lease.file.exists())
        audio(lease.file.parentFile, lease.file.name)
        lease.close()
        assertContentEquals(fixture, lease.file.readBytes())
    }

    @Test fun `selected snapshot never touches legacy paths fresh files or unrelated data`() {
        val root = temp.newFolder()
        val dir = owned(root)
        val chat = audio(dir, "chat-tts-42.mp3")
        val meeting = audio(dir, "meeting-tts-43.wav", ByteArray(6))
        val oldPath = audio(root, chat.name)
        val attachment = audio(File(root, "chat-attachments").apply { mkdir() }, chat.name)
        val unrelated = audio(dir, "project.zip")
        val current = audio(dir, "chat-tts-44.wav").apply { Files.setLastModifiedTime(toPath(), FileTime.fromMillis(now)) }
        val directory = File(dir, "chat-tts-45.wav").apply { mkdir() }
        val cache = syntheticCache(root)
        val plan = cache.preview(now)
        assertEquals(listOf(meeting.name, chat.name), plan.entries.map { it.name })
        assertEquals(9L, plan.bytes)
        assertTrue(chat.exists())
        val single = cache.select(plan, plan.entries.last())
        assertEquals(ReadAloudCache.Result(1, 3, 0), cache.clear(single))
        assertFailsWith<IllegalArgumentException> { cache.clear(single) }
        assertFalse(chat.exists())
        assertTrue(listOf(meeting, oldPath, attachment, unrelated, current, directory).all(File::exists))
    }

    @Test fun `changed snapshot aborts whole batch and later additions survive`() {
        val root = temp.newFolder()
        val dir = owned(root)
        val original = audio(dir, "chat-tts-1.wav")
        val changed = audio(dir, "meeting-tts-2.mp3")
        val cache = syntheticCache(root)
        val stale = cache.preview(now)
        audio(dir, changed.name, ByteArray(4))
        assertEquals("CACHE_SNAPSHOT_CHANGED", assertFailsWith<IllegalStateException> { cache.clear(stale) }.message)
        assertContentEquals(fixture, original.readBytes())
        assertEquals(4L, changed.length())
        val approved = cache.preview(now)
        val added = audio(dir, "chat-tts-3.wav")
        assertEquals(ReadAloudCache.Result(2, 7, 0), cache.clear(approved))
        assertContentEquals(fixture, added.readBytes())
    }

    @Test fun `an identity exception never leaves a failed lease active or masks the primary failure`() {
        for (failBeforeWrite in listOf(true, false)) {
            val root = temp.newFolder()
            val primary = IOException("identity read failed")
            var reads = 0
            var failing = true
            val cache = ReadAloudCache(root, { path, attrs ->
                if (failing && attrs.isRegularFile) {
                    val i = ++reads
                    if (failBeforeWrite || i == 2) throw primary
                    if (i > 2) throw IOException("cleanup identity read failed")
                }
                path.fileName.toString()
            }, {})
            assertSame(primary, assertFailsWith<IOException> { cache.create(ReadAloudCache.Source.CHAT, "wav", fixture) })
            failing = false
            val file = owned(root).listFiles()!!.single()
            val plan = syntheticCache(root).preview(Long.MAX_VALUE)
            assertEquals(listOf(file.name), plan.entries.map { it.name })
            assertContentEquals(if (failBeforeWrite) byteArrayOf() else fixture, file.readBytes())
        }
    }

    @Test fun `replacement that wins just before the stage move is not deleted`() {
        val root = temp.newFolder()
        val quarantinedOriginal = File(root, "synthetic-original.wav")
        val approvedFile = audio(owned(root), "chat-tts-11.wav")
        val replacement = byteArrayOf(8, 6, 4, 2)
        val cache = syntheticCache(root) { path ->
            Files.move(path, quarantinedOriginal.toPath())
            audio(approvedFile.parentFile, approvedFile.name, replacement)
        }
        assertEquals(ReadAloudCache.Result(0, 0, 1), cache.clear(cache.preview(now)))
        assertContentEquals(replacement, approvedFile.readBytes())
        assertContentEquals(fixture, quarantinedOriginal.readBytes())
    }

    @Test fun `interrupted stage retries only its verified rollback without overwriting a conflict`() {
        for (moved in listOf(false, true)) {
            val root = temp.newFolder()
            val dir = owned(root)
            val original = audio(dir, "chat-tts-12.wav")
            val legacy = audio(File(dir, ".retiring-unbound").apply { mkdir() }, "chat-tts-99.wav")
            val cache = ReadAloudCache(root, { path, attrs ->
                if (moved && attrs.isRegularFile && path.parent.parent?.fileName.toString() == ".retirement-journal") {
                    throw IOException("cannot verify staged file")
                }
                path.fileName.toString()
            }, { if (!moved) throw IOException("cannot stage file") })
            assertEquals(ReadAloudCache.Result(0, 0, 1), cache.clear(cache.preview(now)))
            val journal = File(dir, ".retirement-journal")
            if (moved) {
                assertFalse(original.exists())
                val pending = journal.listFiles()!!.single()
                val staged = File(pending, original.name)
                assertContentEquals(fixture, staged.readBytes())
                audio(dir, original.name, byteArrayOf(9))
                val restarted = syntheticCache(root)
                restarted.recoverInterrupted()
                assertContentEquals(byteArrayOf(9), original.readBytes())
                assertContentEquals(fixture, staged.readBytes())
                assertTrue(original.delete())
                restarted.recoverInterrupted()
                assertContentEquals(fixture, original.readBytes())
                assertFalse(pending.exists())
            } else {
                assertTrue(journal.listFiles()!!.isEmpty())
                assertContentEquals(fixture, original.readBytes())
            }
            assertContentEquals(fixture, legacy.readBytes())
        }
    }
}
