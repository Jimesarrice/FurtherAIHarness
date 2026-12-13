package dev.aiharness.agent

import dev.aiharness.core.engine.ManagedWorkspacePaths
import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.*

/** Bounded operations and durable, conflict-checked inverse actions. No shell commands. */
class FileOperations internal constructor(
    val fs: SafeFileSystem,
    private val beforeQuickCommit: (File) -> Unit = {},
    private val beforeRestorePublish: (File) -> Unit = {},
    private val managedIdentity: (File) -> String? = { StorageFiles.attributes(it.toPath()).fileKey()?.toString() },
    private val beforeManagedPublish: (File) -> Unit = {},
    private val namespace: FileNamespace = FileNamespace.Unavailable,
    private val afterManagedMove: (File) -> Unit = {},
    private val beforeManagedPurge: (File) -> Unit = {},
    private val afterManagedPurge: (File) -> Unit = {},
    private val clock: () -> Long,
) {
    constructor(fs: SafeFileSystem, namespace: FileNamespace = FileNamespace.Unavailable) : this(fs, namespace = namespace, clock = System::nanoTime)
    private val json = Json { ignoreUnknownKeys = true }
    private val state get() = File(fs.workspace.canonicalFile, ".tool-state").apply { check(mkdirs() || isDirectory) { "无法创建工具状态目录" } }
    private val lock get() = OPERATION_LOCK
    // Context.filesDir may have a platform alias on Android; the workspace entry itself must be direct.
    private val managed = ManagedDocumentExports(fs.workspace.absoluteFile.let { root ->
        root.parentFile?.let { File(it.canonicalFile, root.name) } ?: root
    }, managedIdentity, beforeManagedPublish, namespace, afterManagedMove, ::writeUndo)
    val definitions: List<ToolDefinition> = listOf(
        tool("path_resolve", "唯一文件路径入口，返回规范绝对路径；拒绝 ..、逃逸与未授权路径。", true) { a ->
            val f = fs.resolve(a.str("path")); ToolResult(f.path)
        },
        tool("file_stat", "文件类型、大小、修改时间。", true) { a ->
            val f = fs.resolve(a.str("path")); ToolResult("path=${f.path}\nexists=${f.exists()}\ntype=${if(f.isDirectory) "directory" else "file"}\nbytes=${f.length()}\nmodified=${f.lastModified()}")
        },
        tool("file_list", "列目录，最多200项，offset分页。", true) { a ->
            val f = fs.resolve(a.str("path")); require(f.isDirectory) { "不是目录" }
            val entries=f.listFiles() ?: error("目录不可列举（权限不足或I/O错误）：${f.path}")
            ToolResult(entries.filter { runCatching { fs.resolve(it.path) }.isSuccess }.sortedBy { it.name }.drop(a.num("offset").toInt().coerceAtLeast(0)).take(200)
                .joinToString("\n") { "${if(it.isDirectory) "dir" else "file"} ${it.name} ${it.length()}" }.ifEmpty { "空目录" })
        },
        tool("file_hash", "流式计算 SHA-256。", true) { a ->
            val f = fs.resolve(a.str("path")); require(f.isFile); ToolResult(hash(f))
        },
        tool("file_read", "UTF-8文本单读512KB，超出请用read_range分块。", true) { a -> read(a, false) },
        tool("file_read_range", "按字节offset/length读取UTF-8，单次512KB，返回next_offset。", true) { a -> read(a, false) },
        tool("file_read_binary", "按字节读取并返回Base64，单次512KB。", true) { a -> read(a, true) },
        tool("file_mkdir", "创建目录，需要L1审批。", false) { a ->
            val f=fs.mutable(a.str("path")); require(!f.exists()); check(f.mkdirs());
            val token=saveUndo("created", f, null); ToolResult("已建目录 ${f.path}\nundo_token=$token")
        },
        tool("file_write", "写入UTF-8 content或base64（二选一），单次4MB。覆盖需overwrite=true和L2审批。", false) { a -> write(a, false) },
        tool("file_write_range", "在offset按字节写content/base64，单次4MB；已有文件属覆盖需L2。", false) { a -> write(a, true) },
        tool("file_move", "移动path到destination，不覆盖。", false) { a -> transfer(a, true) },
        tool("file_copy", "复制文件或目录到destination，不覆盖。", false) { a -> transfer(a, false) },
        tool("file_rename", "重命名path到同目录name，不覆盖。", false) { a ->
            val src=fs.mutable(a.str("path")); val name=a.str("name"); require(name.isNotBlank() && '/' !in name && '\\' !in name && name!="..")
            transfer(buildJsonObject { put("path",src.path); put("destination",File(src.parentFile,name).path) },true)
        },
        tool("file_delete", "软删除到私有回收站，to_trash必须true，L2确认后可撤销。", false) { a ->
            require(a["to_trash"]?.jsonPrimitive?.booleanOrNull != false) { "v0.1只允许软删除" }
            softDelete(fs.mutable(a.str("path")))
        },
        tool("trash_list", "分页列出回收站/覆盖备份token、原路径、大小与创建时间。软删除不释放空间；30天内仍可显式永久删除。", true) { a ->
            val rows=trashEntries().drop(a.num("offset").toInt().coerceAtLeast(0)).take(100)
            ToolResult(rows.joinToString("\n"){"undo_token=${it.token} kind=${it.kind} target=${it.target} created_at=${it.createdAt} bytes=${it.bytes}"}.ifBlank{"回收站为空"})
        },
        tool("trash_purge", "永久清理超过30天的回收站/覆盖备份，确认一次后执行；不可撤销。", false) { a -> purgeTrash(a.str("undo_token")) },
        tool("trash_purge_now", "显式绕过30天保留期永久清理指定回收站备份；confirm_permanent必须true，不可撤销。先trash_list核对token、原路径和大小。", false) { a ->
            require(a["confirm_permanent"]?.jsonPrimitive?.booleanOrNull==true){"需要confirm_permanent=true确认不可恢复"}
            purgeTrash(a.str("undo_token"),immediate=true)
        },
        tool("trash_empty", "一键永久清空回收站及覆盖备份，绕过30天保留期，不可恢复。必须先trash_list核对所有条目，传expected_tokens完整清单和confirm_permanent=true。", false) { a ->
            require(a["confirm_permanent"]?.jsonPrimitive?.booleanOrNull==true){"需要confirm_permanent=true确认不可恢复"}
            val expected=a["expected_tokens"]?.jsonArray?.map{it.jsonPrimitive.content}?:error("缺少已核对的expected_tokens清单")
            emptyTrash(expected)
        },
        tool("file_restore", "按undo_token恢复软删除/覆盖/移动；有冲突时拒绝覆盖。", false) { a -> restore(a.str("undo_token")) },
        tool("audit_undo", "执行审计逆操作token；有冲突时拒绝。", false) { a -> restore(a.str("undo_token")) },
        tool("file_zip", "把path打包到destination ZIP，不覆盖，拒绝逃逸及超配额。", false) { a ->
            val src=fs.resolve(a.str("path")); val dst=fs.mutable(a.str("destination")); require(src.exists() && !dst.exists())
            require(!SafeFileSystem.contains(src,dst)); dst.parentFile?.mkdirs()
            try { ZipOutputStream(dst.outputStream()).use { z ->
                var total=0L; var count=0
                src.walkTopDown().filter { it.isFile }.forEach { f ->
                    fs.resolve(f.path); total+=f.length(); require(total<=MAX_ARCHIVE && ++count<=MAX_ENTRIES) { "压缩配额超限" }
                    z.putNextEntry(ZipEntry(if(src.isFile)src.name else f.relativeTo(src).invariantSeparatorsPath)); f.inputStream().use { it.copyTo(z) };z.closeEntry()
                }
            } } catch(e:Exception){dst.delete();throw e}
            val token=saveUndo("created",dst,null);ToolResult("已压缩 ${dst.path}\nundo_token=$token")
        },
        tool("archive_inspect", "列出ZIP/Office/EPUB归档目录（最多200项），不解压。", true) { a ->
            ZipFile(fs.resolve(a.str("path"))).use { z -> ToolResult(z.entries().asSequence().take(200).joinToString("\n") { "${it.name} ${it.size}" }) }
        },
        tool("file_unzip", "解压ZIP到新destination目录，拒绝Zip Slip/符号链接逃逸，256MB/4096项配额。", false) { a ->
            val src=fs.resolve(a.str("path"));val dst=fs.mutable(a.str("destination"));require(!dst.exists());check(dst.mkdirs())
            try { ZipFile(src).use { z ->
                var total=0L;var count=0
                z.entries().asSequence().forEach { e ->
                    require(++count<=MAX_ENTRIES);require(!e.name.startsWith('/') && !e.name.contains('\\') && !Regex("^[A-Za-z]:").containsMatchIn(e.name))
                    val f=fs.mutable(File(dst,e.name).path);require(SafeFileSystem.contains(dst,f));
                    if(e.isDirectory)check(f.mkdirs() || f.isDirectory) else {
                        f.parentFile?.mkdirs();z.getInputStream(e).use { input -> f.outputStream().use { output ->
                            val buf=ByteArray(8192);while(true){val n=input.read(buf);if(n<0)break;total+=n;require(total<=MAX_ARCHIVE);output.write(buf,0,n)}
                        } }
                    }
                }
            } }catch(e:Exception){dst.deleteRecursively();throw e}
            val token=saveUndo("created",dst,null);ToolResult("已解压 ${dst.path}\nundo_token=$token")
        },
    )

    class WorkspaceDeleteItem internal constructor(internal val publication: ManagedDocumentExports.Record) {
        val path get() = "${ManagedWorkspacePaths.DIRECTORY}/${publication.name}"
        val bytes get() = publication.bytes
    }

    /** Host-only producer for completed doc_export bytes. Not registered as a model tool. */
    fun publishDocumentExport(title: String, format: String, bytes: ByteArray): File = synchronized(lock) {
        managed.publish(title, format, bytes)
    }

    class WorkspacePendingExport internal constructor(internal val publication: ManagedDocumentExports.Record) {
        val path get() = "${ManagedWorkspacePaths.DIRECTORY}/${publication.name}"
        val bytes get() = publication.bytes
    }

    data class WorkspaceDeletePage(val items: List<WorkspaceDeleteItem>, val nextCursor: String?,
        val pendingExports: List<WorkspacePendingExport>)

    fun workspaceDeletePage(after: String? = null): WorkspaceDeletePage = synchronized(lock) {
        val page = managed.list(after, ::hasActiveManagedUndo, ::hasVerifiedManagedBackup)
        val (pending, published) = page.records.partition { it.phase in ManagedDocumentExports.PENDING }
        WorkspaceDeletePage(published.map(::WorkspaceDeleteItem), page.next, pending.map(::WorkspacePendingExport))
    }

    /** Only the Settings confirmation receives this capability, never a model tool. */
    fun discardPendingWorkspaceExport(item: WorkspacePendingExport) = synchronized(lock) {
        managed.discardPending(item.publication)
    }

    private fun hasVerifiedManagedBackup(publication: ManagedDocumentExports.Record): BoundFile? =
        if (publication.undo.isEmpty()) null else runCatching {
            val (_, data) = trashRecord(publication.undo, requirePurgeable = false)
            check(data.str(MANAGED_EXPORT) == publication.id && data.str("target") == managed.target(publication).path)
            check(phase(data) in setOf(UndoPhase.PENDING_DELETE, UndoPhase.COMMITTED))
            quickSurvivor(publication, data)
        }.getOrNull()

    private fun quickSurvivor(publication: ManagedDocumentExports.Record, data: JsonObject,
        exactParent: FileNamespace.Parent? = null): BoundFile {
        val backup = File(data.str("other"))
        val quick = data[QUICK_MOVE]?.jsonObject?.let(QuickMove::read)
        val parent = exactParent ?: if (quick != null) namespace.rebind(backup.parentFile, quick.trash)
            else namespace.bind(backup.parentFile)
        check(parent.directory == backup.parentFile && (quick == null || parent.id == quick.trash))
        val survivor = checkNotNull(managed.boundSurvivor(publication, parent, backup.name)) { ManagedDocumentExports.CHANGED }
        verifiedQuickBackup(backup, data)
        survivor.verify(namespace)
        return survivor
    }

    private fun hasActiveManagedUndo(record: ManagedDocumentExports.Record): Boolean = record.undo.isNotEmpty() &&
        (!Files.notExists(File(state, "undo/${record.undo}.json").toPath(), NOFOLLOW_LINKS) ||
            !Files.notExists(File(state, "trash/${record.undo}").toPath(), NOFOLLOW_LINKS))

    // Existing private quick-delete tokens remain restorable, but are never rediscovered as candidates.
    private fun legacyQuickTarget(name: String): File {
        val dir = File(fs.workspace.canonicalFile, ".tool-state/$QUICK_ITEMS")
        require(name.isNotBlank() && !name.startsWith('.') && '/' !in name && '\\' !in name)
        return File(dir, name).also {
            check(dir.canonicalFile == dir && it.canonicalFile == it) { "WORKSPACE_ITEM_CHANGED" }
        }
    }

    // Oriented as live -> backup, even when the recovery action moves in reverse.
    private data class QuickMove(val live: String, val trash: String, val file: FileEvidence) {
        fun encode() = buildJsonObject { put("live", live); put("trash", trash); put("file", file.encode()) }
        companion object {
            fun read(data: JsonObject) = QuickMove(data.str("live"), data.str("trash"), FileEvidence.read(data.getValue("file").jsonObject))
        }
    }

    fun trashWorkspaceItem(item: WorkspaceDeleteItem): ToolResult = synchronized(lock) {
        namespace.requireAvailable()
        val reviewed = item.publication
        val registered = managed.read(reviewed.id)
        check(registered == reviewed && !hasActiveManagedUndo(registered)) { ManagedDocumentExports.CHANGED }
        check(managed.reconcile(registered, ::hasVerifiedManagedBackup) == registered) { ManagedDocumentExports.CHANGED }
        val src = managed.target(registered)
        val current = managed.upgrade(registered, src)
        val token = UUID.randomUUID().toString()
        val backup = File(state, "trash/$token")
        val from = namespace.bind(src.parentFile)
        val to = namespace.durableDirectory(backup.parentFile)
        check(Files.notExists(backup.toPath(), NOFOLLOW_LINKS)) { ManagedDocumentExports.CHANGED }
        val file = checkNotNull(current.installed)
        check(namespace.matches(from, src.name, file)) { ManagedDocumentExports.CHANGED }
        val receipt = QuickMove(from.id, to.id, file)
        val log = File(state, "undo/$token.json")
        val pending = buildJsonObject {
            put("created_at", System.currentTimeMillis()); put("kind", "deleted")
            put("target", src.path); put("other", backup.path); put(QUICK_TREE, TrashTree.capture(src).fingerprint)
            put(MANAGED_EXPORT, current.id); put(QUICK_MOVE, receipt.encode())
            put(UNDO_PHASE, UndoPhase.PENDING_DELETE.name)
        }
        val reserved = managed.reserve(current, token)
        var moved = false
        try {
            namespace.syncBoth(from, to)
            writeSyncUndo(log, pending)
            check(managed.target(reserved) == src && namespace.matches(from, src.name, file)) { ManagedDocumentExports.CHANGED }
            when (namespace.move(from, src.name, file.stamp, to, backup.name)) {
                FileNamespace.Outcome.MOVED -> moved = true
                FileNamespace.Outcome.EXISTS, FileNamespace.Outcome.NOT_MOVED -> {
                    if (absent(backup) && namespace.matches(from, src.name, file)) retireUndo(log)
                    error("FILE_NAMESPACE_NOT_MOVED")
                }
                FileNamespace.Outcome.UNCERTAIN -> error("FILE_NAMESPACE_OUTCOME_UNCERTAIN")
            }
            beforeQuickCommit(src)
            namespace.syncBoth(from, to)
            check(managed.target(reserved) == src && absent(src) && namespace.matches(to, backup.name, file)) {
                ManagedDocumentExports.CHANGED
            }
            writeSyncUndo(log, pending.inPhase(UndoPhase.COMMITTED))
            ToolResult("已移入回收站\nundo_token=$token")
        } catch (_: Exception) {
            // Never reverse an unknown move automatically. A confirmed move may be rolled
            // back only via the same versioned, non-clobbering recovery protocol.
            val rolledBack = moved && runCatching { restoreQuick(log, pending, reserved); true }.getOrDefault(false)
            when {
                rolledBack || (absent(log) && absent(backup) && namespace.matches(from, src.name, file)) ->
                    ToolResult("未完成删除；原文件已保留", true)
                else -> ToolResult("未完成删除；请检查原位置与回收站，恢复记录已保留\nundo_token=$token", true)
            }
        }
    }

    private fun verifiedQuickBackup(backup: File, data: JsonObject): TrashTree {
        check(Files.isRegularFile(backup.toPath(), NOFOLLOW_LINKS)) { "恢复备份不可用" }
        return TrashTree.capture(backup).also {
            val receipt = data[QUICK_MOVE]?.jsonObject?.let(QuickMove::read)
            if (receipt == null) check(it.fingerprint == data.str(QUICK_TREE)) { "恢复备份发生变化" }
            else check(namespace.matches(namespace.rebind(backup.parentFile, receipt.trash), backup.name, receipt.file)) {
                "恢复备份发生变化"
            }
        }
    }

    private fun restoreQuick(log: File, data: JsonObject, publication: ManagedDocumentExports.Record?) {
        namespace.requireAvailable()
        require(phase(data) in setOf(UndoPhase.PENDING_DELETE, UndoPhase.COMMITTED, UndoPhase.RESTORING))
        val target = if (publication != null) managed.target(publication) else legacyQuickTarget(File(data.str("target")).name)
        require(target.path == data.str("target"))
        val backup = File(data.str("other"))
        val receipt = data[QUICK_MOVE]?.jsonObject?.let(QuickMove::read) ?: run {
            // Legacy QUICK_TREE tokens recorded a tree fingerprint rather than a move-stable identity.
            // Verify that evidence while the old name still exists, then persist the new receipt.
            val existing = if (absent(backup)) target else backup
            verifiedQuickBackup(existing, data)
            val evidence = namespace.evidence(namespace.bind(existing.parentFile), existing.name)
            if (publication != null) check(managed.upgrade(publication, existing).installed == evidence) { ManagedDocumentExports.CHANGED }
            verifiedQuickBackup(existing, data)
            QuickMove(namespace.bind(target.parentFile).id, namespace.bind(backup.parentFile).id, evidence)
        }
        val live = namespace.rebind(target.parentFile, receipt.live)
        val trash = namespace.rebind(backup.parentFile, receipt.trash)
        val file = receipt.file
        check(publication?.installed == null || publication.installed == file) { ManagedDocumentExports.CHANGED }
        // An old build may have left both hard-link names. Recognize only an exact inode match.
        val backupPresent = !absent(backup)
        if (backupPresent) check(namespace.matches(trash, backup.name, file)) { "恢复备份发生变化" }
        val liveMatches = namespace.matches(live, target.name, file)
        require(liveMatches || absent(target)) { "原位置存在，拒绝覆盖" }
        check(liveMatches || backupPresent) { "恢复备份不可用" }
        val restoring = JsonObject(data.inPhase(UndoPhase.RESTORING) + (QUICK_MOVE to receipt.encode()))
        writeSyncUndo(log, restoring)
        if (!liveMatches) {
            check(namespace.matches(trash, backup.name, file)) { "恢复备份发生变化" }
            requireMoved(namespace.move(trash, backup.name, file.stamp, live, target.name))
        }
        namespace.syncBoth(trash, live)
        check(namespace.matches(live, target.name, file)) { ManagedDocumentExports.CHANGED }
        if (!absent(backup)) {
            check(liveMatches && namespace.matches(trash, backup.name, file)) { ManagedDocumentExports.CHANGED }
            namespace.remove(trash, backup.name, file.stamp)
            namespace.sync(trash)
        }
        check(namespace.matches(live, target.name, file)) { ManagedDocumentExports.CHANGED }
        retireUndo(log)
    }

    private fun absent(file: File) = Files.notExists(file.toPath(), NOFOLLOW_LINKS)
    private fun JsonObject.inPhase(phase: UndoPhase) = JsonObject(this + (UNDO_PHASE to JsonPrimitive(phase.name)))
    private fun writeSyncUndo(file: File, data: JsonObject) = namespace.writeDurableRecord(file, data, ::writeUndo)
    private fun retireUndo(log: File, fence: () -> Unit = {}) {
        val parent = namespace.bind(log.parentFile)
        val stamp = namespace.stamp(parent, log.name)
        fence()
        namespace.remove(parent, log.name, stamp)
        namespace.sync(parent)
    }
    private fun requireMoved(outcome: FileNamespace.Outcome) {
        when (outcome) {
            FileNamespace.Outcome.MOVED -> Unit
            FileNamespace.Outcome.EXISTS -> error("原位置存在，拒绝覆盖")
            FileNamespace.Outcome.NOT_MOVED -> error("FILE_NAMESPACE_NOT_MOVED")
            FileNamespace.Outcome.UNCERTAIN -> error("FILE_NAMESPACE_OUTCOME_UNCERTAIN")
        }
    }

    private fun softDelete(src: File): ToolResult {
        require(src.exists())
        if (Files.isRegularFile(src.toPath(), NOFOLLOW_LINKS)) return softDeleteRegular(src)
        val token = UUID.randomUUID().toString()
        val backup = File(state, "trash/$token")
        backup.parentFile!!.mkdirs()
        try { copyTree(src, backup) }
        catch (error: Exception) { backup.deleteRecursively(); throw error }
        // Persist recovery credentials before removing any source entries.
        saveUndo("deleted", src, backup, token)
        return if (!src.deleteRecursively()) ToolResult("部分源文件删除失败；完整备份已保留，请检查冲突后恢复\nundo_token=$token", true)
        else ToolResult("已移入回收站\nundo_token=$token")
    }

    private fun regularStageBase(target: FileNamespace.Parent): FileNamespace.Parent {
        namespace.requireAvailable()
        val root = fs.workspace.canonicalFile
        // Only the app-private workspace has a staging namespace already fenced from
        // both readers and writers. Do not put private payloads on user-granted storage.
        require(SafeFileSystem.contains(root, target.directory)) { RESTORE_UNAVAILABLE }
        val stateDir = File(root, ".tool-state")
        val anchor = namespace.bind(if (absent(stateDir)) root else stateDir)
        require(namespace.sameMount(anchor, target)) { RESTORE_UNAVAILABLE }
        val staging = File(stateDir, "regular-restore")
        if (!absent(staging)) require(namespace.sameMount(namespace.bind(staging), target)) { RESTORE_UNAVAILABLE }
        return namespace.durableDirectory(staging).also {
            require(namespace.sameMount(it, target)) { RESTORE_UNAVAILABLE }
            namespace.syncBoth(it, target)
        }
    }

    private fun newRegularContainer(base: FileNamespace.Parent, target: FileNamespace.Parent): FileNamespace.Parent {
        check(namespace.bind(base.directory) == base)
        val path = base.entry(UUID.randomUUID().toString())
        Files.createDirectory(path.toPath())
        val container = namespace.bind(path)
        require(namespace.sameMount(container, target)) { RESTORE_UNAVAILABLE }
        namespace.syncBoth(base, container)
        return container
    }

    private fun removeEmptyContainer(base: FileNamespace.Parent, container: FileNamespace.Parent) {
        // Not recursive; never remove any payload by a pathname or enumerate other containers.
        check(namespace.bind(base.directory) == base && namespace.bind(container.directory) == container)
        Files.delete(container.directory.toPath())
        namespace.sync(base)
    }

    private fun probeRegularRestore(base: FileNamespace.Parent, target: FileNamespace.Parent) {
        val from = newRegularContainer(base, target)
        val probe = "probe"
        val occupied = "occupied"
        val moved = "${from.directory.name}.probe"
        Files.createFile(from.entry(probe).toPath())
        Files.createFile(from.entry(occupied).toPath())
        val source = namespace.stamp(from, probe)
        val conflict = namespace.stamp(from, occupied)
        try {
            check(namespace.absent(base, moved))
            require(namespace.move(from, probe, source, from, occupied) == FileNamespace.Outcome.EXISTS &&
                namespace.stamp(from, probe) == source && namespace.stamp(from, occupied) == conflict) { RESTORE_UNAVAILABLE }
            require(namespace.move(from, probe, source, base, moved) == FileNamespace.Outcome.MOVED &&
                namespace.absent(from, probe) && namespace.stamp(base, moved) == source) { RESTORE_UNAVAILABLE }
            namespace.syncBoth(from, base)
            namespace.sync(target)
        } finally {
            // Only verified zero-byte probe files, never a user payload. A failed cleanup
            // blocks a new deletion rather than assuming the private namespace was usable.
            for ((parent, name, stamp) in listOf(Triple(from, probe, source), Triple(from, occupied, conflict), Triple(base, moved, source))) {
                if (!namespace.absent(parent, name)) namespace.remove(parent, name, stamp)
            }
            namespace.sync(from)
            removeEmptyContainer(base, from)
        }
    }

    private fun copyRegular(from: FileNamespace.Parent, name: String, original: FileEvidence,
        to: FileNamespace.Parent, newName: String): FileEvidence {
        check(namespace.absent(to, newName))
        val staged = to.entry(newName)
        namespace.open(from, name, original.stamp).use { Files.copy(it, staged.toPath()) }
        FileChannel.open(staged.toPath(), WRITE, NOFOLLOW_LINKS).use { it.force(true) }
        return namespace.evidence(to, newName).also {
            check(it.sha == original.sha && it.bytes == original.bytes && it.stamp != original.stamp)
        }
    }

    private fun softDeleteRegular(src: File): ToolResult {
        namespace.requireAvailable()
        val live = namespace.bind(src.parentFile)
        val original = namespace.evidence(live, src.name)
        val staging = regularStageBase(live)
        probeRegularRestore(staging, live)
        val token = UUID.randomUUID().toString()
        val backup = File(state, "trash/$token")
        val trash = namespace.durableDirectory(backup.parentFile)
        val expected = copyRegular(live, src.name, original, trash, backup.name)
        namespace.sync(trash)
        val log = File(state, "undo/$token.json")
        try {
            writeSyncUndo(log, buildJsonObject {
                put("created_at", System.currentTimeMillis()); put("kind", "deleted")
                put("target", src.path); put("other", backup.path); put("fingerprint", original.sha)
            })
            check(fs.mutable(src.path) == src && namespace.sameMount(staging, live) &&
                namespace.matches(trash, backup.name, expected) && namespace.matches(live, src.name, original))
            namespace.remove(live, src.name, original.stamp)
            namespace.sync(live)
            check(namespace.absent(live, src.name) && namespace.matches(trash, backup.name, expected))
            return ToolResult("已移入回收站\nundo_token=$token")
        } catch (_: Exception) {
            return ToolResult("未确认删除；请检查原位置，备份已保留\nundo_token=$token", true)
        }
    }

    private fun tool(name:String,description:String,read:Boolean, action:(JsonObject)->ToolResult)=ToolDefinition(
        ToolSchema(name,description,PARAMS),read,false,ToolExecutor { raw ->
            synchronized(lock) { runCatching { action(json.parseToJsonElement(raw).jsonObject) }.getOrElse { ToolResult(it.message?:"文件操作失败",true) } }
        })

    private fun read(a:JsonObject,binary:Boolean):ToolResult {
        val f=fs.resolve(a.str("path"));require(f.isFile)
        val offset=a.num("offset");require(offset>=0)
        val length=a.num("length",SafeFileSystem.READ_BYTES.toLong());require(length in 1..SafeFileSystem.READ_BYTES.toLong())
        RandomAccessFile(f,"r").use { r ->
            require(offset<=r.length());r.seek(offset);val bytes=ByteArray(minOf(length,r.length()-offset).toInt());r.readFully(bytes)
            val body=if(binary)Base64.getEncoder().encodeToString(bytes) else bytes.toString(Charsets.UTF_8)
            return ToolResult("offset=$offset next_offset=${offset+bytes.size} total_bytes=${r.length()} eof=${offset+bytes.size==r.length()}\n$body")
        }
    }
    private fun write(a:JsonObject,range:Boolean):ToolResult {
        val f=fs.mutable(a.str("path"));require(!f.isDirectory)
        val existed=f.exists();if(existed && !range) require(a["overwrite"]?.jsonPrimitive?.booleanOrNull==true) { "覆盖需要overwrite=true" }
        val bytes=a["base64"]?.jsonPrimitive?.contentOrNull?.let { Base64.getDecoder().decode(it) }
            ?: a["content"]?.jsonPrimitive?.contentOrNull?.toByteArray() ?: error("缺少content或base64")
        require(bytes.size<=SafeFileSystem.WRITE_BYTES) { "单写上限4MB，请分块" }
        val token=UUID.randomUUID().toString();val backup=if(existed)File(state,"backup/$token").also { it.parentFile!!.mkdirs();f.copyTo(it) } else null
        f.parentFile?.mkdirs()
        try { if(range)RandomAccessFile(f,"rw").use { r -> val off=a.num("offset");require(off>=0 && off<=r.length()){ "offset必须在现有文件范围内" };r.seek(off);r.write(bytes) }
            else { val tmp=File(f.parentFile,".${f.name}-$token.tmp");try{tmp.writeBytes(bytes);java.nio.file.Files.move(tmp.toPath(),f.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING)}finally{tmp.delete()} }
        }catch(e:Exception){if(backup!=null)backup.copyTo(f,true) else f.delete();throw e}
        saveUndo(if(existed)"overwritten" else "created",f,backup,token)
        return ToolResult("已写 ${bytes.size} B\nundo_token=$token")
    }
    private fun transfer(a:JsonObject,move:Boolean):ToolResult {
        val src=if(move)fs.mutable(a.str("path")) else fs.resolve(a.str("path"));val dst=fs.mutable(a.str("destination"))
        require(src.exists() && !dst.exists());require(!SafeFileSystem.contains(src,dst));dst.parentFile?.mkdirs()
        try{copyTree(src,dst)}catch(e:Exception){dst.deleteRecursively();throw e}
        if(move)check(src.deleteRecursively()) { "复制成功但源删除失败；目标保留：${dst.path}" }
        val token=saveUndo(if(move)"moved" else "created",dst,if(move)src else null)
        return ToolResult("${if(move)"已移动" else "已复制"} ${dst.path}\nundo_token=$token")
    }
    private fun copyTree(src:File,dst:File) {
        var count=0
        src.walkTopDown().onFail{file,error->throw java.io.IOException("目录不可列举：${file.path}",error)}.forEach { f ->
            require(++count<=MAX_ENTRIES){"文件数量配额超限"};fs.resolve(f.path)
            require(!java.nio.file.Files.isSymbolicLink(f.toPath())) { "批量操作拒绝符号链接" }
            val out=if(src.isFile)dst else File(dst,f.relativeTo(src).path)
            require(SafeFileSystem.contains(dst.canonicalFile,out.canonicalFile)) { "复制目标逃逸：${out.path}" }
            if(f.isDirectory)check(out.mkdirs() || out.isDirectory) else {out.parentFile?.mkdirs();f.copyTo(out,false)}
        }
    }
    private fun fingerprint(f:File):String = if(!f.exists())"missing" else if(f.isFile)hash(f) else {
        val d=MessageDigest.getInstance("SHA-256")
        f.walkTopDown().sortedBy { it.path }.forEach { p -> d.update(p.relativeTo(f).path.toByteArray());if(p.isFile)d.update(hash(p).toByteArray()) }
        d.digest().joinToString(""){"%02x".format(it)}
    }
    private fun writeUndo(record: File, data: JsonObject) {
        check(record.parentFile.isDirectory || record.parentFile.mkdirs())
        check(record.parentFile.canonicalFile == record.parentFile) { "撤销目录路径异常" }
        val tmp = Files.createTempFile(record.parentFile.toPath(), ".undo-", ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { out ->
                out.write(data.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(tmp, record.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp) }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }
    private fun saveUndo(kind:String,target:File,other:File?,token:String=UUID.randomUUID().toString(),
                         phase: UndoPhase = UndoPhase.LEGACY):String {
        writeUndo(File(state,"undo/$token.json"),buildJsonObject {
            put("created_at",System.currentTimeMillis());put("kind",kind);put("target",target.path);put("other",other?.canonicalPath.orEmpty());put("fingerprint",fingerprint(target))
            if (phase != UndoPhase.LEGACY) put(UNDO_PHASE, phase.name)
        })
        return token
    }
    data class TrashEntry(val token:String,val kind:String,val target:String,val createdAt:Long,val bytes:Long,
                          val canPurge: Boolean = true)
    class TrashPreview internal constructor(val entries: List<TrashEntry>, internal val token: String?,
        internal val fingerprint: String, internal val issuedAt: Long) {
        val isPartition: Boolean get() = token == null
    }

    fun previewTrash(token: String? = null): TrashPreview = previewTrashLocked(token, allowEmpty = false)

    fun previewTrashApproval(token: String? = null): TrashPreview = previewTrashLocked(token, allowEmpty = true)

    private fun previewTrashLocked(token: String?, allowEmpty: Boolean): TrashPreview = synchronized(lock) {
        val entries = trashEntries().filter { token == null || it.token == token }
        require(entries.isNotEmpty() || (allowEmpty && token == null)) { "回收站条目不存在或不可清理" }
        TrashPreview(java.util.Collections.unmodifiableList(entries), token,
            if (token == null) trashEmptyFingerprint() else trashFingerprint(token), clock())
    }

    fun purgeConfirmedTrash(preview: TrashPreview, immediate: Boolean = true,
        expectedTokens: List<String> = preview.entries.map { it.token }): ToolResult = synchronized(lock) {
        TrashConfirmation.requireFresh(preview.issuedAt, clock())
        val token = preview.token
        if (token == null) emptyTrashLocked(expectedTokens, preview.fingerprint, preview.issuedAt)
        else purgeTrashLocked(token, immediate, System.currentTimeMillis(), preview.fingerprint, preview.issuedAt)
    }

    // Absent is the old record format. Unrecognized or uncertain states are neither purged nor replayed.
    enum class UndoPhase { LEGACY, PENDING_DELETE, COMMITTED, ROLLING_BACK, RESTORING, COMMITTING_RESTORE, RESTORED }
    private fun phase(data: JsonObject): UndoPhase = if (UNDO_PHASE !in data) UndoPhase.LEGACY else
        UndoPhase.valueOf(data.str(UNDO_PHASE)).also { require(it != UndoPhase.LEGACY) }
    private fun undoRecord(token: String): Pair<File, JsonObject> {
        require(Regex("[a-f0-9-]{36}").matches(token)){"无效撤销token"}
        val record=File(state,"undo/$token.json")
        require(Files.isRegularFile(record.toPath(), NOFOLLOW_LINKS) && record.canonicalFile==record.absoluteFile){"撤销token不存在或已消费"}
        return record to json.parseToJsonElement(record.readText()).jsonObject
    }
    private fun trashRecord(token: String, requirePurgeable: Boolean = true, resumingPurge: Boolean = false): Pair<File,JsonObject> {
        val (record,r)=undoRecord(token)
        validateTrashRecord(token, r, requirePurgeable, resumingPurge)
        return record to r
    }
    private fun validateTrashRecord(token: String, r: JsonObject, requirePurgeable: Boolean, resumingPurge: Boolean = false) {
        require(r.str("kind") in setOf("deleted","overwritten")){"该token不是回收站备份"}
        require(resumingPurge == (MANAGED_PURGE in r)) { "备份已确认永久清理，不可恢复或再次预览" }
        if (requirePurgeable) require(phase(r) in setOf(UndoPhase.LEGACY, UndoPhase.COMMITTED)) { "备份尚未提交或恢复未结束，不可清理" }
        val expected=File(state,"${if(r.str("kind")=="deleted")"trash" else "backup"}/$token").absoluteFile
        require(File(r.str("other")) == expected && expected.canonicalFile == expected &&
            !Files.isSymbolicLink(expected.toPath())){"备份路径异常"}
    }
    fun trashEntries(includeResumableUndo: Boolean = false):List<TrashEntry> = synchronized(lock){
        val dir=File(state,"undo")
        require(dir.canonicalFile==dir.absoluteFile && !java.nio.file.Files.isSymbolicLink(dir.toPath())){"回收站路径异常"}
        val records=if(dir.exists()) dir.listFiles() ?: error("无法读取回收站") else emptyArray()
        records.filter{it.extension=="json"}.mapNotNull{record->
            runCatching {
                val token = record.nameWithoutExtension
                val r = undoRecord(token).second
                if (MANAGED_PURGE in r) {
                    // An interrupted confirmed purge never hides other entries or appears restorable.
                    finishManagedPurge(token)
                    return@runCatching null
                }
                validateTrashRecord(token, r, requirePurgeable = !includeResumableUndo)
                val canPurge = phase(r) in setOf(UndoPhase.LEGACY, UndoPhase.COMMITTED)
                if (!canPurge && phase(r) !in setOf(UndoPhase.RESTORING, UndoPhase.RESTORED) &&
                    !(QUICK_TREE in r && phase(r) == UndoPhase.PENDING_DELETE)) return@runCatching null
                val backup = File(r.str("other"))
                TrashEntry(record.nameWithoutExtension, r.str("kind"), r.str("target"), r.num("created_at",record.lastModified()),
                    TrashTree.capture(backup, hashContents=false, allowMissing=true).bytes, canPurge)
            }.getOrNull()
        }.sortedByDescending{it.createdAt}
    }
    private enum class ManagedPurge { CONFIRMED, PAYLOAD_REMOVED }
    private data class PurgeBackup(val record: File, val data: JsonObject, val tree: TrashTree, val recordFingerprint: String) {
        val fingerprint get() = "$recordFingerprint:${tree.fingerprint}"
        val managed get() = MANAGED_EXPORT in data
        val token get() = record.nameWithoutExtension
        fun checkRecord() = check(TrashTree.capture(record).fingerprint == recordFingerprint) { "回收站条目已变化，请重新预览" }
        fun deleteOrdinary() {
            check(!managed)
            checkRecord()
            tree.delete()
            check(record.delete()) { "备份已删除，但清理撤销记录失败" }
        }
    }
    private fun purgeBackup(record: File, data: JsonObject, hashContents: Boolean = true, allowMissing: Boolean = false): PurgeBackup {
        val backup = File(data.str("other"))
        val tree = if (QUICK_TREE in data) verifiedQuickBackup(backup, data) else TrashTree.capture(backup, hashContents, allowMissing)
        return PurgeBackup(record, data, tree, TrashTree.capture(record).fingerprint)
    }
    private fun prepareManagedPurge(backup: PurgeBackup) {
        backup.checkRecord()
        val data = backup.data
        val publication = managed.read(data.str(MANAGED_EXPORT))
        check(publication.undo == backup.token && data.str("target") == managed.target(publication).path)
        val proof = quickSurvivor(publication, data)
        check(verifiedQuickBackup(File(data.str("other")), data).fingerprint == backup.tree.fingerprint)
        proof.verify(namespace)
        writeSyncUndo(backup.record, JsonObject(data + mapOf(
            MANAGED_PURGE to JsonPrimitive(ManagedPurge.CONFIRMED.name),
            PURGE_PARENT to JsonPrimitive(proof.parent.id),
        )))
    }
    private fun finishManagedPurge(token: String) {
        val (log, read) = trashRecord(token, resumingPurge = true)
        check(MANAGED_EXPORT in read && QUICK_TREE in read && phase(read) == UndoPhase.COMMITTED && read.str("kind") == "deleted")
        val backup = File(read.str("other"))
        val step = ManagedPurge.valueOf(read.str(MANAGED_PURGE))
        val publicationId = read.str(MANAGED_EXPORT)
        val publication = managed.readIfPresent(publicationId)
        if (publication != null) {
            check(publication.undo == token && read.str("target") == managed.target(publication).path)
        } else check(step == ManagedPurge.PAYLOAD_REMOVED) { ManagedDocumentExports.CHANGED }
        val quick = read[QUICK_MOVE]?.jsonObject?.let(QuickMove::read)
        val recorded = read.str(PURGE_PARENT).ifBlank { quick?.trash.orEmpty() }
        // Old confirmations without a binding can only be upgraded from the exact extant payload.
        // In particular, an empty replacement directory is never evidence of a prior unlink.
        val parent = if (recorded.isNotBlank()) namespace.rebind(backup.parentFile, recorded)
            else quickSurvivor(checkNotNull(publication), read).parent
        check(quick == null || quick.trash == parent.id)
        val boundData = JsonObject(read + (PURGE_PARENT to JsonPrimitive(parent.id)))
        val hasPayload = step == ManagedPurge.CONFIRMED && !namespace.absent(parent, backup.name)
        if (hasPayload) {
            val registered = checkNotNull(publication)
            check(managed.reconcile(registered) { quickSurvivor(it, boundData, parent) } == registered)
        }
        val savedCleanup = read[PURGE_STAGE]
        val cleanup = if (publication != null) managed.durablePublishedCleanup(publication).also {
            check(savedCleanup == null || savedCleanup == it.receipt) { ManagedDocumentExports.CHANGED }
        } else managed.durablePublishedCleanup(publicationId, checkNotNull(savedCleanup) { ManagedDocumentExports.CHANGED })
        val data = JsonObject(boundData + (PURGE_STAGE to cleanup.receipt))
        fun verifyAbsent() {
            cleanup.verifyAbsent()
            check(namespace.absent(parent, backup.name)) { ManagedDocumentExports.CHANGED }
        }
        if (step == ManagedPurge.CONFIRMED) {
            if (hasPayload) {
                val proof = quickSurvivor(checkNotNull(publication), data, parent)
                beforeManagedPurge(backup)
                // Persist the staging binding before either of the two receipts can be retired.
                writeSyncUndo(log, data)
                cleanup.verifyAbsent()
                proof.verify(namespace)
                namespace.remove(parent, backup.name, proof.evidence.stamp)
                afterManagedPurge(backup)
            }
        }
        verifyAbsent()
        namespace.sync(parent)
        verifyAbsent()
        // Even an observed PAYLOAD_REMOVED receipt may not have survived its journal sync.
        writeSyncUndo(log, JsonObject(data + (MANAGED_PURGE to JsonPrimitive(ManagedPurge.PAYLOAD_REMOVED.name))))
        val ledgerFence = if (publication != null) {
            managed.forgetPurged(publication, ::verifyAbsent)
            null
        } else managed.syncPurgedLedgerAbsence(publicationId)
        retireUndo(log) {
            ledgerFence?.invoke()
            verifyAbsent()
        }
    }
    fun trashFingerprint(token:String):String=synchronized(lock){val (record,r)=trashRecord(token);purgeBackup(record,r).fingerprint}
    fun trashSummary(token:String):String=synchronized(lock){trashSummary(trashEntries().firstOrNull{it.token==token}?:error("回收站条目不存在"))}
    fun trashSummary(entry: TrashEntry): String =
        "永久删除回收站备份\n原路径：${entry.target}\n备份大小：${entry.bytes} B\nundo_token=${entry.token}\n删除后立即失去恢复能力；释放量以文件系统报告为准。"
    fun purgeTrash(token:String,immediate:Boolean=false,now:Long=System.currentTimeMillis(),expectedFingerprint:String?=null):ToolResult=synchronized(lock){
        purgeTrashLocked(token, immediate, now, expectedFingerprint, null)
    }
    private fun purgeTrashLocked(token: String, immediate: Boolean, now: Long, expectedFingerprint: String?, issuedAt: Long?): ToolResult {
        val (record,r)=trashRecord(token)
        require(immediate || now-r.num("created_at",record.lastModified())>=30L*24*60*60*1000){"保留期30天尚未到期；需要显式永久删除"}
        val backup=purgeBackup(record,r,hashContents=expectedFingerprint!=null)
        require(expectedFingerprint==null || backup.fingerprint==expectedFingerprint){"回收站在确认期间发生变化，请重新预览"}
        val before=fs.workspace.usableSpace
        if (issuedAt != null) TrashConfirmation.requireFresh(issuedAt, clock())
        if (backup.managed) {
            prepareManagedPurge(backup)
            finishManagedPurge(backup.token)
        } else backup.deleteOrdinary()
        return ToolResult("已永久清理备份；该token不可恢复\nbackup_bytes=${backup.tree.bytes} free_bytes_delta=${fs.workspace.usableSpace-before}\nundo_token=$token")
    }
    private fun emptyFingerprint(backups: Map<String, PurgeBackup>): String =
        backups.entries.sortedBy { it.key }.joinToString("|") { "${it.key}:${it.value.fingerprint}" }
    fun trashEmptyFingerprint():String=synchronized(lock){
        emptyFingerprint(trashEntries().associate { entry ->
            val (record,r)=trashRecord(entry.token);entry.token to purgeBackup(record,r)
        })
    }
    fun trashEmptySummary():String=synchronized(lock){trashEmptySummary(trashEntries())}
    fun trashEmptySummary(entries: List<TrashEntry>): String =
        "一键清空回收站\n条目：${entries.size}\n备份合计：${entries.sumOf{it.bytes}} B\n包括30天内可清理的回收和覆盖备份；永久删除不可恢复，不删除原路径上当前存在的文件。"
    fun emptyTrash(expectedTokens:List<String>, expectedFingerprint:String?=null):ToolResult=synchronized(lock){
        emptyTrashLocked(expectedTokens, expectedFingerprint, null)
    }
    private fun emptyTrashLocked(expectedTokens: List<String>, expectedFingerprint: String?, issuedAt: Long?): ToolResult {
        val entries=trashEntries();val current=entries.map{it.token}.sorted()
        require(expectedTokens.sorted()==current){"回收站内容已变化，请重新核对清单"}
        // Finish all validation before removing any exact backup. The existing storage lock covers both.
        val backups=current.associateWith{val (record,r)=trashRecord(it);purgeBackup(record,r,hashContents=expectedFingerprint!=null)}
        require(expectedFingerprint==null || emptyFingerprint(backups)==expectedFingerprint){"回收站在确认期间发生变化，请重新预览"}
        val before=fs.workspace.usableSpace;var purged=0;val failures=mutableListOf<String>()
        if (issuedAt != null) TrashConfirmation.requireFresh(issuedAt, clock())
        // Persist managed authorizations before removing backups. Failed journal writes grant no deletion permission.
        val ready = backups.filter { (token, backup) ->
            !backup.managed || runCatching { prepareManagedPurge(backup) }.onFailure { failures += "$token: ${it.message}" }.isSuccess
        }
        ready.forEach { (token, backup) -> runCatching {
            if (backup.managed) finishManagedPurge(token) else backup.deleteOrdinary()
            purged++
        }.onFailure { failures += "$token: ${it.message}" } }
        return ToolResult("回收站永久清空结果 purged=$purged failed=${failures.size} backup_bytes=${entries.sumOf{it.bytes}} free_bytes_delta=${fs.workspace.usableSpace-before}\n"+
            if(failures.isEmpty())"指定条目已清空；原路径现有文件未修改；不可恢复" else "部分备份清理失败，请重新查看回收站：\n"+failures.joinToString("\n"),failures.isNotEmpty())
    }
    fun purgeExpiredTrash(now:Long=System.currentTimeMillis()):String=synchronized(lock){
        var purged=0;var failed=0
        trashEntries().filter{now-it.createdAt>=30L*24*60*60*1000}.forEach{runCatching{purgeTrash(it.token,now=now);purged++}.onFailure{failed++}}
        "purged=$purged failed=$failed retention_days=30"
    }
    fun recordCreated(path:String):String=synchronized(lock){saveUndo("created",fs.mutable(path),null)}
    /** Atomically replaces an existing file with [bytes]; keeps a backup and returns an undo token. Meant for host tools (Office editing) whose payloads exceed the 4MB tool-write cap. */
    fun overwriteBytes(path:String,bytes:ByteArray):String=synchronized(lock){
        val f=fs.mutable(path);require(f.isFile){"目标文件不存在：${f.path}"}
        require(bytes.size<=MAX_ARCHIVE){"文件超过256MB上限"}
        val token=UUID.randomUUID().toString()
        val backup=File(state,"backup/$token").also{it.parentFile!!.mkdirs();f.copyTo(it)}
        try{
            val tmp=File(f.parentFile,".${f.name}-$token.tmp")
            try{tmp.writeBytes(bytes);java.nio.file.Files.move(tmp.toPath(),f.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING)}finally{tmp.delete()}
        }catch(e:Exception){backup.copyTo(f,true);backup.delete();throw e}
        saveUndo("overwritten",f,backup,token);token
    }
    fun movePreparedDirectoryToTrash(path:String,token:String=UUID.randomUUID().toString(),
                                     pendingCommit: Boolean = false):String=synchronized(lock){
        require(Regex("[a-f0-9-]{36}").matches(token))
        check(!File(state,"undo/$token.json").exists() && !File(state,"trash/$token").exists())
        val source=fs.mutable(path);require(source.isDirectory)
        var count=0
        source.walkTopDown().onFail{_,error->throw error}.forEach{entry->
            require(++count<=MAX_ENTRIES && !java.nio.file.Files.isSymbolicLink(entry.toPath())){"回收目录包含不支持的条目"}
            fs.mutable(entry.path)
        }
        val backup=File(state,"trash/$token");backup.parentFile!!.mkdirs()
        require(backup.canonicalFile==backup.absoluteFile)
        saveUndo("deleted",source,backup,token,if (pendingCommit) UndoPhase.PENDING_DELETE else UndoPhase.LEGACY)
        // If moving fails ambiguously, never discard a pending record or expose its backup for purge.
        try { Files.move(source.toPath(),backup.toPath(),ATOMIC_MOVE) }
        catch (error: Exception) { if (!pendingCommit && Files.notExists(backup.toPath(), NOFOLLOW_LINKS)) File(state,"undo/$token.json").delete(); throw error }
        token
    }

    class DirectoryUndo internal constructor(val target: File, val backup: File, val phase: UndoPhase)
    fun directoryUndo(token: String): DirectoryUndo? = synchronized(lock) {
        val (_, data) = undoRecord(token)
        if (data.str("kind") != "deleted" || QUICK_TREE in data || RESTORE_FILE in data) return@synchronized null
        val p = phase(data)
        val backup = File(trashRecord(token, requirePurgeable = false).second.str("other"))
        if (p == UndoPhase.LEGACY && !Files.isDirectory(backup.toPath(), NOFOLLOW_LINKS)) return@synchronized null
        val target = fs.mutable(data.str("target"))
        require(target == File(data.str("target"))) { "恢复位置发生变化" }
        DirectoryUndo(target, backup, p)
    }

    fun validateDirectoryUndo(token: String) = synchronized(lock) {
        val (_, data) = trashRecord(token, requirePurgeable = false)
        val backup = File(data.str("other"))
        check(data.str("kind") == "deleted" && Files.isDirectory(backup.toPath(), NOFOLLOW_LINKS))
        TrashTree.capture(backup, hashContents = false)  // Reject links before the legacy content check.
        check(fingerprint(backup) == data.str("fingerprint")) { "恢复备份不完整或已变化" }
    }

    fun validateInstalledUndoDirectory(token: String) = synchronized(lock) {
        val (_, data) = trashRecord(token, requirePurgeable = false)
        val undo = checkNotNull(directoryUndo(token))
        check(undo.phase == UndoPhase.RESTORING || undo.phase == UndoPhase.ROLLING_BACK)
        check(data.str(INSTALLED_TREE).isNotEmpty() && TrashTree.capture(undo.target).fingerprint == data.str(INSTALLED_TREE)) {
            "已暂存的恢复目录发生变化，拒绝覆盖；备份保留"
        }
    }

    /** Durable checkpoints; no monitor is held while the caller interacts with Room. */
    fun transitionDirectoryUndo(token: String, from: UndoPhase, to: UndoPhase) = synchronized(lock) {
        val (record, data) = trashRecord(token, requirePurgeable = false)
        val allowed = when (from) {
            UndoPhase.PENDING_DELETE -> to == UndoPhase.COMMITTED || to == UndoPhase.ROLLING_BACK
            UndoPhase.LEGACY, UndoPhase.COMMITTED -> to == UndoPhase.RESTORING
            UndoPhase.RESTORING -> to == UndoPhase.COMMITTING_RESTORE
            UndoPhase.COMMITTING_RESTORE -> to == UndoPhase.RESTORING || to == UndoPhase.RESTORED
            UndoPhase.ROLLING_BACK -> to == UndoPhase.RESTORED
            UndoPhase.RESTORED -> false
        }
        check(allowed && data.str("kind") == "deleted" && phase(data) == from) { "恢复状态已变化；备份保留" }
        check(Files.isDirectory(File(data.str("other")).toPath(), NOFOLLOW_LINKS)) { "目录备份不可用" }
        writeUndo(record, JsonObject(data + (UNDO_PHASE to JsonPrimitive(to.name))))
    }

    /** Build a complete, fenced copy out of sight before installing it at the vacant original path. */
    fun installUndoDirectory(token: String, prepare: (File) -> Unit) = synchronized(lock) {
        val undo = checkNotNull(directoryUndo(token))
        check(undo.phase == UndoPhase.RESTORING || undo.phase == UndoPhase.ROLLING_BACK)
        require(Files.notExists(undo.target.toPath(), NOFOLLOW_LINKS)) { "原位置存在，拒绝覆盖" }
        val stage = Files.createTempDirectory(state.toPath(), "restore-$token-").toFile()
        try {
            val tree = TrashTree.capture(undo.backup)
            tree.copyDirectoryTo(stage)
            prepare(stage)
            check(TrashTree.capture(undo.backup).fingerprint == tree.fingerprint) { "恢复备份发生变化" }
            check(undo.target.parentFile.isDirectory || undo.target.parentFile.mkdirs())
            check(fs.mutable(undo.target.path) == undo.target) { "恢复位置发生变化" }
            val (record, data) = trashRecord(token, requirePurgeable = false)
            writeUndo(record, JsonObject(data + (INSTALLED_TREE to JsonPrimitive(TrashTree.capture(stage).fingerprint))))
            Files.move(stage.toPath(), undo.target.toPath())  // No replace; both paths are in the workspace.
            Unit
        } finally { if (stage.exists()) stage.deleteRecursively() }
    }

    fun finishDirectoryUndo(token: String) = synchronized(lock) {
        val (record, data) = trashRecord(token, requirePurgeable = false)
        check(RESTORE_FILE !in data && QUICK_TREE !in data && data.str("kind") == "deleted" && phase(data) == UndoPhase.RESTORED) {
            "目录恢复尚未完成，备份保留"
        }
        purgeBackup(record, data, hashContents = false, allowMissing = true).deleteOrdinary()
    }
    /** Storage-screen undo only. Other tokens keep using the existing undo entry points. */
    fun restoreWorkspaceItem(token: String): ToolResult = synchronized(lock) {
        require(MANAGED_EXPORT in undoRecord(token).second) { "不是受管导出撤销令牌" }
        restoreToken(token)
    }

    fun restoreToken(token:String,onDeletedDirectoryRestored:(File)->Unit={}):ToolResult = synchronized(lock) {
        restore(token,onDeletedDirectoryRestored)
    }
    private fun restore(token:String,onDeletedDirectoryRestored:(File)->Unit={}):ToolResult {
        val (record,a)=undoRecord(token)
        if (QUICK_TREE in a) {
            validateTrashRecord(token, a, requirePurgeable = false)
            val publication = if (MANAGED_EXPORT in a) managed.read(a.str(MANAGED_EXPORT)).also {
                check(it.undo == token) { ManagedDocumentExports.CHANGED }
            } else null
            restoreQuick(record, a, publication)
            return ToolResult("撤销完成")
        }
        if (RESTORE_FILE in a) {
            validateTrashRecord(token, a, requirePurgeable = false)
            finishRegularRestore(record, a)
            return ToolResult("撤销完成")
        }
        require(phase(a) == UndoPhase.LEGACY) { "会话备份需要按原令牌显式恢复或等待提交确认" }
        val target=fs.mutable(a.str("target"));val other=File(a.str("other"))
        when(a.str("kind")){
            "deleted" -> {
                trashRecord(token)
                if (Files.isRegularFile(other.toPath(), NOFOLLOW_LINKS)) {
                    check(target.path == a.str("target")) { "恢复目标路径发生变化" }
                    startRegularRestore(record, a, other, target)
                    return ToolResult("撤销完成")
                }
                restoreDeleted(other, target, a.str("fingerprint"))
            }
            "overwritten" -> {require(fingerprint(target)==a.str("fingerprint")){ "文件已变化，拒绝撤销覆盖" };require(SafeFileSystem.contains(state.canonicalFile,other.canonicalFile));other.copyTo(target,true);check(other.delete())}
            "created" -> {require(fingerprint(target)==a.str("fingerprint")){"文件已变化，拒绝删除"};check(target.deleteRecursively())}
            "moved" -> {val old=fs.mutable(other.path);require(!old.exists() && fingerprint(target)==a.str("fingerprint"));copyTree(target,old);check(target.deleteRecursively())}
            else -> error("未知逆操作")
        }
        check(record.delete())
        if(a.str("kind")=="deleted" && target.isDirectory)onDeletedDirectoryRestored(target)
        return ToolResult("撤销完成")
    }
    private data class RestoreContainer(val root: String, val name: String, val identity: String) {
        fun encode() = buildJsonObject { put("root", root); put("name", name); put("identity", identity) }
    }
    private data class RegularRestore(val from: String, val to: String, val candidate: String,
        val payload: FileEvidence, val backup: FileEvidence, val container: RestoreContainer? = null) {
        fun encode() = buildJsonObject {
            put("from", from); put("to", to); put("candidate", candidate)
            put("payload", payload.encode()); put("backup", backup.encode())
            container?.let { put("container", it.encode()) }
        }
        companion object {
            fun read(data: JsonObject) = RegularRestore(data.str("from"), data.str("to"), data.str("candidate"),
                FileEvidence.read(data.getValue("payload").jsonObject), FileEvidence.read(data.getValue("backup").jsonObject),
                data["container"]?.jsonObject?.let { RestoreContainer(it.str("root"), it.str("name"), it.str("identity")) })
        }
    }

    private fun startRegularRestore(log: File, data: JsonObject, backup: File, target: File) {
        namespace.requireAvailable()
        val from = namespace.bind(backup.parentFile)
        val to = namespace.bind(target.parentFile)
        require(namespace.absent(to, target.name)) { "原位置存在，拒绝覆盖" }
        val original = namespace.evidence(from, backup.name)
        check(original.sha == data.str("fingerprint")) { "恢复备份不完整或已变化" }
        val base = regularStageBase(to)
        val staging = newRegularContainer(base, to)
        val name = "payload"
        var payload: FileEvidence? = null
        var writingReceipt = false
        try {
            payload = copyRegular(from, backup.name, original, staging, name)
            beforeRestorePublish(staging.entry(name))
            check(fs.mutable(target.path) == target && namespace.matches(staging, name, payload) &&
                namespace.matches(from, backup.name, original)) { "恢复备份不完整或已变化" }
            namespace.syncBoth(staging, to)
            namespace.sync(from)
            val receipt = RegularRestore(from.id, to.id, name, payload, original,
                RestoreContainer(base.id, staging.directory.name, staging.id))
            val attempt = JsonObject(data.inPhase(UndoPhase.RESTORING) + (RESTORE_FILE to receipt.encode()))
            writingReceipt = true // A write failure can occur *after* the private journal is replaced.
            writeSyncUndo(log, attempt)
            finishRegularRestore(log, attempt)
        } finally {
            if (!writingReceipt) payload?.let {
                runCatching {
                    if (namespace.matches(staging, name, it)) {
                        namespace.remove(staging, name, it.stamp)
                        namespace.sync(staging)
                        removeEmptyContainer(base, staging)
                    }
                }
            }
        }
    }

    private fun finishRegularRestore(log: File, data: JsonObject) {
        namespace.requireAvailable()
        val step = phase(data)
        require(data.str("kind") == "deleted" && step in setOf(UndoPhase.RESTORING, UndoPhase.RESTORED))
        val receipt = RegularRestore.read(data.getValue(RESTORE_FILE).jsonObject)
        val container = receipt.container
        require((if (container == null) RESTORE_STAGE_NAME.matches(receipt.candidate)
            else RESTORE_ID.matches(container.name) && receipt.candidate == "payload") &&
            receipt.payload.sha == data.str("fingerprint") && receipt.backup.sha == receipt.payload.sha &&
            receipt.backup.bytes == receipt.payload.bytes && receipt.backup.stamp != receipt.payload.stamp)
        val backup = File(data.str("other"))
        val target = fs.mutable(data.str("target"))
        check(target.path == data.str("target"))
        val from = namespace.rebind(backup.parentFile, receipt.from)
        val to = namespace.rebind(target.parentFile, receipt.to)
        val base = container?.let { namespace.rebind(File(state, "regular-restore"), it.root) }
        val stage = if (container == null) from else namespace.rebind(checkNotNull(base).entry(container.name), container.identity)
        val name = receipt.candidate
        fun verifyInstalled() {
            check(fs.mutable(target.path) == target && namespace.absent(stage, name) &&
                namespace.matches(to, target.name, receipt.payload)) { "恢复结果未确认，已保留回收站记录" }
        }
        if (step == UndoPhase.RESTORING) {
            check(namespace.matches(from, backup.name, receipt.backup)) { "恢复备份发生变化" }
            if (!namespace.absent(stage, name)) {
                check(namespace.matches(stage, name, receipt.payload)) { "恢复暂存发生变化" }
                require(namespace.absent(to, target.name)) { "原位置存在，拒绝覆盖" }
                if (container == null) {
                    // An intact candidate proves the old attempt did not consume it. Restage
                    // from the verified backup, never retry the old cross-mount layout.
                    startRegularRestore(log, data, backup, target)
                    runCatching {
                        namespace.remove(stage, name, receipt.payload.stamp)
                        namespace.sync(stage)
                    }
                    return
                }
                check(namespace.sameMount(stage, to)) { RESTORE_UNAVAILABLE }
                // Also fence a prior attempt whose journal write threw after replacement but before fsync.
                writeSyncUndo(log, data)
                check(namespace.matches(stage, name, receipt.payload) && namespace.matches(from, backup.name, receipt.backup))
                requireMoved(namespace.move(stage, name, receipt.payload.stamp, to, target.name))
            }
        }
        namespace.syncBoth(stage, to)
        namespace.sync(from)
        verifyInstalled()
        writeSyncUndo(log, data.inPhase(UndoPhase.RESTORED))
        verifyInstalled()
        if (!namespace.absent(from, backup.name)) {
            check(namespace.matches(from, backup.name, receipt.backup)) { "恢复备份或目标发生变化" }
            verifyInstalled()
            namespace.remove(from, backup.name, receipt.backup.stamp)
            namespace.sync(from)
        }
        retireUndo(log) { verifyInstalled(); check(namespace.absent(from, backup.name)) }
        if (base != null) runCatching { removeEmptyContainer(base, stage) }
    }

    private fun restoreDeleted(backup: File, target: File, expected: String) {
        require(Files.notExists(target.toPath(), NOFOLLOW_LINKS)) { "原位置存在，拒绝覆盖" }
        require(Files.isDirectory(backup.toPath(), NOFOLLOW_LINKS)) { "恢复备份不可用" }
        val tree = TrashTree.capture(backup)
        check(fingerprint(backup) == expected) { "恢复备份不完整或已变化" }
        val parent = checkNotNull(target.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        // Stage on the target volume, then publish a complete copy; never copy into the live name.
        val container = Files.createTempDirectory(parent.toPath(), ".restore-").toFile()
        val staged = File(container, "payload")
        try {
            Files.createDirectory(staged.toPath())
            tree.copyDirectoryTo(staged)
            beforeRestorePublish(staged)
            check(fingerprint(staged) == expected && TrashTree.capture(backup).fingerprint == tree.fingerprint) {
                "恢复备份不完整或已变化"
            }
            check(fs.mutable(target.path) == target)
            require(Files.notExists(target.toPath(), NOFOLLOW_LINKS)) { "原位置存在，拒绝覆盖" }
            Files.move(staged.toPath(), target.toPath())  // Existing directory path; never used for regular files.
            tree.delete()
        } finally {
            // Only the stage allocated by this invocation; never enumerate abandoned prefixes.
            runCatching { TrashTree.capture(staged, allowMissing = true).delete() }
            runCatching { Files.delete(container.toPath()) }
        }
    }
    companion object {
        private val OPERATION_LOCK=Any()
        private const val UNDO_PHASE = "directory_undo_phase"
        private const val QUICK_ITEMS = "quick-published"
        private const val MANAGED_PURGE = "managed_export_purge"
        private const val PURGE_PARENT = "managed_purge_parent"
        private const val PURGE_STAGE = "managed_purge_stage"
        private const val MANAGED_EXPORT = "managed_document_export"
        private const val QUICK_MOVE = "quick_move_v2"
        private const val RESTORE_FILE = "regular_restore_v2"
        private const val RESTORE_UNAVAILABLE = "当前存储不支持受保护的原子恢复；原文件或回收站备份已保留 (FILE_NAMESPACE_RESTORE_UNAVAILABLE)"
        private val RESTORE_ID = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
        private val RESTORE_STAGE_NAME = Regex("[a-f0-9-]{36}\\.restore-part")
        private const val QUICK_TREE = "quick_inode_fingerprint"
        private const val INSTALLED_TREE = "installed_directory_fingerprint"
        const val MAX_ARCHIVE=256L*1024*1024;const val MAX_ENTRIES=4096
        val PARAMS="""{"type":"object","properties":{"path":{"type":"string"},"destination":{"type":"string"},"name":{"type":"string"},"content":{"type":"string"},"base64":{"type":"string"},"offset":{"type":"integer"},"length":{"type":"integer"},"overwrite":{"type":"boolean"},"to_trash":{"type":"boolean"},"undo_token":{"type":"string"},"confirm_permanent":{"type":"boolean"},"expected_tokens":{"type":"array","items":{"type":"string"}}}}"""
        fun hash(f:File):String {val d=MessageDigest.getInstance("SHA-256");f.inputStream().use { input ->val b=ByteArray(65536);while(true){val n=input.read(b);if(n<0)break;d.update(b,0,n)} };return d.digest().joinToString(""){"%02x".format(it)}}
    }
}
internal fun JsonObject.str(key:String,default:String="")=this[key]?.jsonPrimitive?.contentOrNull ?: default
internal fun JsonObject.num(key:String,default:Long=0)=this[key]?.jsonPrimitive?.longOrNull ?: default
