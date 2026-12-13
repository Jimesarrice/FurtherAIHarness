package dev.aiharness.engine.local

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import dev.aiharness.engine.local.moe.MoeMemoryPlanner.DeviceMemorySnapshot
import java.io.File

/**
 * Android 设备内存探针（Android-only；JVM 验证时排除本文件）。
 *
 * 口径说明（与 iOS MBDeviceMemoryProbe 的差异，09 分册 §4.3）：
 * - physicalBytes = MemoryInfo.totalMem（API 16+，标称略低，阈值已按此校准）；
 * - availableBytes = MemoryInfo.availMem：这是**系统级**可用内存，不是进程额度。
 *   Android 没有 iOS os_proc_available_memory 的对应物，用 availMem 近似，
 *   由 DeviceTier.ceilingGiB 的硬上限兜住高报（11/6/5 GiB 档）。
 * - footprintBytes = Debug.getPSS()（KB→B）：本进程当前足迹。
 *
 * 真机校准（LMK 阈值、OEM 查杀策略）列入 09 分册 §8 待实测。
 */
object DeviceProfile {

    val inferenceThreads: DeviceInferenceThreads by lazy {
        val capacities = runCatching {
            File("/sys/devices/system/cpu").listFiles().orEmpty()
                .filter { it.name.matches(Regex("cpu[0-9]+")) }
                .map { File(it, "cpu_capacity").readText().trim().toInt() }
        }.getOrDefault(emptyList())
        inferenceThreadsForTopology(
            Runtime.getRuntime().availableProcessors(), capacities, decodeLimit = DECODE_THREAD_LIMIT, batchLimit = PREFILL_THREAD_LIMIT,
        )
    }

    fun snapshot(context: Context): DeviceMemorySnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return DeviceMemorySnapshot(
            // totalMem 在 MemoryInfo 上，不在 ActivityManager 上
            // （批次四首次 Gradle 编译本文件时抓出，此前 JVM 脚本排除、native 任务不编 Kotlin）。
            physicalBytes = mi.totalMem,
            availableBytes = mi.availMem,
            footprintBytes = Debug.getPss().toLong() * 1024L,
        )
    }

    fun isLowRamDevice(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.isLowRamDevice
    }
}