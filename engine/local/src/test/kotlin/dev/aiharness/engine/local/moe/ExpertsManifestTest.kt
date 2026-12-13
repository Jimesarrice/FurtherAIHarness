package dev.aiharness.engine.local.moe

import dev.aiharness.engine.local.TestResources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * experts/manifest.json 解析与度量。
 *
 * 主用例跑**实物**（references/_moe/experts-manifest.json 的副本，73,668 B，
 * 来自 zerg13/MiniCPM-V-Apps-gguf 的 MiniCPM-V-4.7-35B-A3B/experts/）。
 * 另用合成清单覆盖 iOS 注释里点名的坑：down 族逐层量化不同，
 * 只看 layer 0 会高估 bytesPerSlot → 反推出偏小的 c。
 */
class ExpertsManifestTest {

    private val real by lazy { ExpertsManifest.parse(TestResources.readFixture("experts-manifest.json")) }

    @Test
    fun realManifest_shape() {
        assertEquals(1, real.schemaVersion)
        assertEquals("layer_major_expert", real.layout)
        assertEquals("omni_moe_gguf", real.expertsKind)
        assertEquals("qwen35moe", real.model.arch)
        assertEquals(256, real.model.expertCount)
        assertEquals(8, real.model.expertUsedCount)
        assertEquals(120, real.entries.size)
        assertEquals(120, real.routedEntries.size)
    }

    @Test
    fun realManifest_layersAndShards() {
        assertEquals(40, real.moeLayerCount())
        assertEquals(40, real.shardFiles().size)
        assertEquals("layer_000.bin", real.shardFiles().first())
        assertEquals("layer_039.bin", real.shardFiles().last())
        // 每层恰好 3 个路由族
        val byLayer = real.routedEntries.groupBy { it.layer }
        assertEquals(40, byLayer.size)
        byLayer.forEach { (layer, es) ->
            assertEquals("layer $layer", 3, es.size)
            assertEquals(
                setOf("ffn_gate_exps", "ffn_up_exps", "ffn_down_exps"),
                es.map { it.tensorFamily }.toSet(),
            )
        }
    }

    @Test
    fun realManifest_bytesPerSlot() {
        // 当前修订三族全 Q3_K，各 450,560 B → 1,351,680 B/slot。
        assertEquals(1_351_680L, real.bytesPerSlot())
        assertTrue(real.routedEntries.all { it.bytesPerExpert == 450_560L })
        assertTrue(real.routedEntries.all { it.quantType == "Q3_K" })
        assertTrue(real.routedEntries.all { it.expertStride == 1_351_680L })
        // 与分片实物尺寸自洽：40 层 × 256 专家 × 1,351,680 B = 13,841,203,200
        // 每层 256 × 1,351,680 = 346,030,080 = iOS expertLayerBytes
        assertEquals(346_030_080L, 256L * real.bytesPerSlot())
    }

    @Test
    fun realManifest_validateClean() {
        assertEquals(emptyList<String>(), real.validate())
    }

    @Test
    fun realManifest_entryFields() {
        val e = real.entries.first()
        assertEquals(0, e.layer)
        assertEquals("ffn_gate_exps", e.tensorFamily)
        assertEquals("blk.0.ffn_gate_exps.weight", e.tensorName)
        assertEquals(256, e.blockSize)
        assertEquals(listOf(2048L, 512L, 256L), e.shape)
        assertEquals(115_343_360L, e.exactByteLength)
        assertEquals("layer_000.bin", e.repackedFile)
        assertEquals(0L, e.repackedOffset)
        // exact_byte_length = bytes_per_expert × expert_count
        assertEquals(e.exactByteLength, e.bytesPerExpert * real.model.expertCount)
    }

    /** 合成：down 族一半层 Q6_K(860160)、一半 Q4_K(589824)，gate/up 全 450560。 */
    private fun mixedQuantManifest(layers: Int = 40): String {
        val sb = StringBuilder()
        sb.append("""{"schema_version":1,"layout":"layer_major_expert","experts_kind":"omni_moe_gguf",""")
        sb.append(""""model":{"arch":"qwen35moe","expert_count":256,"expert_used_count":8},"entries":[""")
        var first = true
        for (l in 0 until layers) {
            for (fam in listOf("ffn_gate_exps", "ffn_up_exps", "ffn_down_exps")) {
                val bpe = when {
                    fam != "ffn_down_exps" -> 450_560L
                    l < layers / 2 -> 860_160L
                    else -> 589_824L
                }
                if (!first) sb.append(',')
                first = false
                sb.append("""{"layer":$l,"tensor_family":"$fam","bytes_per_expert":$bpe,""")
                sb.append(""""repacked_file":"layer_${l.toString().padStart(3, '0')}.bin"}""")
            }
        }
        sb.append("]}")
        return sb.toString()
    }

