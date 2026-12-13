package dev.aiharness.engine.local

/**
 * 设备内存分档（纯函数，可 JVM 单测）。
 *
 * 移植自 iOS 一手实现 MiniCPMModelConst.swift（MiniCPM-V-Apps main 快照）：
 * - decodeWindowMemCeilingGiB()：App 可用额度硬上限，兜住内存探针高报；
 * - deviceDefaultCacheWindowC()：按物理内存给默认专家缓存窗口 c；
 * - maxCacheWindowCForDevice()：设置滑条上限（预算闸失效时的兜底夹值）。
 *
 * 阈值取 13.5 / 9.5 / 6.5 GiB 而非整数：设备上报的物理内存略小于标称
 * （16GB iPad 报 15.14 GiB、8GB iPhone 报 7.45 GiB），用整数会误判档位。
 * 安卓 ActivityManager.totalMem 同样偏低，沿用同一组阈值。
 */
object DeviceTier {

    const val BYTES_PER_GIB: Long = 1L shl 30
    const val BYTES_PER_MIB: Long = 1L shl 20

    fun physicalGiB(physicalBytes: Long): Double =
        physicalBytes.toDouble() / BYTES_PER_GIB

    /** App 内存额度硬上限（GiB）：≥13.5→11；≥9.5→6；否则 5。 */
    fun ceilingGiB(physicalBytes: Long): Int {
        val gib = physicalGiB(physicalBytes)
        return when {
            gib >= 13.5 -> 11
            gib >= 9.5 -> 6
            else -> 5
        }
    }

    /**
     * 默认每层专家缓存窗口 c（slot 数）：
     * 16GB→128、12GB→48、8GB→24、更小→8（窗口启用下限）。
     *
     * iOS 注释强调：默认档必须明显小于设备上限——崩溃回退会清掉用户值
     * 重落默认档，若默认档本身就是崩溃值，回退机制永远逃不出来。
     */
    fun defaultCacheWindowC(physicalBytes: Long): Int {
        val gib = physicalGiB(physicalBytes)
        return when {
            gib >= 13.5 -> 128
            gib >= 9.5 -> 48
            gib >= 6.5 -> 24
            else -> 8
        }
    }

    /** 窗口旋钮上限（预算闸不可用时的兜底）：16GB→144、12GB→80、8GB→32、更小→16。 */
    fun maxCacheWindowC(physicalBytes: Long): Int {
        val gib = physicalGiB(physicalBytes)
        return when {
            gib >= 13.5 -> 144
            gib >= 9.5 -> 80
            gib >= 6.5 -> 32
            else -> 16
        }
    }

    /** 小内存设备（<9.5 GiB）：35B MoE 降级档，UI 应提示速度损失。 */
    fun isSmallMemoryDevice(physicalBytes: Long): Boolean =
        physicalGiB(physicalBytes) < 9.5
}