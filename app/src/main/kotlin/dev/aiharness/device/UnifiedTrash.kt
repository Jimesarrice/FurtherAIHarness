package dev.aiharness.device

import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.data.todo.Todo
import dev.aiharness.core.data.todo.TodoMutation
import dev.aiharness.core.data.todo.TodoRepository
import dev.aiharness.device.video.VideoStudio
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** UI-only adapter; no independent trash catalog and no session-archive dependency. */
internal class UnifiedTrash @Inject constructor(
    private val host: AndroidHostTools,
    private val projects: ApkProjectWorkspace,
    private val studio: VideoStudio,
    private val todos: TodoRepository,
) {
    enum class Section { FILES, PROJECTS, VIDEOS, TODOS }
    sealed interface Entry {
        val section: Section
        val token: String
        val title: String
        val deletedAt: Long
        val canRestore: Boolean get() = true
        val canPurge: Boolean get() = true

        data class Backup(val source: FileOperations.TrashEntry) : Entry {
            override val section get() = Section.FILES
            override val token get() = source.token
            override val title get() = File(source.target).name
            override val deletedAt get() = source.createdAt
            override val canPurge get() = source.canPurge
        }
        data class Project(val source: ProjectTrash.Entry) : Entry {
            override val section get() = if (source.kind == ProjectTrash.Kind.APK) Section.PROJECTS else Section.VIDEOS
            override val token get() = source.token
            override val title get() = source.title
            override val deletedAt get() = source.deletedAt
            override val canRestore get() = source.canRestore
        }
        data class Task(val source: Todo) : Entry {
            override val section get() = Section.TODOS
            override val token get() = source.id
            override val title get() = source.details.title
            override val deletedAt get() = checkNotNull(source.deletedAt)
        }
    }

    sealed interface Preview {
        val section: Section
        val entries: List<Entry>
        val isPartition: Boolean
        data class Files(val value: FileOperations.TrashPreview) : Preview {
            override val section get() = Section.FILES
            override val entries = value.entries.map { Entry.Backup(it) }
            override val isPartition get() = value.isPartition
        }
        data class Projects(override val section: Section, val value: ProjectTrash.Preview) : Preview {
            override val entries = value.entries.map { Entry.Project(it) }
            override val isPartition get() = value.isPartition
        }
    }

    sealed interface Outcome {
        data object Restored : Outcome
        data class FileResult(val result: ToolResult) : Outcome
        data class Purged(val result: ProjectTrash.Result) : Outcome
        data class TodoRejected(val reason: TodoMutation.Rejected) : Outcome
    }

    val todoEntries = todos.observeTrash().map { rows -> rows.map { Entry.Task(it) } }

    suspend fun entries(section: Section): List<Entry> = when (section) {
        Section.FILES -> withContext(Dispatchers.IO) { host.files.trashEntries(includeResumableUndo = true).distinctBy { it.token }.map { Entry.Backup(it) } }
        Section.PROJECTS -> projects.trashRows(ProjectTrash.Kind.APK).map { Entry.Project(it) }
        Section.VIDEOS -> studio.store.trashRows().map { Entry.Project(it) }
        Section.TODOS -> error("Todo trash uses observeTrash")
    }

    suspend fun preview(section: Section, entry: Entry?): Preview {
        require(entry == null || entry.section == section)
        return when (section) {
            Section.FILES -> withContext(Dispatchers.IO) { Preview.Files(host.files.previewTrash(entry?.token)) }
            Section.PROJECTS -> Preview.Projects(section, projects.previewTrash(ProjectTrash.Kind.APK, (entry as Entry.Project?)?.source))
            Section.VIDEOS -> studio.whileIdle { Preview.Projects(section, studio.store.previewTrash((entry as Entry.Project?)?.source)) }
            Section.TODOS -> error("Todo trash is restore-only")
        }
    }

    suspend fun purge(preview: Preview): Outcome = when (preview) {
        is Preview.Files -> withContext(Dispatchers.IO) { Outcome.FileResult(host.purgeConfirmedTrashFiles(preview.value)) }
        is Preview.Projects -> Outcome.Purged(when (preview.section) {
            Section.PROJECTS -> projects.purgeTrash(ProjectTrash.Kind.APK, preview.value)
            Section.VIDEOS -> studio.whileIdle { studio.store.purgeTrash(preview.value) }
            else -> error("Wrong project trash section")
        })
    }

    suspend fun restore(entry: Entry): Outcome = when (entry) {
        is Entry.Backup -> withContext(Dispatchers.IO) { Outcome.FileResult(host.restoreTrashFile(entry.token)) }
        is Entry.Project -> {
            if (entry.section == Section.PROJECTS) projects.restoreTrash(ProjectTrash.Kind.APK, entry.source)
            else studio.whileIdle { studio.store.restoreTrash(entry.source) }
            Outcome.Restored
        }
        is Entry.Task -> when (val result = todos.restore(entry.token, entry.source.version)) {
            is TodoMutation.Applied -> Outcome.Restored // The existing reminder coordinator observes the Room update.
            is TodoMutation.Rejected -> Outcome.TodoRejected(result)
        }
    }
}
