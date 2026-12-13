package dev.aiharness.core.engine

import java.nio.file.Path

/** Reserved workspace namespace; readers are not restricted by this policy. */
object ManagedWorkspacePaths {
    const val DIRECTORY = "exports/managed"

    /** Mutating an ancestor can remove or replace the entire namespace. Siblings are independent. */
    fun affectsManaged(root: Path, target: Path): Boolean {
        val managed = root.toAbsolutePath().normalize().resolve(DIRECTORY)
        val path = target.toAbsolutePath().normalize()
        return path.startsWith(managed) || managed.startsWith(path)
    }
}
