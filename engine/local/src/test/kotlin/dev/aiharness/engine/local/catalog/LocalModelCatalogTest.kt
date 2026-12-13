package dev.aiharness.engine.local.catalog

import dev.aiharness.engine.local.moe.MoeModelProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端侧模型目录的事实核对。
 *
 * 期望值来源（全部一手）：
 * - 主 LES 文件 1,662,732,800 B + SHA256：ModelScope API 快照
 *   references/_moe/apps-gguf-files.json；
 * - mmproj 1,119,575,840 B / MD5、experts 分片 346,030,080 B × 40、manifest 73,668 B、
 *   DSpark 424,570,592 B / MD5：iOS MiniCPMModelConst.swift；
 * - 1B 双文件 672,003,584 / 1,108,746,816 B：iOS MiniCPMV47_1BConst.downloadFiles；
 * - URL 模式：Android demo LlamaEngine.kt（HF resolve/main、MS resolve/master）。
 */
class LocalModelCatalogTest {

    private val les = LocalModelCatalog.MINICPM_V_4_7_35B_A3B_LES
    private val oneB = LocalModelCatalog.MINICPM_V_4_7_1B

    @Test
    fun les_fileCount() {
        // 主文件 + mmproj + manifest + 40 分片 = 43
        assertEquals(43, les.files.size)
        assertEquals(1, les.optionalFiles.size)
        assertEquals(40, les.files.count { it.localName.startsWith("experts/layer_") })
        assertEquals(1, les.files.count { it.localName == "experts/manifest.json" })
    }

    @Test
    fun les_shardNamesAreAsciiAndZeroPadded() {
        val shards = les.files.filter { it.localName.startsWith("experts/layer_") }
        shards.forEachIndexed { i, f ->
            val expected = "experts/layer_" + i.toString().padStart(3, '0') + ".bin"
            assertEquals(expected, f.localName)
            // 必须是 ASCII 数字：默认 locale 为阿拉伯语等时 %03d 会输出本地化数字
            assertTrue(f.localName.matches(Regex("experts/layer_[0-9]{3}\\.bin")))
            assertEquals(346_030_080L, f.bytes)
        }
        assertEquals("experts/layer_000.bin", shards.first().localName)
        assertEquals("experts/layer_039.bin", shards.last().localName)
    }

    @Test
    fun les_requiredBytes() {
        // 1,662,732,800 + 1,119,575,840 + 73,668 + 40×346,030,080
        assertEquals(16_623_585_508L, les.requiredBytes())
        assertEquals(17_048_156_100L, les.totalBytesWithOptional())
        assertEquals(40, LocalModelCatalog.EXPERT_LAYER_COUNT)
        assertEquals(346_030_080L, LocalModelCatalog.EXPERT_LAYER_BYTES)
        assertEquals(73_668L, LocalModelCatalog.EXPERT_MANIFEST_BYTES)
    }

    @Test
    fun les_mainFileHashes() {
        val main = les.files.first { it.localName.endsWith("-les.gguf") }
        assertEquals("MiniCPM-V-4_7-35B-A3B-mix_q3gud_im-les.gguf", main.localName)
        assertEquals(1_662_732_800L, main.bytes)
        assertEquals("a1e700ae07b0d46ccf06b3fc65da503ef3adaeaa149b741a3da04fb48d8f2f83", main.sha256)
        assertEquals(64, main.sha256!!.length)
    }

    @Test
    fun les_mmprojAndDspark() {
        val mm = les.files.first { it.localName == "mmproj-model-f16.gguf" }
        assertEquals(1_119_575_840L, mm.bytes)
        assertEquals("2a705dfc7184f504086f48bd109e27a2", mm.md5)

        val ds = les.optionalFiles.single()
        assertEquals("drafts/MiniCPMV47-35B-A3B-DSpark-Q8_0.gguf", ds.remotePath)
        assertEquals("MiniCPMV47-DSpark-Q8_0.gguf", ds.localName)
        assertEquals(424_570_592L, ds.bytes)
        assertEquals("5baaabfb8f7e8a2f87786b4c179ac513", ds.md5)
    }

