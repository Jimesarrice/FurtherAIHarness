package dev.aiharness.engine.bmoe

import java.io.File
import java.io.InputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Qwen4ImportPreflightTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun requiresApi29CurrentArm64AndExtractedExecutableOfPinnedBuild() {
        val nativeDir = temp.newFolder()
        val server = File(nativeDir, "libbmoe-server.so")
        val arm = ByteArray(64).apply {
            byteArrayOf(0x7f, 69, 76, 70, 2, 1, 1).copyInto(this)
            this[16] = 3
            this[18] = 183.toByte()
        }
        val x86 = arm.copyOf().apply { this[18] = 62 }
        val process = temp.newFile().apply { writeBytes(x86) }
        fun preflight(sdk: Int = 29, dir: String? = nativeDir.absolutePath, expected: String = "wrong") =
            qwen4RuntimeError(sdk, { isArm64Elf(process) }, { dir }, expected)

        assertTrue(preflight(sdk = 28)!!.contains("API 29"))
        assertTrue(preflight()!!.contains("当前应用进程"))
        process.writeBytes(arm)
        assertTrue(preflight(dir = null)!!.contains("原生库目录"))
        assertTrue(preflight(dir = "base.apk!/lib/arm64-v8a")!!.contains("原生库目录"))
        assertTrue(preflight()!!.contains("缺少可执行"))
        server.writeBytes(x86)
        server.setExecutable(true)
        assertTrue(preflight(expected = sha256(server))!!.contains("不是受支持"))
        server.writeBytes(arm)
        assertTrue(preflight()!!.contains("不是受支持"))
        assertNull(preflight(expected = sha256(server)))
    }

    @Test fun lateReadAfterCancelIsNotWrittenAndCopyUnwindsBeforeStagingIsDiscarded() {
        val root = temp.newFolder()
        val pair = VerifiedModelPair("pair", listOf(ModelShard("a", 1, "unused"), ModelShard("b", 1, "unused")))
        var cancelled = false
        var closedBeforeCleanup = false
        val first = VerifiedModelPair.Source("a", 1) {
            object : InputStream() {
                override fun read(): Int = error("expected bulk read")
                override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                    cancelled = true
                    buffer[off] = 42
                    return 1
                }
                override fun close() {
                    val stage = root.listFiles().orEmpty().single()
                    val output = File(stage, "a")
                    closedBeforeCleanup = output.isFile && output.length() == 0L
                }
            }
        }
        val second = VerifiedModelPair.Source("b", 1) { error("must not open second shard") }
        assertThrows(CancellationException::class.java) {
            pair.import(root, listOf(first, second), 0) { if (cancelled) throw CancellationException() }
        }
        assertTrue(closedBeforeCleanup)
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }
}
