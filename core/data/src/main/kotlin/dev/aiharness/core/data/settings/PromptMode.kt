package dev.aiharness.core.data.settings

/** 上下文预设：DeepSeek 1M、其他在线 200K/400K/1000K、端侧 8K–200K。 */
object ContextPresets {
    const val DEEPSEEK_DEFAULT = 1_048_576
    const val ONLINE_DEFAULT = 200_000
    const val LOCAL_DEFAULT = 16_384

    val DEEPSEEK: List<Int> = listOf(200_000, 400_000, 1_048_576)
    val ONLINE: List<Int> = listOf(200_000, 400_000, 1_000_000)
    val LOCAL: List<Int> = listOf(8_192, 16_384, 32_768, 65_536, 120_000, 200_000)

    fun nearest(value: Int, options: List<Int>): Int =
        options.minByOrNull { kotlin.math.abs(it - value) } ?: options.first()
}
