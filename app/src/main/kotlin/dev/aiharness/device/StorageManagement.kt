package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.core.engine.ReadAloudCache
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.StorageCacheTool
import dev.aiharness.agent.StorageFiles.Size
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Singleton
class StorageManagement @Inject constructor(
    @ApplicationContext private val context: Context,
    private val usage: AppStorageUsage,
    private val projects: ApkProjectWorkspace,
    private val audit: ToolAuditStore,
) {
    private val cache by lazy { ReadAloudCache(context.cacheDir) }
    private val files by lazy { androidFileOperations(SafeFileSystem(File(context.filesDir, "agent-files"))) }

    internal data class WorkspaceMove(val undoToken: String?, val failed: Boolean)

    internal suspend fun workspaceExports(after: String? = null) = withContext(Dispatchers.IO) { files.workspaceDeletePage(after) }

    internal suspend fun discardPendingWorkspaceExport(item: FileOperations.WorkspacePendingExport) = withContext(Dispatchers.IO) {
        files.discardPendingWorkspaceExport(item)
    }

    internal suspend fun trashWorkspaceExport(item: FileOperations.WorkspaceDeleteItem): WorkspaceMove = withContext(Dispatchers.IO) {
        val result = files.trashWorkspaceItem(item)
        val token = result.content.lineSequence().singleOrNull { it.startsWith("undo_token=") }
            ?.substringAfter('=')?.takeIf { Regex("[a-f0-9-]{36}").matches(it) }
        runCatching { audit.record("workspace_export_trash", "{}", if (result.isError) "ERROR" else "recorded") }
        WorkspaceMove(token, result.isError)
    }

    internal suspend fun restoreWorkspaceExport(token: String) = withContext(Dispatchers.IO) {
        val restored = !files.restoreWorkspaceItem(token).isError
        runCatching { audit.record("workspace_export_restore", "{}", if (restored) "recorded" else "ERROR") }
        restored
    }
    internal val cacheTool by lazy {
        StorageCacheTool(cache) { result ->
            audit.record(StorageCacheTool.NAME, "{}", if (result.isError) "ERROR ${result.content}" else result.content)
        }.definition
    }

    internal suspend fun usage() = withContext(Dispatchers.IO) { usage.summary().associateBy { it.id } }
    internal suspend fun sharedProjects(): Size? = projects.storageUsage()
    internal suspend fun cachePreview() = withContext(Dispatchers.IO) { cache.preview() }
    internal fun select(plan: ReadAloudCache.Preview, entry: ReadAloudCache.Entry) = cache.select(plan, entry)
    internal suspend fun clear(plan: ReadAloudCache.Preview) = withContext(Dispatchers.IO) {
        val result = cache.clear(plan)
        runCatching {
            val status = if (result.failed > 0) "ERROR partial" else "recorded"
            audit.record(StorageCacheTool.NAME, "{}", "$status deleted=${result.deleted} bytes=${result.bytes} failed=${result.failed}")
        }
        result
    }
}
