package dev.aiharness.engine.local.moe

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * MoE-SSD 专家清单（experts/manifest.json）的解析与度量。
 *
 * 结构对实物核实（references/_moe/experts-manifest.json，
 * zerg13/MiniCPM-V-Apps-gguf 的 MiniCPM-V-4.7-35B-A3B/experts/，73,668 B）：
 * 120 条 entries = 40 层 × 3 族（gate/up/down），layout = layer_major_expert。
 *
 * bytesPerSlot 必须从 manifest 现算、不能硬编码：iOS 注释明确旧修订
 * down 族一半层 Q6_K(860160 B)、一半 Q4_K(589824 B)，只看 layer 0 会
 * 高估 ~15% 反推出偏小的 c。算法与 iOS bytesPerSlot(at:) 一致：
 * 每个路由族取**各层平均** bytes_per_expert，再对族求和。
 */
@Serializable
data class ExpertsManifest(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    val layout: String = "",
    @SerialName("generated_at") val generatedAt: String = "",
    val source: Source? = null,
    val model: ModelInfo,
    val entries: List<Entry> = emptyList(),
    @SerialName("experts_kind") val expertsKind: String = "",
) {
    @Serializable
    data class Source(
        @SerialName("model_files") val modelFiles: List<String> = emptyList(),
    )

    @Serializable
    data class ModelInfo(
        val arch: String = "",
        @SerialName("expert_count") val expertCount: Int = 0,
        @SerialName("expert_used_count") val expertUsedCount: Int = 0,
    )

    @Serializable
    data class Entry(
        val layer: Int,
        @SerialName("tensor_family") val tensorFamily: String,
        @SerialName("tensor_name") val tensorName: String = "",
        @SerialName("original_gguf_tensor_name") val originalGgufTensorName: String = "",
        @SerialName("quant_type") val quantType: String = "",
        @SerialName("block_size") val blockSize: Int = 0,
        val shape: List<Long> = emptyList(),
        @SerialName("exact_byte_length") val exactByteLength: Long = 0,
        @SerialName("bytes_per_expert") val bytesPerExpert: Long = 0,
        @SerialName("source_shard") val sourceShard: String = "",
        @SerialName("source_shard_index") val sourceShardIndex: Int = 0,
        @SerialName("source_offset") val sourceOffset: Long = 0,
        @SerialName("repacked_file") val repackedFile: String = "",
        @SerialName("repacked_offset") val repackedOffset: Long = 0,
        @SerialName("expert_stride") val expertStride: Long = 0,
    )

    /** 路由专家族（与 iOS bytesPerSlot(at:) 的 routed 集合一致）。 */
    val routedEntries: List<Entry>
        get() = entries.filter { it.tensorFamily in ROUTED_FAMILIES }

    /** MoE 层数 = 路由条目覆盖的不同 layer 数（当前修订 = 40）。 */
    fun moeLayerCount(): Int = routedEntries.map { it.layer }.distinct().size

    /**
     * 一个 expert slot（同一专家跨全部路由族）的字节数。
     * 逐族取各层平均再求和；无路由条目时返回 0。
     */
    fun bytesPerSlot(): Long {
        val perFamily = HashMap<String, Pair<Long, Long>>() // family -> (sum, n)
        for (e in routedEntries) {
            if (e.bytesPerExpert <= 0) continue
            val cur = perFamily[e.tensorFamily] ?: (0L to 0L)
            perFamily[e.tensorFamily] = (cur.first + e.bytesPerExpert) to (cur.second + 1)
        }
        var total = 0L
        for ((_, v) in perFamily) {
            if (v.second > 0) total += v.first / v.second
        }
        return total
    }

    /** 分片文件名集合（layer_000.bin …），供下载器与完整性校验用。 */
    fun shardFiles(): Set<String> = routedEntries.map { it.repackedFile }.toSortedSet()

    /**
     * 静态一致性检查（不读磁盘）：返回问题列表，空 = 通过。
     * 磁盘字节数校验由下载器/加载器另行执行（iOS expertsProblems() 的对应物）。
     */
    fun validate(): List<String> {
        val problems = mutableListOf<String>()
        if (schemaVersion != 1) problems += "不支持的 schema_version=$schemaVersion"
        if (layout != LAYOUT_LAYER_MAJOR_EXPERT) problems += "未知 layout=$layout（期望 $LAYOUT_LAYER_MAJOR_EXPERT）"
        if (expertsKind != EXPERTS_KIND_OMNI) problems += "未知 experts_kind=$expertsKind（期望 $EXPERTS_KIND_OMNI）"
        if (model.expertCount <= 0) problems += "expert_count 非法：${model.expertCount}"
        if (model.expertUsedCount <= 0 || model.expertUsedCount > model.expertCount) {
            problems += "expert_used_count 非法：${model.expertUsedCount}"
        }
        if (routedEntries.isEmpty()) problems += "没有路由专家条目"
        if (bytesPerSlot() <= 0) problems += "bytesPerSlot 算出非正值"
        // 每层的路由族集合应当一致（同一量化修订内）
        val familiesByLayer = routedEntries.groupBy { it.layer }
            .mapValues { (_, es) -> es.map { it.tensorFamily }.toSortedSet() }
        val distinct = familiesByLayer.values.distinct()
        if (distinct.size > 1) problems += "各层路由族不一致：$distinct"
        return problems
    }

    companion object {
        val ROUTED_FAMILIES: Set<String> = setOf(
            "ffn_gate_exps", "ffn_up_exps", "ffn_down_exps", "ffn_gate_up_exps",
        )
        const val LAYOUT_LAYER_MAJOR_EXPERT = "layer_major_expert"
        const val EXPERTS_KIND_OMNI = "omni_moe_gguf"
        const val MANIFEST_FILE_NAME = "manifest.json"

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        fun parse(text: String): ExpertsManifest = json.decodeFromString(serializer(), text)
    }
}