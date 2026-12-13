package dev.aiharness.engine.local.moe

import dev.aiharness.engine.local.DeviceTier
import kotlin.math.roundToLong

/**
 * MoE-SSD 内存预算规划器 —— iOS MiniCPMModelConst.swift 预算算法的纯 Kotlin 移植。
 *
 * 一手依据（09 分册 §4.3）：
 * - maxCFromBudget()：headroom = min(可用, ceiling−足迹)；budget = headroom−reserve；
 *   totalSlots = budget/(bytesPerSlot×层数)；c = totalSlots − K（预读槽）。
 *   预算覆盖 (c+K)：引擎的 DECODE_WINDOW 只表示缓存区 c，预读区 K 由引擎另加。
 * - decodeWindow()：用户请求值先过 clamp，再过预算闸；闸不可用时退设备默认档。
 * - clampCacheWindowC()：<step/2 → 0（关）；按 step 取整；夹在 [启用下限, 设备上限]。
 * - reserve = 2400 + max(0, round(n_ctx×20KiB/MiB) − 40) + 600(DSpark) + 1600(no-mmap)。
 *
 * 全部纯函数：不碰 Android API、不读磁盘，JVM 可直接单测。
 */
object MoeMemoryPlanner {

    /** 设备内存快照（字节）。availableBytes ≤ 0 表示探针不可用（iOS 同语义）。 */
    data class DeviceMemorySnapshot(
        val physicalBytes: Long,
        val availableBytes: Long,
        val footprintBytes: Long,
    )

    /** 规划结果：直接喂给 MoeEnvBuilder 与 LlamaBridge。 */
    data class MoePlan(
        val slotBank: Int,
        /** 每层 decode 缓存窗口 c；0 = 窗口关闭（引擎语义）。 */
        val cacheWindowC: Int,
        val prefetchDepth: Int,
        /** 生效预热档位（已按 c 夹紧）；0 = 关。 */
        val prewarmLevel: Int,
        val prewarmTableId: Int,
        /** 生效 DSpark n_max（已按窗口容量夹紧）；0 = 关。 */
        val specDraftNMax: Int,
        val nUbatch: Int,
        /** 窗口实际占用（MiB）= (c+K)×层数×bytesPerSlot；关窗口为 0。 */
        val windowMiB: Long,
        val reserveMiB: Int,
        /** headroom−reserve（MiB）；≤0 表示预算闸不可用。 */
        val budgetMiB: Long,
        val notes: List<String>,
    ) {
        /** 每层可用 slot = 缓存区 + 预读区（DSpark 窗口容量口径）。 */
        val windowSlots: Int get() = if (cacheWindowC > 0) cacheWindowC + prefetchDepth else 0
        val windowEnabled: Boolean get() = cacheWindowC > 0
    }

    /** 窗口之外必须留下的常驻量（MiB）。 */
    fun reserveMiB(
        profile: MoeModelProfile,
        nCtx: Int,
        dspark: Boolean,
        useMmap: Boolean,
    ): Int {
        val kvMiB = (nCtx.toDouble() * profile.kvBytesPerToken / DeviceTier.BYTES_PER_MIB).roundToLong().toInt()
        val kvExtra = maxOf(0, kvMiB - profile.baselineKvMiB)
        return profile.baseReserveMiB + kvExtra +
            (if (dspark) profile.dsparkReserveMiB else 0) +
            (if (useMmap) 0 else profile.noMmapReserveMiB)
    }

    /** bank 夹紧：步进取整 + [min, max]。 */
    fun clampSlotBank(raw: Int, profile: MoeModelProfile): Int {
        val stepped = (raw / profile.slotBankStep) * profile.slotBankStep
        return minOf(maxOf(stepped, profile.slotBankMin), profile.slotBankMax)
    }

    /**
     * 缓存窗口 c 夹紧（iOS clampCacheWindowC）：
     * 0 合法（关窗口）；1–3 靠向 0；4–7 抬到 8；再按设备上限夹。
     */
    fun clampCacheWindowC(raw: Int, physicalBytes: Long, profile: MoeModelProfile): Int {
        if (raw < profile.cacheWindowStep / 2) return 0
        val stepped = (raw / profile.cacheWindowStep) * profile.cacheWindowStep
        val maxForDevice = DeviceTier.maxCacheWindowC(physicalBytes)
        return minOf(maxOf(stepped, profile.cacheWindowMinEnabled), maxForDevice)
    }

    /** 预热档位夹紧：取 ≤ c 的合法档里最接近请求值的一档；c=0 → 0。 */
    fun clampPrewarmLevel(raw: Int, cacheWindowC: Int, profile: MoeModelProfile): Int {
        if (raw <= 0 || cacheWindowC <= 0) return 0
        val allowed = profile.prewarmLevels.filter { it <= cacheWindowC }
        if (allowed.isEmpty()) return 0
        return allowed.minByOrNull { kotlin.math.abs(it - raw) } ?: allowed.last()
    }

