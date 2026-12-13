package dev.aiharness.engine.local

import java.io.File

/**
 * JVM 单测的资源定位（不依赖 Gradle/Android）。
 *
 * 工作目录可能是项目根（手工 kotlinc 跑测）或模块目录（Gradle :engine:local:test），
 * 所以从 user.dir 逐级上溯找 settings.gradle.kts 定位项目根。
 */
object TestResources {

    val projectRoot: File by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return@lazy dir
            dir = dir.parentFile
        }
        error("找不到项目根（settings.gradle.kts）；user.dir=${System.getProperty("user.dir")}")
    }

    /** 测试 fixture（src/test/resources）。 */
    fun fixture(name: String): File =
        File(projectRoot, "engine/local/src/test/resources/$name")

    /** 运行期资产（src/main/assets）——预热表就在这里，测试直接读同一份实物。 */
    fun asset(name: String): File =
        File(projectRoot, "engine/local/src/main/assets/$name")

    fun readFixture(name: String): String = fixture(name).readText(Charsets.UTF_8)

    fun readAsset(name: String): String = asset(name).readText(Charsets.UTF_8)

    /** 一手参考资料（references/）。 */
    fun reference(relPath: String): File = File(projectRoot, "references/$relPath")

    fun gib(x: Double): Long = (x * DeviceTier.BYTES_PER_GIB).toLong()
    fun mib(x: Long): Long = x * DeviceTier.BYTES_PER_MIB
}