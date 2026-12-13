package dev.aiharness.core.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Ignore
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.aiharness.core.data.settings.ProviderGenerationOptions

/**
 * Room v1 实体：逐字段对计划书 §5 的数据模型落地，不增不减。
 *
 * 约定：
 * - 主键一律 String（UUID），便于导出/合并与跨设备备份（P1）；events 例外，用自增 Long。
 * - 时间戳一律 Long（epoch millis），不用 Date：Room 存 Long 最省事且无时区歧义。
 * - 复杂结构（能力档案/工具集/设置/转写）一律存 JSON 字符串，
 *   由上层用 kotlinx.serialization 解析。数据库不承担结构演进，投影层承担。
 * - 密钥**只存 keyRef**（引用名），明文在 Keystore 里（计划书 §6.1）。
 */

@Entity(tableName = "providers", ignoredColumns = ["generationOptions"])
data class ProviderEntity @Ignore constructor(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo(name = "api_type") val apiType: String,
    @ColumnInfo(name = "base_url") val baseUrl: String,
    /** Keystore 引用名；永不是明文密钥。 */
    @ColumnInfo(name = "key_ref") val keyRef: String?,
    @ColumnInfo(name = "headers_json") val headersJson: String = "{}",
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /** Snapshot joined by ProviderRepository from DataStore. */
    val generationOptions: ProviderGenerationOptions,
) {
    constructor(
        id: String,
        name: String,
        apiType: String,
        baseUrl: String,
        keyRef: String?,
        headersJson: String = "{}",
        createdAt: Long,
    ) : this(id, name, apiType, baseUrl, keyRef, headersJson, createdAt, ProviderGenerationOptions())
}

@Entity(
    tableName = "models",
    foreignKeys = [ForeignKey(
        entity = ProviderEntity::class,
        parentColumns = ["id"],
        childColumns = ["provider_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("provider_id"), Index(value = ["provider_id", "model_id"], unique = true)],
)
data class ModelEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "provider_id") val providerId: String,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "capabilities_json") val capabilitiesJson: String = "{}",
    @ColumnInfo(name = "user_overrides_json") val userOverridesJson: String = "{}",
    val enabled: Boolean = true,
    @ColumnInfo(name = "added_at") val addedAt: Long,
)

@Entity(tableName = "assistants")
data class AssistantEntity(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo(name = "system_prompt") val systemPrompt: String,
    @ColumnInfo(name = "default_model_ref") val defaultModelRef: String?,
    /** 05 分册 §1 的 wireKey：off/low/medium/high/xhigh/max */
    @ColumnInfo(name = "thinking_level") val thinkingLevel: String = "medium",
    @ColumnInfo(name = "tool_set_json") val toolSetJson: String = "[]",
    @ColumnInfo(name = "context_limit") val contextLimit: Int = 8192,
    @ColumnInfo(name = "preset_id") val presetId: String?,
)

@Entity(tableName = "session_groups")
data class SessionGroupEntity(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "manual_position") val manualPosition: Int? = null,
)

