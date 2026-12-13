package dev.aiharness.device

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File
import java.nio.file.Files

/**
 * 旧 NPU 预编译库会扫描 libggml-cpu-*，误载 BMoE 的 CPU 模块和第二份 ggml，
 * 导致动态链接器持锁时触发断言并卡死。这里只暴露本地引擎的库。
 */
internal object LocalNativeLibDir {
    private const val TAG = "AIH-LOCAL"
    private var cachedPath: String? = null

    @Synchronized
    fun path(context: Context): String {
        cachedPath?.let { return it }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val path = try {
            prepareLibraryDir(context, nativeDir).absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "本地引擎库目录准备失败，回退到应用原生库目录", e)
            nativeDir.absolutePath
        }
        cachedPath = path
        return path
    }

    private fun prepareLibraryDir(context: Context, nativeDir: File): File {
        // 以安装时间戳分目录：升级覆盖安装后旧进程拿到的缓存目录不会复用旧链接。
        val stamp = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        val root = context.noBackupFilesDir
        val dir = File(root, "local-engine-lib-$stamp")
        val path = Files.createDirectories(dir.toPath())
        // 清理旧版本目录，避免累积。
        root.listFiles()?.forEach { entry ->
            if (entry != dir && entry.name.startsWith("local-engine-lib")) {
                runCatching { entry.deleteRecursively() }
            }
        }
        Files.newDirectoryStream(path).use { entries ->
            entries.forEach { Files.delete(it) }
        }
        val libs = checkNotNull(nativeDir.listFiles()) { "无法读取应用原生库目录" }
        for (lib in libs) {
            if (isLocalLibraryName(lib.name) && lib.isFile) {
                Os.symlink(lib.absolutePath, File(dir, lib.name).absolutePath)
            }
        }
        return dir
    }
}

internal fun isLocalLibraryName(name: String): Boolean =
    name == "libggml.so" ||
        name.startsWith("libaih-ggml-") ||
        (name.startsWith("libggml-") && !name.startsWith("libggml-cpu-"))