    @Test
    fun mixedQuant_averagesPerFamilyNotLayerZero() {
        val m = ExpertsManifest.parse(mixedQuantManifest())
        // down 族平均 = (860160×20 + 589824×20)/40 = 724,992
        val expected = 450_560L + 450_560L + 724_992L
        assertEquals(expected, m.bytesPerSlot())
        // 只看 layer 0 会得到 450560×2 + 860160 = 1,761,280（高估 ~15%）
        val layerZeroOnly = m.routedEntries.filter { it.layer == 0 }.sumOf { it.bytesPerExpert }
        assertEquals(1_761_280L, layerZeroOnly)
        assertTrue(layerZeroOnly > m.bytesPerSlot())
        assertEquals(emptyList<String>(), m.validate())
    }

    @Test
    fun nonRoutedFamiliesAreIgnored() {
        val text = """
            {"schema_version":1,"layout":"layer_major_expert","experts_kind":"omni_moe_gguf",
             "model":{"arch":"qwen35moe","expert_count":256,"expert_used_count":8},
             "entries":[
               {"layer":0,"tensor_family":"ffn_gate_exps","bytes_per_expert":100},
               {"layer":0,"tensor_family":"ffn_gate_inp","bytes_per_expert":999999},
               {"layer":0,"tensor_family":"ffn_down_exps","bytes_per_expert":200}
             ]}
        """.trimIndent()
        val m = ExpertsManifest.parse(text)
        assertEquals(2, m.routedEntries.size)
        assertEquals(300L, m.bytesPerSlot())
        assertEquals(1, m.moeLayerCount())
    }

    @Test
    fun gateUpFusedFamilyIsRouted() {
        assertTrue("ffn_gate_up_exps" in ExpertsManifest.ROUTED_FAMILIES)
        val text = """
            {"schema_version":1,"layout":"layer_major_expert","experts_kind":"omni_moe_gguf",
             "model":{"arch":"x","expert_count":8,"expert_used_count":2},
             "entries":[{"layer":0,"tensor_family":"ffn_gate_up_exps","bytes_per_expert":77}]}
        """.trimIndent()
        assertEquals(77L, ExpertsManifest.parse(text).bytesPerSlot())
    }

    @Test
    fun validate_catchesBadMetadata() {
        val bad = ExpertsManifest.parse(
            """
            {"schema_version":2,"layout":"expert_major","experts_kind":"other",
             "model":{"arch":"x","expert_count":0,"expert_used_count":9},"entries":[]}
            """.trimIndent()
        )
        val problems = bad.validate()
        assertTrue(problems.any { it.contains("schema_version") })
        assertTrue(problems.any { it.contains("layout") })
        assertTrue(problems.any { it.contains("experts_kind") })
        assertTrue(problems.any { it.contains("expert_count") })
        assertTrue(problems.any { it.contains("expert_used_count") })
        assertTrue(problems.any { it.contains("路由专家条目") })
        assertEquals(0L, bad.bytesPerSlot())
    }

    @Test
    fun validate_catchesInconsistentFamiliesAcrossLayers() {
        val text = """
            {"schema_version":1,"layout":"layer_major_expert","experts_kind":"omni_moe_gguf",
             "model":{"arch":"x","expert_count":8,"expert_used_count":2},
             "entries":[
               {"layer":0,"tensor_family":"ffn_gate_exps","bytes_per_expert":10},
               {"layer":0,"tensor_family":"ffn_up_exps","bytes_per_expert":10},
               {"layer":1,"tensor_family":"ffn_gate_exps","bytes_per_expert":10}
             ]}
        """.trimIndent()
        val problems = ExpertsManifest.parse(text).validate()
        assertTrue(problems.any { it.contains("各层路由族不一致") })
    }

    @Test
    fun zeroByteEntriesAreSkipped() {
        val text = """
            {"schema_version":1,"layout":"layer_major_expert","experts_kind":"omni_moe_gguf",
             "model":{"arch":"x","expert_count":8,"expert_used_count":2},
             "entries":[
               {"layer":0,"tensor_family":"ffn_gate_exps","bytes_per_expert":10},
               {"layer":1,"tensor_family":"ffn_gate_exps","bytes_per_expert":0}
             ]}
        """.trimIndent()
        assertEquals(10L, ExpertsManifest.parse(text).bytesPerSlot())
    }

    @Test
    fun unknownKeysAreTolerated() {
        val text = """
            {"schema_version":1,"layout":"layer_major_expert","experts_kind":"omni_moe_gguf",
             "future_field":{"a":1},
             "model":{"arch":"x","expert_count":8,"expert_used_count":2,"new_meta":"y"},
             "entries":[{"layer":0,"tensor_family":"ffn_gate_exps","bytes_per_expert":5,"extra":true}]}
        """.trimIndent()
        assertEquals(5L, ExpertsManifest.parse(text).bytesPerSlot())
    }
}