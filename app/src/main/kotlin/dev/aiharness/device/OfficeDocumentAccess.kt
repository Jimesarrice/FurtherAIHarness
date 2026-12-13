package dev.aiharness.device

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolResult
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only document URIs returned by a visible SAF picker are accepted; tools use opaque IDs. */
internal class OfficeDocumentAccess(private val context: Context, private val capabilities: CapabilityBroker) {
    private val resolver = context.contentResolver
    private val grants = context.getSharedPreferences("office-saf-grants", Context.MODE_PRIVATE)
    private val picker = Mutex()

    suspend fun pick(mime: String): ToolResult {
        val result = select(pickIntent(mime))
        val uri = selectedDocument(result, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        require(result.data!!.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) { "提供方未授予持久读取权限" }
        val previous = grants.all.entries.firstOrNull { it.value == uri.toString() }?.key
        val id = previous ?: UUID.randomUUID().toString()
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (previous == null && !grants.edit().putString(id, uri.toString()).commit()) {
            // Do not revoke a persisted grant acquired by other in-app callers to the same document.
            error("未能保存文档授权记录")
        }
        return ToolResult(buildJsonObject { put("document_id", id) }.toString())
    }

    suspend fun copyToWorkspace(id: String, fs: SafeFileSystem, path: String): ToolResult {
        require(DOCUMENT_ID.matches(id)) { "document_id 必须来自 saf_pick" }
        val uri = grants.getString(id, null)?.let(Uri::parse) ?: error("未找到文档授权；请重新 saf_pick")
        require(resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) { "文档读取权限已撤销；请重新 saf_pick" }
        fun destination(): File = fs.mutable(path).also {
            require(SafeFileSystem.contains(fs.workspace.canonicalFile, it) && it.parentFile?.isDirectory == true) {
                "导入目标必须在工作区，且父目录已存在"
            }
            require(!it.exists()) { "不覆盖现有文件" }
        }
        val target = destination()
        val temp = File.createTempFile(".saf-read-", ".tmp", target.parentFile)
        try {
            val size = try {
                requireNotNull(resolver.openInputStream(uri)) { "文档不可读；请重新选择" }.use { input ->
                    temp.outputStream().use { output -> copyOfficeBytes(input, output) }
                }
            } catch (_: SecurityException) {
                error("文档读取权限已撤销；请重新 saf_pick")
            }
            currentCoroutineContext().ensureActive()
            val checked = destination()
            check(checked == target) { "导入目标已变化" }
            Files.move(temp.toPath(), checked.toPath()) // No REPLACE_EXISTING.
            return ToolResult(buildJsonObject { put("path", checked.path); put("bytes", size) }.toString())
        } finally {
            temp.delete()
        }
    }

    suspend fun save(source: File, name: String, mime: String): ToolResult {
        val snapshot = stageOfficeFile(source, context.cacheDir)
        try {
            val result = select(saveIntent(name, mime))
            val uri = selectedDocument(result, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val size = try {
                requireNotNull(resolver.openOutputStream(uri, "wt")) { "目标文档不可写" }.use { output ->
                    snapshot.inputStream().use { input -> copyOfficeBytes(input, output) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error("未能完成保存；选择的提供方可能留有空文件或不完整文件，请在文件管理器核对")
            }
            return ToolResult("已向系统选择的文档写入 $size 字节；未验证云端同步。")
        } finally {
            snapshot.delete()
        }
    }

    private suspend fun select(intent: Intent): ActivityResult = picker.withLock {
        withContext(Dispatchers.Main) {
            val activity = capabilities.requireForegroundActivity() as? ComponentActivity
                ?: error("文档选择需要 Harness 前台界面")
            val result = CompletableDeferred<ActivityResult>()
            // Unique key: a stale result after timeout/cancellation can never satisfy another request.
            val launcher = activity.activityResultRegistry.register(
                "office-saf-${UUID.randomUUID()}", ActivityResultContracts.StartActivityForResult(),
            ) { result.complete(it) }
            try {
                launcher.launch(intent)
                withTimeoutOrNull(120_000) { result.await() } ?: error("文档选择超时，请重试")
            } catch (_: ActivityNotFoundException) {
                error("设备没有系统文档选择器")
            } finally {
                launcher.unregister()
            }
        }
    }

    private fun selectedDocument(result: ActivityResult, mode: Int): Uri {
        require(result.resultCode == Activity.RESULT_OK) { "用户取消文档选择，未读取或写入文件" }
        val data = requireNotNull(result.data) { "系统未返回文档" }
        val uri = requireNotNull(data.data) { "系统未返回文档" }
        require(data.flags and mode != 0) { "文档授权不足" }
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank() && '@' !in uri.authority.orEmpty() &&
            !DocumentsContract.isTreeUri(uri) && DocumentsContract.isDocumentUri(context, uri)) { "仅接受选择器返回的单个 SAF 文档" }
        return uri
    }

    companion object {
        private val DOCUMENT_ID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        internal fun pickIntent(mime: String) = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType(mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        internal fun saveIntent(name: String, mime: String) = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType(mime).putExtra(Intent.EXTRA_TITLE, name)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }
}

internal suspend fun copyOfficeBytes(input: InputStream, output: OutputStream): Long {
    val buffer = ByteArray(8192)
    var size = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buffer)
        if (n < 0) return size
        size += n
        require(size <= OFFICE_FILE_LIMIT) { "文件超过 32 MiB" }
        output.write(buffer, 0, n)
    }
}

internal suspend fun stageOfficeFile(source: File, directory: File, prefix: String = "office-document-"): File {
    val snapshot = File.createTempFile(prefix, ".tmp", directory)
    try {
        source.inputStream().use { input -> snapshot.outputStream().use { output -> copyOfficeBytes(input, output) } }
        return snapshot
    } catch (e: Exception) {
        snapshot.delete()
        throw e
    }
}
