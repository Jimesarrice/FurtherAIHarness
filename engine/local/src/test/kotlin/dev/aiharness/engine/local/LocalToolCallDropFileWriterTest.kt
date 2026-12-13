package dev.aiharness.engine.local

import dev.aiharness.core.engine.FinishReason
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class LocalToolCallDropFileWriterTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun sample(raw: String) = DroppedCallSample(raw, DroppedCallReason.UNTERMINATED_AT_STOP,
        DroppedCallFormat.JSON, false, FinishReason.STOP, raw.length, false)

    @Test
    fun `writes UTF-8 header and exact body and never overwrites same-millisecond samples`() {
        val dir = File(temporaryFolder.root, "nested/diagnostics")
        val raw = " \r\n文😀\t "
        LocalToolCallDropFileWriter(dir) { 42 }.write(sample(raw), "model.gguf")
        val original = dir.listFiles()!!.single()
        val saved = original.readBytes()
        // A fresh writer is what the app uses after a process restart.
        LocalToolCallDropFileWriter(dir) { 42 }.write(sample("new"), "other.gguf")
        assertEquals(2, dir.listFiles()!!.size)
        assertTrue(saved.contentEquals(original.readBytes()))
        assertEquals("modelFileName=model.gguf\nreason=UNTERMINATED_AT_STOP\nformat=JSON\nexplicitCloseSeen=false\n" +
            "finishReason=STOP\ntotalCharLength=${raw.length}\ntruncated=false\n--- RAW TEXT ---\n$raw",
            original.readText(Charsets.UTF_8))
    }

    @Test
    fun `count rotation keeps the ten newest samples even with identical timestamps`() {
        val dir = temporaryFolder.root
        val writer = LocalToolCallDropFileWriter(dir) { 42 }
        repeat(14) { writer.write(sample("sample $it"), "model.gguf") }
        val files = dir.listFiles()!!
        assertEquals(10, files.size)
        assertEquals((4..13).map { "sample $it" }.toSet(),
            files.map { it.readText().substringAfter("--- RAW TEXT ---\n") }.toSet())
    }

    @Test
    fun `byte rotation removes the oldest files even below the count limit`() {
        val dir = temporaryFolder.root
        val oldest = File(dir, "drop-1-0.txt").apply { writeBytes(ByteArray(600 * 1024)) }
        val newer = File(dir, "drop-2-0.txt").apply { writeBytes(ByteArray(600 * 1024)) }
        val unrelated = File(dir, "other.txt").apply { writeText("unrelated") }
        LocalToolCallDropFileWriter(dir) { 3 }.write(sample("new"), "model.gguf")
        assertEquals(setOf(newer.name, "drop-3-0.txt", unrelated.name), dir.list()!!.toSet())
        assertTrue(!oldest.exists())
        assertTrue(dir.listFiles()!!.filter { it.name.startsWith("drop-") }.sumOf { it.length() } <= 1024 * 1024)
        assertEquals("unrelated", unrelated.readText())
    }
}
