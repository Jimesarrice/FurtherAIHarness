package dev.aiharness.engine.local.moe

import dev.aiharness.engine.local.TestResources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 预热表选择/截断/物化。
 *
 * 资产是 scripts/extract-prewarm-tables.mjs 从一手 MBPrewarmTable.h 提取的**实物**，
 * 测试直接读同一份文件（不另造 fixture），这样「资产 ↔ 代码」永远对得上。
 *
 * 一手核实：头文件与 MBMtmd.mm 的 mb_prewarm_table_for_tag 都只有 19 张表，
 * 均匀表 u* 只到 64（**没有 u96**）。
 */
class PrewarmTablesTest {

    private val assetDir = TestResources.asset("prewarm")

    private val source = PrewarmTables.TableSource { tag ->
        val f = File(assetDir, "$tag.txt")
        if (f.isFile) f.readText(Charsets.UTF_8) else null
    }

    private val expectedTags = listOf(
        "w8", "w16", "w32", "w48", "w64", "w96",
        "u8", "u16", "u32", "u48", "u64",
        "k4t1", "k4t2", "k4t3", "k4t4",
        "k4b1", "k4b2", "k4b3", "k4b4",
    )

    // ── 资产完整性 ─────────────────────────────────────────────────────────

    @Test
    fun assets_areExactly19Tables() {
        assertTrue("资产目录不存在：$assetDir", assetDir.isDirectory)
        val got = assetDir.listFiles()!!.map { it.name }.sorted()
        assertEquals(expectedTags.map { "$it.txt" }.sorted(), got)
        assertNull("u96 不存在（一手核实）", File(assetDir, "u96.txt").let { if (it.isFile) it else null })
    }

    @Test
    fun assets_everyTableHas40RowsOfValidIds() {
        for (tag in expectedTags) {
            val text = TestResources.readAsset("prewarm/$tag.txt")
            val rows = text.lines().filter { it.isNotBlank() && !it.trim().startsWith("#") }
            assertEquals("$tag 行数", 40, rows.size)
            val want = when {
                tag.startsWith("k4") -> 96
                else -> tag.drop(1).toInt()
            }
            rows.forEachIndexed { i, line ->
                val ids = line.split(',').filter { it.isNotEmpty() }
                assertEquals("$tag 第 $i 行 id 数", want, ids.size)
                assertTrue("$tag 第 $i 行 id 越界", ids.all { it.toInt() in 0..255 })
                assertEquals("$tag 第 $i 行有重复", ids.size, ids.toSet().size)
            }
        }
    }

    @Test
    fun assets_weightedTablesArePrefixNested() {
        // 加权表是「按常用度降序」的排名，w16 的前 8 个应当与 w8 完全一致。
        val ladder = listOf(8, 16, 32, 48, 64, 96)
        for (i in 1 until ladder.size) {
            val small = dataRows("w${ladder[i - 1]}")
            val big = dataRows("w${ladder[i]}")
            for (l in 0 until 40) {
                assertEquals(
                    "w${ladder[i]} 第 $l 行前缀应等于 w${ladder[i - 1]}",
                    small[l], big[l].take(small[l].size),
                )
            }
        }
    }

    private fun dataRows(tag: String): List<List<Int>> =
        TestResources.readAsset("prewarm/$tag.txt").lines()
            .filter { it.isNotBlank() && !it.trim().startsWith("#") }
            .map { line -> line.split(',').filter { it.isNotEmpty() }.map { it.toInt() } }

    // ── tagFor ─────────────────────────────────────────────────────────────

    @Test
    fun tagFor_weighted() {
        assertEquals("w8", PrewarmTables.tagFor(0, 8))
        assertEquals("w32", PrewarmTables.tagFor(0, 32))
        assertEquals("w96", PrewarmTables.tagFor(0, 96))
        assertNull(PrewarmTables.tagFor(0, 0))
        assertNull(PrewarmTables.tagFor(0, -1))
        assertNull("非阶梯档位没有对应加权表", PrewarmTables.tagFor(0, 40))
    }

    @Test
    fun tagFor_cluster() {
        assertEquals("k4t1", PrewarmTables.tagFor(1, 32))
        assertEquals("k4t4", PrewarmTables.tagFor(4, 8))
        assertEquals("k4b1", PrewarmTables.tagFor(5, 32))
        assertEquals("k4b4", PrewarmTables.tagFor(8, 96))
        assertNull(PrewarmTables.tagFor(9, 32))
        assertNull(PrewarmTables.tagFor(-1, 32))
        assertNull(PrewarmTables.tagFor(1, 0))
    }

    @Test
    fun tagFor_everyProducedTagHasAsset() {
        for (id in 0..8) {
            for (level in listOf(8, 16, 32, 48, 64, 96)) {
                val tag = PrewarmTables.tagFor(id, level) ?: continue
                assertNotNull("tag=$tag 缺资产", source.read(tag))
            }
        }
    }

    // ── tableMaxRows / clampToWindow ───────────────────────────────────────

    @Test
    fun tableMaxRows() {
        assertEquals(32, PrewarmTables.tableMaxRows(0, 32))
        assertEquals(96, PrewarmTables.tableMaxRows(0, 96))
        assertEquals(96, PrewarmTables.tableMaxRows(1, 8))
        assertEquals(96, PrewarmTables.tableMaxRows(8, 96))
        assertEquals(0, PrewarmTables.tableMaxRows(0, 40))
        assertEquals(0, PrewarmTables.tableMaxRows(9, 32))
        assertEquals(0, PrewarmTables.tableMaxRows(0, 0))
    }

