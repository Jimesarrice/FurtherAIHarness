package dev.aiharness.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 共享存储授权：11+ 使用“所有文件访问”系统页，10- 使用运行时读写权限。
 * 未授权时文件工具只允许应用私有的 agent-files 目录；导入/导出仍可用。
 */
@Singleton
class StorageAccessManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    val workspaceDir: File
        get() = File(context.filesDir, "agent-files").apply { mkdirs() }

    val attachmentDir: File
        get() = File(context.cacheDir, "chat-attachments").apply { mkdirs() }

    val sharedRoot: File?
        get() = @Suppress("DEPRECATION") (Environment.getExternalStorageDirectory()?.takeIf { hasFileAccess() })

    fun hasFileAccess(): Boolean = dev.aiharness.BuildConfig.SIDELOAD && if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** API 30+ 返回“所有文件访问”设置页；低版本返回 null，由 UI 走运行时权限。 */
    fun allFilesSettingsIntent(): Intent? =
        if (dev.aiharness.BuildConfig.SIDELOAD && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            null
        }

    suspend fun importToWorkspace(uri: Uri, displayName: String): File {
        val safe = displayName.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_").take(120)
        val target = File(File(workspaceDir, "imported").apply { mkdirs() }, "${java.util.UUID.randomUUID()}-${safe.ifBlank { "file" }}")
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        } ?: error("无法读取所选文件")
        return target
    }

    suspend fun exportWorkspaceZip(): File {
        val zip = File(context.cacheDir, "agent-files-export.zip")
        zip.delete()
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            val base = workspaceDir.toPath()
            workspaceDir.walkTopDown().onEnter { it.name != ".tool-state" }.filter { it.isFile && it.canonicalPath.startsWith(workspaceDir.canonicalPath + File.separator) }.forEach { file ->
                val name = base.relativize(file.toPath()).toString().replace('\\', '/')
                out.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        return zip
    }
}
