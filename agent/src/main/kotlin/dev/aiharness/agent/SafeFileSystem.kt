package dev.aiharness.agent

import dev.aiharness.core.engine.ManagedWorkspacePaths
import java.io.File

/** Every operation resolves again; the host supplies live permission-dependent roots. */
class SafeFileSystem(
    val workspace: File,
    private val writableRoots: () -> List<File> = { emptyList() },
    private val readOnlyRoots: () -> List<File> = { emptyList() },
) {
    fun resolve(path: String, write: Boolean = false): File {
        require(!path.contains('\u0000')) { "路径含 NUL" }
        require(path.replace('\\', '/').split('/').none { it == ".." }) { "拒绝 .. 路径" }
        val candidate = File(path).let { if (it.isAbsolute) it else File(workspace, path) }
        val file = candidate.canonicalFile
        val writable = listOf(workspace) + writableRoots()
        val roots = if (write) writable else writable + readOnlyRoots()
        require(roots.any { contains(it.canonicalFile, file) }) { "路径未授权；请先使用 permission_request，或选择文件导入工作目录" }
        val state = File(workspace.canonicalFile, ".tool-state")
        require(!state.toPath().let { candidate.absoluteFile.toPath().normalize().startsWith(it) } &&
            !contains(state.canonicalFile, file)) { "工具状态目录不可直接访问" }
        if (write) {
            require(!ManagedWorkspacePaths.affectsManaged(workspace.toPath(), candidate.toPath()) &&
                !ManagedWorkspacePaths.affectsManaged(workspace.canonicalFile.toPath(), file.toPath())) {
                "受管导出不可直接修改；请从设置的存储空间管理移入回收站"
            }
        }
        // Android/data and Android/obb are not made accessible by all-files permission.
        require(!Regex("(^|/)Android/(data|obb)(/|$)", RegexOption.IGNORE_CASE).containsMatchIn(file.invariantSeparatorsPath)) { "无 root 不访问其他应用私有目录" }
        return file
    }

    fun mutable(path: String): File = resolve(path, true).also { target ->
        require((listOf(workspace) + writableRoots()).none { it.canonicalFile == target }) { "不能修改授权根目录" }
        require(!contains(File(workspace, ".tool-state").canonicalFile, target)) { "工具状态目录不可直接修改" }
    }

    companion object {
        fun contains(root: File, child: File): Boolean = child == root || child.path.startsWith(root.path + File.separator)
        const val READ_BYTES = 512 * 1024
        const val WRITE_BYTES = 4 * 1024 * 1024
    }
}