    @Test
    fun clampToWindow_matchesIosLadder() {
        // iOS clamp_prewarm_to_window：取 ≤ min(表大小, 窗口) 的最大合法档位。
        assertEquals(32, PrewarmTables.clampToWindow(96, 32))
        assertEquals(32, PrewarmTables.clampToWindow(96, 40)) // c=40 不是档位 → 退 32
        assertEquals(48, PrewarmTables.clampToWindow(96, 48))
        assertEquals(96, PrewarmTables.clampToWindow(96, 128))
        assertEquals(8, PrewarmTables.clampToWindow(96, 8))
        assertEquals(0, PrewarmTables.clampToWindow(96, 4))
        assertEquals(0, PrewarmTables.clampToWindow(96, 0))
        assertEquals(0, PrewarmTables.clampToWindow(0, 48))
        assertEquals(32, PrewarmTables.clampToWindow(32, 48))
        assertEquals(16, PrewarmTables.clampToWindow(32, 24))
    }

    // ── truncate ───────────────────────────────────────────────────────────

    @Test
    fun truncate_keepsCommentsVerbatim() {
        // iOS mb_fwrite_prewarm_truncated 的 '#' 分支是整行照写。
        val src = "# 注释\n1,2,3,4\n5,6,7,8\n"
        assertEquals("# 注释\n1,2\n5,6\n", PrewarmTables.truncate(src, 2))
    }

    @Test
    fun truncate_cutsAtKeepIds() {
        assertEquals("1,2,3\n", PrewarmTables.truncate("1,2,3,4,5\n", 3))
        // 行内 id 不足 keep → 整行保留
        assertEquals("1,2\n", PrewarmTables.truncate("1,2\n", 8))
        assertEquals("", PrewarmTables.truncate("1,2\n", 0))
        assertEquals("", PrewarmTables.truncate("1,2\n", -1))
    }

    @Test
    fun truncate_acceptsWhitespaceSeparators() {
        assertEquals("1,2\n3,4\n", PrewarmTables.truncate("1 2 9\n3\t4\t9\n", 2))
    }

    @Test
    fun truncate_skipsBlankLinesAndAlwaysEndsWithNewline() {
        val out = PrewarmTables.truncate("\n\n1,2,3\n\n4,5,6\n\n", 2)
        assertEquals("1,2\n4,5\n", out)
        assertTrue(out.endsWith("\n"))
    }

    @Test
    fun truncate_realClusterTableTo32() {
        val full = dataRows("k4t1")
        val out = PrewarmTables.truncate(TestResources.readAsset("prewarm/k4t1.txt"), 32)
        val rows = out.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(40, rows.size)
        rows.forEachIndexed { i, line ->
            val ids = line.split(',').map { it.toInt() }
            assertEquals(32, ids.size)
            assertEquals(full[i].take(32), ids)
        }
        // 注释行仍在（引擎会跳过它）
        assertTrue(out.lines().any { it.startsWith("#") })
    }

    // ── materialize ────────────────────────────────────────────────────────

    @Test
    fun materialize_clusterTableTruncatedToWindow() {
        var writtenName: String? = null
        var writtenContent: String? = null
        val path = PrewarmTables.materialize(
            tableId = 1, level = 32, cacheWindowC = 24,
            source = source,
            write = { name, content -> writtenName = name; writtenContent = content; "/tmp/$name" },
        )
        assertEquals("/tmp/moe_prewarm_k4t1.txt", path)
        assertEquals("moe_prewarm_k4t1.txt", writtenName)
        val rows = writtenContent!!.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(40, rows.size)
        // c=24 → 阶梯退到 16（不是 24）
        assertTrue(rows.all { it.split(',').size == 16 })
    }

    @Test
    fun materialize_weightedTableUsesLevelItself() {
        var content: String? = null
        val path = PrewarmTables.materialize(0, 32, 48, source) { n, c -> content = c; "/tmp/$n" }
        assertEquals("/tmp/moe_prewarm_w32.txt", path)
        val rows = content!!.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(40, rows.size)
        assertTrue(rows.all { it.split(',').size == 32 })
    }

    @Test
    fun materialize_offCases() {
        val write = { n: String, _: String -> "/tmp/$n" }
        assertNull(PrewarmTables.materialize(1, 0, 48, source, write))
        assertNull(PrewarmTables.materialize(1, 32, 0, source, write))
        assertNull(PrewarmTables.materialize(1, 32, 4, source, write)) // 窗口装不下最小档
        assertNull(PrewarmTables.materialize(9, 32, 48, source, write)) // 非法表 id
        assertNull(PrewarmTables.materialize(0, 40, 48, source, write)) // 非阶梯档位
        assertNull(PrewarmTables.materialize(1, 32, 48, { null }, write)) // 表缺失
    }

    @Test
    fun materialize_writeFailurePropagatesNull() {
        assertNull(PrewarmTables.materialize(1, 32, 48, source) { _, _ -> null })
    }

    @Test
    fun materialize_missingAssetReturnsNull() {
        val empty = PrewarmTables.TableSource { null }
        assertNull(PrewarmTables.materialize(1, 32, 48, empty) { n, _ -> "/tmp/$n" })
    }

    @Test
    fun materialize_emptyTableReturnsNull() {
        val blank = PrewarmTables.TableSource { "# 只有注释\n" }
        assertNull(PrewarmTables.materialize(1, 32, 48, blank) { n, _ -> "/tmp/$n" })
    }

    @Test
    fun materialize_iosDefaultPath_k4t1_at48() {
        // iOS 现固定 tableId=1、默认档 32；12GB 机 c=48 → 表 96 截到 48。
        var content: String? = null
        val path = PrewarmTables.materialize(1, 32, 48, source) { n, c -> content = c; "/tmp/$n" }
        assertNotNull(path)
        val rows = content!!.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(40, rows.size)
        assertTrue(rows.all { it.split(',').size == 48 })
    }
}