@Entity(
    tableName = "sessions",
    foreignKeys = [
        ForeignKey(
            entity = AssistantEntity::class,
            parentColumns = ["id"],
            childColumns = ["assistant_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
        ForeignKey(
            entity = SessionGroupEntity::class,
            parentColumns = ["id"],
            childColumns = ["group_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [Index("assistant_id"), Index("updated_at"), Index("group_id")],
)
@kotlinx.serialization.Serializable
data class SessionEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "assistant_id") val assistantId: String?,
    val title: String,
    @ColumnInfo(name = "model_ref") val modelRef: String?,
    @ColumnInfo(name = "settings_json") val settingsJson: String = "{}",
    val pinned: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "draft_text", defaultValue = "''") val draftText: String = "",
    @ColumnInfo(name = "temporary", defaultValue = "0") val temporary: Boolean = false,
    @ColumnInfo(name = "group_id") val groupId: String? = null,
    @ColumnInfo(name = "manual_position") val manualPosition: Int? = null,
    @ColumnInfo(name = "last_used_at", defaultValue = "0") val lastUsedAt: Long = updatedAt,
)

/** Index of published archives; deliberately outlives the active session and its group. */
@Entity(tableName = "session_archives", indices = [Index(value = ["file_name"], unique = true)])
data class SessionArchiveEntity(
    @PrimaryKey @ColumnInfo(name = "session_id") val sessionId: String,
    val title: String,
    @ColumnInfo(name = "archived_at") val archivedAt: Long,
    /** ZIP basename in the app-private archive directory, not an absolute path. */
    @ColumnInfo(name = "file_name") val fileName: String,
    @ColumnInfo(name = "format_version") val formatVersion: Int,
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long,
    val sha256: String,
)

/**
 * append-only 事件日志：会话的唯一真相（计划书 §3.4，DSH 铁律）。
 *
 * (sessionId, seq) 唯一：seq 由投影层在事务内取 max+1，保证同一会话内严格有序。
 * DAO 只暴露 insert 与查询，**不提供 update/delete**，从 API 层面杜绝改写历史。
 */
@Entity(
    tableName = "events",
    foreignKeys = [ForeignKey(
        entity = SessionEntity::class,
        parentColumns = ["id"],
        childColumns = ["session_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["session_id", "seq"], unique = true), Index("session_id")],
)
@kotlinx.serialization.Serializable
data class EventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "session_id") val sessionId: String,
    val seq: Int,
    /** user/message、assistant/step、tool/approval、model/selection、compaction/…、llm/retry、turn/end 等 */
    val type: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(tableName = "documents", indices = [Index("folder_id")])
@kotlinx.serialization.Serializable
data class DocumentEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "folder_id") val folderId: String?,
    val title: String,
    @ColumnInfo(name = "content_md") val contentMd: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "doc_versions",
    foreignKeys = [ForeignKey(
        entity = DocumentEntity::class,
        parentColumns = ["id"],
        childColumns = ["doc_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["doc_id", "version"], unique = true)],
)
@kotlinx.serialization.Serializable
data class DocVersionEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "doc_id") val docId: String,
    val version: Int,
    @ColumnInfo(name = "content_md") val contentMd: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(tableName = "meetings")
@kotlinx.serialization.Serializable
data class MeetingEntity(
    @PrimaryKey val id: String,
    val title: String,
    /** 应用私有目录内的相对路径；音频默认不出设备（计划书 §6.6）。 */
    @ColumnInfo(name = "audio_path") val audioPath: String?,
    @ColumnInfo(name = "transcript_json") val transcriptJson: String = "[]",
    @ColumnInfo(name = "summary_md") val summaryMd: String = "",
    /** recording | transcribing | summarizing | done | failed */
    val status: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(tableName = "library_items", indices = [Index("type")])
data class LibraryItemEntity(
    @PrimaryKey val id: String,
    /** pdf | docx | md | txt | url */
    val type: String,
    val uri: String,
    val title: String,
    @ColumnInfo(name = "tags_json") val tagsJson: String = "[]",
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(
    tableName = "chunks",
    foreignKeys = [ForeignKey(
        entity = LibraryItemEntity::class,
        parentColumns = ["id"],
        childColumns = ["item_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["item_id", "seq"], unique = true)],
)
data class ChunkEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "item_id") val itemId: String,
    val seq: Int,
    val text: String,
    /** P0 存 Room BLOB；P2 换 sqlite-vec/ObjectBox（计划书 §2.2）。 */
    @ColumnInfo(name = "embedding_blob") val embeddingBlob: ByteArray? = null,
    @ColumnInfo(name = "token_count") val tokenCount: Int = 0,
) {
    // ByteArray 是引用相等，data class 默认 equals/hashCode 会让「同内容不同实例」判不等，
    // 迁移测试与 diff 都会踩坑，故显式按内容比较。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChunkEntity) return false
        return id == other.id && itemId == other.itemId && seq == other.seq &&
            text == other.text && tokenCount == other.tokenCount &&
            embeddingBlob.contentEquals(other.embeddingBlob)
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + itemId.hashCode()
        r = 31 * r + seq
        r = 31 * r + text.hashCode()
        r = 31 * r + tokenCount
        r = 31 * r + (embeddingBlob?.contentHashCode() ?: 0)
        return r
    }
}

@Entity(tableName = "downloads", indices = [Index("status")])
data class DownloadEntity(
    @PrimaryKey val id: String,
    val url: String,
    @ColumnInfo(name = "file_path") val filePath: String,
    /** 断点续传偏移；配合 etag 做 If-Range（计划书 §2.2 / 01 分册 §6）。 */
    val offset: Long = 0,
    val etag: String? = null,
    val total: Long = 0,
    /** pending | running | paused | verifying | done | failed */
    val status: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)