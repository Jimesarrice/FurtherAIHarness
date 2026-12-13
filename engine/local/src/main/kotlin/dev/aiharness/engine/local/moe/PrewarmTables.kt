package dev.aiharness.engine.local.moe

/**
 * 专家缓存预热表的选择与截断（纯函数）。
 *
 * 引擎侧 LLAMA_MOE_PREWARM 收的是**表文件路径**：每行一层（行号=模型层号），
 * 逗号/空白分隔专家 id，# 起注释（llama-moe-slot.cpp prewarm_init 核实）。
 *
 * iOS 桥把烘焙表（MBPrewarmTable.h）按窗口 c 截断后写盘再喂引擎；
 * 本项目把同一批表提取为 assets/prewarm/<tag>.txt（scripts/extract-prewarm-tables.mjs
 * 从一手 MBPrewarmTable.h 机械转换）。**实物 19 张**（已逐条核对头文件与
 * MBMtmd.mm 的 mb_prewarm_table_for_tag）：
 *   w8/w16/w32/w48/w64/w96（加权，6 张）
 *   u8/u16/u32/u48/u64（均匀，5 张 —— **没有 u96**）
 *   k4t1..k4t4 / k4b1..k4b4（K=4 聚类，8 张，每层 96 条）
 *
 * 表 id 映射（MBMtmd.mm apply_moe_prewarm_env 核实）：
 *   0     = 默认加权表，tag = w<level>（档位即表大小）
 *   1..4  = K4-total 聚类表 k4t1..k4t4（96 条/层，截到生效档位）
 *   5..8  = K4-bottleneck 聚类表 k4b1..k4b4（同上）
 * u* 均匀表在 iOS 里只作为 A/B 素材存在，设置页路径选不到；本项目同样不暴露，
 * 但资产保留，便于后续做中文场景的命中率对比（09 分册 §8）。
 * 聚类表来自官方 12 个 showcase case 的聚类；中文场景适配待实测。
 */
object PrewarmTables {

    /** 合法档位阶梯（与 iOS clamp_prewarm_to_window 的 kLevels 一致）。 */
    val LEVELS: List<Int> = listOf(8, 16, 32, 48, 64, 96)

    /** 聚类表每层条数（k4t1..k4t4 与 k4b1..k4b4 固定 96）。 */
    const val CLUSTER_TABLE_ROWS = 96

    /** 表 id + 档位 → 资产 tag；非法返回 null。 */
    fun tagFor(tableId: Int, level: Int, levels: List<Int> = LEVELS): String? {
        if (level <= 0) return null
        return when {
            tableId == 0 -> if (level in levels) "w$level" else null
            tableId in 1..4 -> "k4t$tableId"
            tableId in 5..8 -> "k4b${tableId - 4}"
            else -> null
        }
    }

    /**
     * 表的原始大小（条/层）：加权表 = 档位本身；聚类表 = 96。
     * 非法 tableId 返回 0。
     */
    fun tableMaxRows(tableId: Int, level: Int): Int = when {
        level <= 0 -> 0
        tableId == 0 -> if (level in LEVELS) level else 0
        tableId in 1..8 -> CLUSTER_TABLE_ROWS
        else -> 0
    }

    /**
     * 生效档位 = 不超过 min(表大小, 窗口 c) 的**最大合法档位**
     * （iOS clamp_prewarm_to_window 逐字移植）。
     *
     * 为什么不是直接 min：预热写进的是缓存区（引擎 cache_only=true，容量 = c），
     * 表比 c 大就会在认领阶段自我淘汰（LRU 抖动）、白读 I/O；而档位阶梯之外的
     * 条数（例如 c=40 时截 40 条）不是官方验证过的组合，取阶梯内的 32 更稳。
     * 返回 0 = 预热关闭。
     */
    fun clampToWindow(tableMax: Int, cacheWindowC: Int, levels: List<Int> = LEVELS): Int {
        if (tableMax <= 0 || cacheWindowC <= 0) return 0
        if (tableMax <= cacheWindowC) return tableMax
        var best = 0
        for (l in levels) {
            if (l <= cacheWindowC && l <= tableMax) best = l
        }
        return best
    }

    /**
     * 按 iOS mb_fwrite_prewarm_truncated 的语义截断：
     * - `#` 注释行**原样保留**（iOS 的 `p[0] != '#'` 分支就是整行照写）；
     * - 数据行只保留前 [keep] 个 id，统一用逗号连接（引擎逗号/空白都收）；
     * - 每行以 \n 结束，不额外追加空行。
     *
     * keep ≤ 0 返回空串：这是本项目的防御性约定（= 预热关闭），
     * 与 iOS 不同 —— iOS 的 keep<=0 表示「原样写出」，但它的调用方
     * apply_moe_prewarm_env 在 eff<=0 时已经提前返回，永远不会走到那一步。
     */
    fun truncate(tableText: String, keep: Int): String {
        if (keep <= 0) return ""
        val out = StringBuilder()
        for (rawLine in tableText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                out.append(line).append('\n')
                continue
            }
            val ids = line.split(',', ' ', '\t').filter { it.isNotEmpty() }
            if (ids.isEmpty()) continue
            out.append(ids.take(keep).joinToString(",")).append('\n')
        }
        return out.toString()
    }

    /** 表数据源（Android 侧读 assets，JVM 测试读文件）。 */
    fun interface TableSource {
        /** 返回 tag 对应的表全文；不存在返回 null。 */
        fun read(tag: String): String?
    }

    /**
     * 物化预热表：选表 → 按窗口夹档位 → 截断 → 交给写盘回调，返回应设给
     * LLAMA_MOE_PREWARM 的路径；任何一步不满足返回 null（= 预热关闭）。
     *
     * @param cacheWindowC 生效窗口 c（表不得超过 c）。
     * @param write 落盘回调 (文件名, 内容) -> 绝对路径；失败返回 null。
     */
    fun materialize(
        tableId: Int,
        level: Int,
        cacheWindowC: Int,
        source: TableSource,
        write: (fileName: String, content: String) -> String?,
    ): String? {
        if (level <= 0 || cacheWindowC <= 0) return null
        val tag = tagFor(tableId, level) ?: return null
        val eff = clampToWindow(tableMaxRows(tableId, level), cacheWindowC)
        if (eff <= 0) return null
        val text = source.read(tag) ?: return null
        val truncated = truncate(text, eff)
        // 只有注释/空行的表等于没有数据：别把这种文件喂给引擎（白设一个 env）。
        val hasData = truncated.lineSequence().any { it.isNotBlank() && !it.trim().startsWith("#") }
        if (!hasData) return null
        return write("moe_prewarm_$tag.txt", truncated)
    }
}