    /**
     * 预算闸：预算最多能装多少缓存 slot（已扣 K）。
     * 返回 0 = 闸不可用或预算不足（调用方退设备默认档，iOS 同语义）。
     */
    fun maxCacheSlotsFromBudget(
        snapshot: DeviceMemorySnapshot,
        profile: MoeModelProfile,
        bytesPerSlot: Long,
        nCtx: Int,
        config: MoeConfig,
    ): Int {
        if (bytesPerSlot <= 0) return 0
        val ceiling = DeviceTier.ceilingGiB(snapshot.physicalBytes).toLong() * DeviceTier.BYTES_PER_GIB
        val byCeiling = ceiling - snapshot.footprintBytes
        val headroom = if (snapshot.availableBytes > 0) {
            minOf(snapshot.availableBytes, maxOf(0L, byCeiling))
        } else {
            maxOf(0L, byCeiling)
        }
        if (headroom <= 0) return 0
        val reserve = reserveMiB(profile, nCtx, config.dsparkRequested, config.useMmap)
            .toLong() * DeviceTier.BYTES_PER_MIB
        val budget = headroom - reserve
        if (budget <= 0) return 0
        val totalSlots = budget / (bytesPerSlot * profile.moeLayers)
        val cacheSlots = totalSlots - config.prefetchDepth.coerceIn(0, profile.prefetchDepthMax)
        return if (cacheSlots > 0) cacheSlots.toInt() else 0
    }

    /**
     * 完整规划。稠密路径（expertsDir=null）或 bytesPerSlot≤0 时返回全关计划。
     *
     * @param bytesPerSlot 从 manifest 现算（ExpertsManifest.bytesPerSlot()），不要硬编码。
     */
    fun plan(
        snapshot: DeviceMemorySnapshot,
        profile: MoeModelProfile,
        bytesPerSlot: Long,
        nCtx: Int,
        config: MoeConfig,
    ): MoePlan {
        val notes = mutableListOf<String>()
        val slotBank = clampSlotBank(config.slotBank, profile)
        val depth = config.prefetchDepth.coerceIn(0, profile.prefetchDepthMax)
        val nUbatch = profile.maxUbatch(slotBank)
        val reserve = reserveMiB(profile, nCtx, config.dsparkRequested, config.useMmap)

        if (!config.isMoeSsd || bytesPerSlot <= 0) {
            if (config.isMoeSsd) notes += "bytesPerSlot 不可用（manifest 缺失/非法）→ MoE 窗口关闭"
            return MoePlan(
                slotBank = slotBank, cacheWindowC = 0, prefetchDepth = depth,
                prewarmLevel = 0, prewarmTableId = config.prewarmTableId,
                specDraftNMax = 0, nUbatch = nUbatch, windowMiB = 0,
                reserveMiB = reserve, budgetMiB = 0, notes = notes,
            )
        }

        // 请求值：null = 设备默认档；显式值过 clamp。
        val requested = clampCacheWindowC(
            config.cacheWindowC ?: DeviceTier.defaultCacheWindowC(snapshot.physicalBytes),
            snapshot.physicalBytes, profile,
        )

        val ceiling = DeviceTier.ceilingGiB(snapshot.physicalBytes).toLong() * DeviceTier.BYTES_PER_GIB
        val byCeiling = ceiling - snapshot.footprintBytes
        val headroom = if (snapshot.availableBytes > 0) {
            minOf(snapshot.availableBytes, maxOf(0L, byCeiling))
        } else {
            maxOf(0L, byCeiling)
        }
        val budgetMiB = (headroom - reserve.toLong() * DeviceTier.BYTES_PER_MIB) / DeviceTier.BYTES_PER_MIB

        val c: Int
        if (requested == 0) {
            c = 0
            notes += "c=0：专家窗口显式关闭"
        } else {
            val budgetMax = maxCacheSlotsFromBudget(snapshot, profile, bytesPerSlot, nCtx, config)
            if (budgetMax > 0) {
                c = clampCacheWindowC(minOf(requested, budgetMax), snapshot.physicalBytes, profile)
                if (c != requested) notes += "缓存 c=$requested 超出预算允许的 $budgetMax → 夹到 c=$c"
            } else {
                // 闸门不可用不能原样放行，退设备默认档（iOS decodeWindow() 同语义）。
                c = minOf(requested, DeviceTier.defaultCacheWindowC(snapshot.physicalBytes))
                notes += "预算闸不可用（headroom=${headroom / DeviceTier.BYTES_PER_MIB}MiB, reserve=${reserve}MiB）→ 取设备默认 c=$c"
            }
        }

        val prewarm = clampPrewarmLevel(config.prewarmLevel, c, profile)
        if (config.prewarmLevel > 0 && prewarm != config.prewarmLevel) {
            notes += "预热档 ${config.prewarmLevel} → $prewarm（受窗口 c=$c 限制）"
        }

        val specNMax = if (config.dsparkRequested) {
            val requestedN = config.specDraftNMax.coerceIn(0, profile.specDraftNMaxLimit)
            val eff = profile.effectiveSpecDraftNMax(if (c > 0) c + depth else 0, requestedN)
            if (eff != requestedN) notes += "DSpark n_max $requestedN → $eff（窗口 ${if (c > 0) c + depth else 0} slot/层）"
            eff
        } else 0

        val windowMiB = if (c > 0) {
            (c + depth).toLong() * profile.moeLayers * bytesPerSlot / DeviceTier.BYTES_PER_MIB
        } else 0L

        return MoePlan(
            slotBank = slotBank, cacheWindowC = c, prefetchDepth = depth,
            prewarmLevel = prewarm, prewarmTableId = config.prewarmTableId,
            specDraftNMax = specNMax, nUbatch = nUbatch, windowMiB = windowMiB,
            reserveMiB = reserve, budgetMiB = budgetMiB, notes = notes,
        )
    }
}