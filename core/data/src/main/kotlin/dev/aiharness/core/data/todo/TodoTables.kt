package dev.aiharness.core.data.todo

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "todos", indices = [Index(value = ["deleted_at", "due_at"])])
internal data class TodoRow(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "details_json") val detailsJson: String,
    @ColumnInfo(name = "due_at") val dueAt: Long?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "completed_at") val completedAt: Long?,
    @ColumnInfo(name = "deleted_at") val deletedAt: Long?,
    @ColumnInfo(name = "row_version") val version: Long,
)

/** The before-image stays internal to Room and is cleared when the token is consumed. */
@Entity(tableName = "todo_changes")
internal data class TodoChangeRow(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "todo_id") val todoId: String,
    val action: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "after_version") val afterVersion: Long,
    @ColumnInfo(name = "before_json") val beforeJson: String?,
    @ColumnInfo(name = "consumed_at") val consumedAt: Long? = null,
)

@Dao
internal interface TodoDao {
    @Insert suspend fun insert(row: TodoRow)
    @Insert suspend fun recordChange(change: TodoChangeRow)

    @Query("SELECT * FROM todos WHERE id = :id")
    suspend fun byId(id: String): TodoRow?

    @Query("SELECT * FROM todos WHERE deleted_at IS NULL ORDER BY due_at IS NULL, due_at, created_at, id")
    fun observeTodos(): Flow<List<TodoRow>>

    @Query("SELECT * FROM todos WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC, id")
    fun observeTrash(): Flow<List<TodoRow>>

    @Query("""SELECT * FROM todos WHERE deleted_at IS NULL AND (completed_at IS NOT NULL) = :completed
        ORDER BY due_at IS NULL, due_at, created_at, id LIMIT :limit OFFSET :offset""")
    suspend fun pageActive(completed: Boolean, offset: Int, limit: Int): List<TodoRow>

    @Query("SELECT * FROM todos WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC, id LIMIT :limit OFFSET :offset")
    suspend fun pageTrash(offset: Int, limit: Int): List<TodoRow>

    @Query("""UPDATE todos SET details_json = :details, due_at = :dueAt, updated_at = :updatedAt,
        completed_at = :completedAt, deleted_at = :deletedAt, row_version = row_version + 1
        WHERE id = :id AND row_version = :expectedVersion""")
    suspend fun replace(
        id: String, expectedVersion: Long, details: String, dueAt: Long?, updatedAt: Long,
        completedAt: Long?, deletedAt: Long?,
    ): Int

    @Query("SELECT * FROM todo_changes WHERE id = :token AND todo_id = :id AND action IN ('CREATE', 'UPDATE', 'COMPLETE', 'DELETE', 'RESTORE')")
    suspend fun findUndo(id: String, token: String): TodoChangeRow?

    @Query("UPDATE todo_changes SET consumed_at = :at, before_json = NULL WHERE id = :token AND consumed_at IS NULL")
    suspend fun consumeUndo(token: String, at: Long): Int
}