    @Test
    fun les_urls() {
        val main = les.files.first()
        assertEquals(
            "https://huggingface.co/tc-mb/MiniCPM-V-Apps-gguf/resolve/main/" +
                "MiniCPM-V-4.7-35B-A3B/MiniCPM-V-4_7-35B-A3B-mix_q3gud_im-les.gguf",
            les.hfUrl(main),
        )
        assertEquals(
            "https://www.modelscope.cn/models/zerg13/MiniCPM-V-Apps-gguf/resolve/master/" +
                "MiniCPM-V-4.7-35B-A3B/MiniCPM-V-4_7-35B-A3B-mix_q3gud_im-les.gguf",
            les.msUrl(main),
        )
        val shard = les.files.first { it.localName == "experts/layer_007.bin" }
        assertEquals(
            "https://www.modelscope.cn/models/zerg13/MiniCPM-V-Apps-gguf/resolve/master/" +
                "MiniCPM-V-4.7-35B-A3B/experts/layer_007.bin",
            les.msUrl(shard),
        )
        // 远端路径与本地落盘名一一对应（去掉模型目录前缀）
        for (f in les.files) {
            assertTrue(f.remotePath.endsWith(f.localName))
            assertTrue(f.remotePath.startsWith("MiniCPM-V-4.7-35B-A3B/"))
        }
    }

    @Test
    fun les_metadata() {
        assertEquals("minicpm-v-4.7-35b-a3b-les", les.id)
        assertEquals(LocalBackend.OMNI, les.backend)
        assertEquals("MiniCPMV47", les.dirName)
        assertEquals(12, les.minRamGiB)
        assertEquals(4096, les.defaultNCtx)
        assertTrue(les.vision)
        assertTrue(les.isMoeSsd)
        assertEquals(MoeModelProfile.MINICPM_V_4_7_35B_A3B, les.moeProfile)
    }

    @Test
    fun oneB_isDenseAndSmaller() {
        assertEquals(2, oneB.files.size)
        assertEquals(1_780_750_400L, oneB.requiredBytes())
        assertEquals(1_780_750_400L, oneB.totalBytesWithOptional())
        assertEquals(LocalBackend.OFFICIAL, oneB.backend)
        assertEquals("MiniCPMV47_1B", oneB.dirName)
        assertEquals(4, oneB.minRamGiB)
        assertFalse(oneB.isMoeSsd)
        assertNull(oneB.moeProfile)
        assertEquals(672_003_584L, oneB.files[0].bytes)
        assertEquals(1_108_746_816L, oneB.files[1].bytes)
    }

    @Test
    fun oneB_mmprojIsNotThe35bOne() {
        // 两个视觉塔文件名相同但字节数不同，不可混用。
        val a = les.files.first { it.localName == "mmproj-model-f16.gguf" }
        val b = oneB.files.first { it.localName == "mmproj-model-f16.gguf" }
        assertEquals(a.localName, b.localName)
        assertTrue(a.bytes != b.bytes)
        assertTrue(les.dirName != oneB.dirName)
    }

    @Test
    fun catalogLookup() {
        assertEquals(2, LocalModelCatalog.entries.size)
        assertNotNull(LocalModelCatalog.byId("minicpm-v-4.7-35b-a3b-les"))
        assertNotNull(LocalModelCatalog.byId("minicpm-v-4.7-1b"))
        assertNull(LocalModelCatalog.byId("nope"))
        assertEquals(les, LocalModelCatalog.byId(les.id))
    }

    @Test
    fun noDuplicateLocalNamesWithinEntry() {
        for (e in LocalModelCatalog.entries) {
            val names = (e.files + e.optionalFiles).map { it.localName }
            assertEquals("重复落盘名：${e.id}", names.size, names.toSet().size)
            assertTrue(e.files.all { it.bytes > 0 })
        }
    }

    @Test
    fun les_expertsBytesMatchManifestGeometry() {
        // 目录里的分片尺寸必须与 manifest 的几何自洽：256 专家 × 1,351,680 B。
        val manifestBytesPerSlot = 1_351_680L
        assertEquals(
            LocalModelCatalog.EXPERT_LAYER_BYTES,
            256L * manifestBytesPerSlot,
        )
        assertEquals(
            les.files.filter { it.localName.startsWith("experts/layer_") }.sumOf { it.bytes },
            40L * 256L * manifestBytesPerSlot,
        )
    }
}