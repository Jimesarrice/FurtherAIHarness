package dev.aiharness.device

import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.agent.SafeFileSystem
import java.io.File
import java.nio.file.Files
import kotlin.math.ceil
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IndexSearchBenchmarkDeviceTest {
    @Test(timeout = 60 * 60_000L)
    fun indexSearchBenchmark() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bench_index") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command),
        ).bufferedReader().use { it.readText() }
        val stayOnBefore = shell("dumpsys power").lineSequence()
            .filter { "mStayOn" in it }.joinToString("\n") { it.trim() }
        val stayOnSetting = shell("settings get global stay_on_while_plugged_in").trim()
        check(stayOnSetting == "null" || stayOnSetting.toIntOrNull() != null) { stayOnSetting }
        Log.i(TAG, "Power before benchmark: setting=$stayOnSetting, $stayOnBefore")
        try {
            shell("svc power stayon true")
            val launch = shell("am start -W -n com.ruijiewl.furtherharness.debug/dev.aiharness.MainActivity")
            check(launch.lineSequence().any { it.trim() == "Status: ok" }) { launch }
            runBenchmark(stayOnBefore)
        } finally {
            try {
                shell("svc power stayon false")
            } finally {
                if (stayOnSetting == "null") shell("settings delete global stay_on_while_plugged_in")
                else if (stayOnSetting != "0") shell("settings put global stay_on_while_plugged_in $stayOnSetting")
            }
        }
    }

    private fun runBenchmark(stayOnBefore: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val available = StatFs(context.cacheDir.absolutePath).availableBytes
        assumeTrue("Index benchmark requires 3 GB free on /data; available=$available bytes", available >= 3_000_000_000L)
        val power = context.getSystemService(PowerManager::class.java)
        fun thermalStatus(): Int? = if (Build.VERSION.SDK_INT >= 29) power?.currentThermalStatus else null
        val output = File(checkNotNull(context.getExternalFilesDir(null)), "index-search-benchmark-${System.currentTimeMillis()}.json")
        val rows = JSONArray()
        fun record(row: JSONObject) {
            rows.put(row)
            output.writeText(rows.toString(2) + "\n")
            Log.i(TAG, "BENCH $row")
        }
        record(JSONObject().put("kind", "run").put("output", output.absolutePath)
            .put("device", Build.MODEL).put("sdk", Build.VERSION.SDK_INT).put("freeBytes", available)
            .put("seed", SEED).put("warmups", 1).put("runs", RUNS).put("capBytes", CAP_BYTES)
            .put("stayOnBefore", stayOnBefore).put("thermalStatus", thermalStatus() ?: JSONObject.NULL))

        for (tier in listOf(2_000, LocalFileIndex.MAX_FILES)) {
            val fixture = Files.createTempDirectory(context.cacheDir.toPath(), "index-bench-").toFile()
            try {
                val indexContext = object : ContextWrapper(context) {
                    override fun getDatabasePath(name: String): File {
                        check(name == "file-index.db") { "Unexpected benchmark DB: $name" }
                        return File(fixture, "bench-index.db")
                    }

                    // The older SQLiteOpenHelper implementation delegates creation to Context.
                    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                        SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)

                    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                        SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
                }
                val root = File(fixture, "docs").apply { check(mkdir()) }.canonicalFile
                val fs = SafeFileSystem(root)
                val dbFile = indexContext.getDatabasePath("file-index.db").canonicalFile
                val corpus = generateCorpus(root, tier)
                record(corpus.put("kind", "corpus").put("tier", tier))

                LocalFileIndex(indexContext).use { index ->
                    val thermalBefore = thermalStatus()
                    val start = SystemClock.elapsedRealtimeNanos()
                    val build = index.buildWithParser(fs, root) { it.readText() }
                    val buildMs = elapsedMs(start)
                    assertTrue(build, build.contains("scanned=$tier updated=$tier unchanged=0 skipped=0 inaccessible=0 excluded=0 removed=0 limited=false truncated=0"))
                    val openedDb = File(index.readableDatabase.path)
                    assertTrue("Expected isolated DB $dbFile, opened $openedDb", Files.isSameFile(dbFile.toPath(), openedDb.toPath()))
                    val dbBytes = dbFile.length()
                    val journal = File(dbFile.path + "-journal").length()
                    val wal = File(dbFile.path + "-wal").length()
                    record(JSONObject().put("kind", "build").put("tier", tier).put("ms", buildMs)
                        .put("dbBytes", dbBytes).put("journalBytes", journal).put("walBytes", wal)
                        .put("dbTotalBytes", dbBytes + journal + wal)
                        .put("thermalBefore", thermalBefore ?: JSONObject.NULL)
                        .put("thermalAfter", thermalStatus() ?: JSONObject.NULL))
                }

                val cases = listOf(
                    Query("a", "budget", "\"budget*\"", tier, 100),
                    Query("b", "test", "\"test*\"", 0, planted(tier, ASCII_PERIOD), cold = true),
                    Query("c", "纪要", "\"纪要\"", 0, planted(tier, CHINESE_PERIOD)),
                    Query("d", "qzvxnonexistent", "\"qzvxnonexistent*\"", 0, 0, cold = true),
                    Query("e", "budget test", "\"budget*\" AND \"test*\"", 0, planted(tier, ASCII_PERIOD)),
                    Query("f", "报", "\"报\"", 0, 100),
                    Query("g", "archivekey", "\"archivekey*\"", 0, 1),
                )

                fun sample(index: LocalFileIndex, query: Query): Double {
                    val start = SystemClock.elapsedRealtimeNanos()
                    val result = index.search(fs, query.text)
                    val ms = elapsedMs(start)
                    val count = result.lineSequence().count { it.startsWith(root.path + File.separator) }
                    assertEquals(query.text, query.count, count)
                    return ms
                }

                // Fresh SQLite connection for each cold sample. No search has warmed the helper;
                // OS page cache is deliberately not dropped, and DB opening is not timed.
                val coldMs = cases.filter { it.cold }.associate { query ->
                    LocalFileIndex(indexContext).use { index ->
                        index.readableDatabase
                        val ms = sample(index, query)
                        record(JSONObject().put("kind", "cold").put("tier", tier).put("id", query.id)
                            .put("query", query.text).put("ms", ms).put("count", query.count)
                            .put("thermalStatus", thermalStatus() ?: JSONObject.NULL))
                        query.id to ms
                    }
                }

                LocalFileIndex(indexContext).use { index ->
                    val timings = cases.map { query ->
                        val thermal = thermalStatus()
                        sample(index, query) // one warm-up per query
                        val samples = List(RUNS) { sample(index, query) }
                        val sorted = samples.sorted()
                        val midpoint = (sorted[RUNS / 2 - 1] + sorted[RUNS / 2]) / 2
                        JSONObject().put("kind", "query").put("tier", tier).put("id", query.id)
                            .put("query", query.text).put("count", query.count)
                            .put("p50Ms", midpoint).put("p95Ms", sorted[ceil(0.95 * RUNS).toInt() - 1])
                            .put("maxMs", sorted.last()).put("coldMs", coldMs[query.id] ?: JSONObject.NULL)
                            .put("samplesMs", JSONArray(samples))
                            .put("thermalBefore", thermal ?: JSONObject.NULL)
                            .put("thermalAfter", thermalStatus() ?: JSONObject.NULL)
                    }
                    // Verify path classification with the actual FTS table after all timed samples.
                    for ((query, row) in cases.zip(timings)) {
                        val ftsHits = index.readableDatabase.rawQuery(
                            "SELECT COUNT(*) FROM content WHERE content MATCH ?", arrayOf(query.match),
                        ).use { cursor -> check(cursor.moveToFirst()); cursor.getInt(0) }
                        assertEquals("FTS hits for ${query.text}", query.ftsHits, ftsHits)
                        record(row.put("ftsHits", ftsHits).put("fallback", ftsHits < 100))
                    }
                    probeVariants(index.readableDatabase, tier, ::record)
                }
            } finally {
                check(fixture.deleteRecursively()) { "Could not delete temporary benchmark fixture: $fixture" }
            }
        }
    }

    private fun probeVariants(db: SQLiteDatabase, tier: Int, record: (JSONObject) -> Unit) {
        db.rawQuery("SELECT sqlite_version(), lower('Ä')", null).use { cursor ->
            check(cursor.moveToFirst())
            val folded = cursor.getString(1)
            record(JSONObject().put("kind", "sqlite").put("tier", tier)
                .put("version", cursor.getString(0)).put("lowerUpperAWithDiaeresis", folded)
                .put("unicodeLower", folded == "ä"))
        }
        val variants = linkedMapOf(
            "A" to "instr(lower(body), lower(?)) > 0",
            "B" to "body LIKE ? ESCAPE '\\'",
            "C" to "instr(body, ?) > 0",
        )
        for (terms in listOf(listOf("test"), listOf("纪要"), listOf("qzvxnonexistent"), listOf("budget", "test"))) {
            for ((variant, condition) in variants) {
                val sql = "SELECT COUNT(*) FROM content WHERE " + terms.joinToString(" AND ") { condition }
                val args = terms.map { term ->
                    if (variant == "B") "%${term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")}%" else term
                }.toTypedArray()
                fun count(): Int = db.rawQuery(sql, args).use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getInt(0)
                }
                val expected = count() // one warm-up
                val samples = List(5) {
                    val start = SystemClock.elapsedRealtimeNanos()
                    val actual = count()
                    elapsedMs(start).also { assertEquals(expected, actual) }
                }
                record(JSONObject().put("kind", "variant").put("tier", tier).put("variant", variant)
                    .put("query", terms.joinToString(" ")).put("count", expected)
                    .put("p50Ms", samples.sorted()[2]).put("samplesMs", JSONArray(samples)))
            }
        }
    }

    private data class Query(
        val id: String, val text: String, val match: String, val ftsHits: Int, val count: Int, val cold: Boolean = false,
    )

    private fun generateCorpus(root: File, tier: Int): JSONObject {
        val sizesRandom = Random(SEED)
        val textRandom = Random(SEED + 1)
        val ranges = listOf(2 * 1024..20 * 1024, 20 * 1024 + 1..200 * 1024, 200 * 1024 + 1..500 * 1024)
        val buckets = List(tier) { if (it < tier * 70 / 100) 0 else if (it < tier * 95 / 100) 1 else 2 }
            .shuffled(sizesRandom)
        val nominal = buckets.map { ranges[it].random(sizesRandom) }
        val nominalBytes = nominal.sumOf { it.toLong() }
        val scale = minOf(1.0, CAP_BYTES.toDouble() / nominalBytes)
        val sizes = nominal.map { (it * scale).toInt() }

        for ((i, bytes) in sizes.withIndex()) {
            check(!Thread.currentThread().isInterrupted) { "Corpus generation interrupted" }
            val name = if (i == 0) "document-$i-bluearchivekey.txt" else "document-$i.txt"
            File(root, name).outputStream().buffered().use { out ->
                val header = buildString {
                    append("Monthly budget review: 财务报告与审批安排。\n")
                    if (i % ASCII_PERIOD == 0) append("Checklist labels: jdtest integrationtest retestbench.\n")
                    if (i % CHINESE_PERIOD == 0) append("项目交接：请归档会议纪要并同步给采购团队。\n")
                }.toByteArray()
                out.write(header)
                var remaining = bytes - header.size
                while (remaining > 0) {
                    val (english, chinese) = OFFICE_LINES.random(textRandom)
                    val line = "$english $chinese Ref ${textRandom.nextInt(100_000)}; units ${textRandom.nextInt(1, 500)}.\n".toByteArray()
                    if (line.size > remaining) {
                        out.write(ByteArray(remaining) { 32 }) // do not split a UTF-8 character
                        break
                    }
                    out.write(line)
                    remaining -= line.size
                }
            }
        }

        val breakdown = JSONArray()
        for (bucket in ranges.indices) {
            val group = sizes.filterIndexed { i, _ -> buckets[i] == bucket }
            breakdown.put(JSONObject().put("files", group.size).put("nominalMinBytes", ranges[bucket].first)
                .put("nominalMaxBytes", ranges[bucket].last).put("minBytes", group.min()).put("maxBytes", group.max())
                .put("bytes", group.sumOf { it.toLong() }))
        }
        return JSONObject().put("files", tier).put("nominalBytes", nominalBytes).put("scale", scale)
            .put("corpusBytes", sizes.sumOf { it.toLong() }).put("buckets", breakdown)
    }

    private fun elapsedMs(start: Long): Double = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
    private fun planted(files: Int, period: Int): Int = (files - 1) / period + 1

    private companion object {
        const val TAG = "IndexSearchBench"
        const val SEED = 20261119
        const val CAP_BYTES = 400_000_000L
        const val RUNS = 10
        const val ASCII_PERIOD = 173
        const val CHINESE_PERIOD = 211
        val OFFICE_LINES = listOf(
            "Finance will reconcile invoices before month end." to "财务将在月底前核对发票。",
            "Please attach the supplier quote to the purchase request." to "请在采购申请中附上供应商报价。",
            "Operations moved the delivery window to Thursday morning." to "运营组将交付窗口调整为周四上午。",
            "The account owner will confirm renewal dates with the customer." to "客户负责人将确认续约日期。",
            "The quarterly forecast includes approved travel expenses." to "季度预测已计入获批的差旅费用。",
            "Track unresolved items in the weekly project handover." to "请在每周项目交接中追踪未完成事项。",
            "The branch office submitted the revised inventory report." to "分公司已提交修订后的库存报告。",
            "Reserve a room and send the agenda to all participants." to "请预订会议室并向参会人员发送议程。",
        )
    }
}
