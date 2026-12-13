package dev.aiharness.device

/**
 * 下载前的存储预算：所需字节之外再保留 [reserveBytes]，避免写满用户存储。
 * 纯函数，JVM 可测。
 */
object StorageBudget {

    const val RESERVE_BYTES: Long = 256L * 1024 * 1024

    data class Check(
        val availableBytes: Long,
        val neededBytes: Long,
        val reserveBytes: Long,
    ) {
        val requiredBytes: Long get() = neededBytes + reserveBytes
        val ok: Boolean get() = availableBytes >= requiredBytes
        val missingBytes: Long get() = (requiredBytes - availableBytes).coerceAtLeast(0)
    }

    fun check(
        availableBytes: Long,
        neededBytes: Long,
        reserveBytes: Long = RESERVE_BYTES,
    ): Check = Check(
        availableBytes = availableBytes.coerceAtLeast(0),
        neededBytes = neededBytes.coerceAtLeast(0),
        reserveBytes = reserveBytes.coerceAtLeast(0),
    )

    fun partialName(fileName: String): String = "$fileName.part"

    fun modelNameForPartial(partialName: String): String = partialName.removeSuffix(".part")
}
