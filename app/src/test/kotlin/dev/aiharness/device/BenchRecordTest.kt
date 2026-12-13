package dev.aiharness.device

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BenchRecordTest {

    @Test
    fun `round trips through json`() {
        val record = BenchRecord(
            model = "Qwen3.5-2B-Q4_K_M.gguf",
            kind = "NPU",
            layers = 33,
            loadMs = 1200,
            tokPerSec = 14.06,
            tokens = 16,
            finish = "STOP",
            pssMb = 792,
            startupMs = 143,
            at = 1_700_000_000_000,
        )
        assertEquals(record, BenchRecord.fromJson(record.toJson()))
    }

    @Test
    fun `reads and writes a file`() {
        val dir = Files.createTempDirectory("bench").toFile()
        val file = BenchRecord.file(dir)
        val record = BenchRecord("m", "CPU", 0, 10, 1.5, 4, "STOP", 100, 90, 5)
        file.writeText(record.toJson())
        assertEquals(record, BenchRecord.read(file))
    }

    @Test
    fun `invalid json returns null`() {
        assertNull(BenchRecord.fromJson("not json"))
        assertNull(BenchRecord.fromJson("""{"kind":"NPU"}"""))
        assertNull(BenchRecord.read(java.io.File("does-not-exist.json")))
    }
}
