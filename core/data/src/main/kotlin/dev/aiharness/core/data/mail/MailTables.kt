package dev.aiharness.core.data.mail

import androidx.room.*

@Entity(tableName = "mail_accounts")
internal data class MailAccountRow(
    @PrimaryKey val id: String,
    val alias: String,
    val address: String,
    val preset: String,
    @ColumnInfo(name = "key_ref") val keyRef: String,
    @ColumnInfo(name = "oauth_client_id") val oauthClientId: String?,
    @ColumnInfo(name = "oauth_redirect_uri") val oauthRedirectUri: String?,
)

@Entity(tableName = "mail_headers", indices = [Index(value = ["account_id", "folder", "remote_id"], unique = true)],
    foreignKeys = [ForeignKey(entity = MailAccountRow::class, parentColumns = ["id"], childColumns = ["account_id"], onDelete = ForeignKey.CASCADE)])
internal data class MailHeaderRow(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "rowid") val rowId: Long = 0,
    @ColumnInfo(name = "account_id") val accountId: String,
    val folder: String,
    @ColumnInfo(name = "remote_id") val remoteId: String,
    val subject: String,
    val sender: String,
    @ColumnInfo(name = "received_at") val receivedAt: Long,
    @ColumnInfo(name = "is_read") val isRead: Boolean,
    @ColumnInfo(name = "internet_message_id") val internetMessageId: String?,
    @ColumnInfo(name = "reply_to") val replyTo: String?,
)

@Entity(tableName = "mail_sync_cursors", primaryKeys = ["account_id", "folder"],
    foreignKeys = [ForeignKey(entity = MailAccountRow::class, parentColumns = ["id"], childColumns = ["account_id"], onDelete = ForeignKey.CASCADE)])
internal data class MailCursorRow(
    @ColumnInfo(name = "account_id") val accountId: String,
    val folder: String,
    @ColumnInfo(name = "uid_validity") val uidValidity: Long? = null,
    @ColumnInfo(name = "last_uid") val lastUid: Long = 0,
    @ColumnInfo(name = "graph_link") val graphLink: String? = null,
    @ColumnInfo(name = "error_code") val errorCode: String? = null,
    @ColumnInfo(name = "failures") val failures: Int = 0,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0,
)

/** Isolated from the shared library index: mail must never surface via library_search. */
@Fts4
@Entity(tableName = "mail_index")
internal data class MailIndexRow(
    @PrimaryKey @ColumnInfo(name = "rowid") val rowId: Long,
    val subject: String,
    val sender: String,
    val body: String,
)

internal data class IndexedMail(@Embedded val header: MailHeaderRow, val body: String)

@Dao
internal interface MailDao {
    @Query("SELECT COUNT(*) FROM mail_headers WHERE is_read = 0") suspend fun localUnreadCount(): Int
    @Query("SELECT subject FROM mail_headers WHERE is_read = 0 ORDER BY received_at DESC, rowid DESC LIMIT :limit")
    suspend fun localUnreadSubjects(limit: Int): List<String>

    @Insert suspend fun insertAccount(row: MailAccountRow)
    @Query("SELECT * FROM mail_accounts WHERE id = :id") suspend fun account(id: String): MailAccountRow?
    @Query("SELECT * FROM mail_accounts ORDER BY alias, id") suspend fun accounts(): List<MailAccountRow>
    @Query("DELETE FROM mail_accounts WHERE id = :id") suspend fun deleteAccount(id: String)
    @Query("DELETE FROM mail_index WHERE rowid IN (SELECT rowid FROM mail_headers WHERE account_id = :id)")
    suspend fun deleteAccountIndex(id: String)
    @Query("UPDATE mail_headers SET is_read = 1 WHERE account_id = :id AND folder = :folder AND remote_id = :remoteId")
    suspend fun markLocalRead(id: String, folder: String, remoteId: String): Int
    @Query("SELECT folder FROM mail_sync_cursors WHERE account_id = :id ORDER BY folder")
    suspend fun syncedFolders(id: String): List<String>
    @Query("SELECT * FROM mail_sync_cursors WHERE account_id = :id ORDER BY updated_at DESC, folder LIMIT 1")
    suspend fun latestCursor(id: String): MailCursorRow?

    @Insert suspend fun insertHeader(row: MailHeaderRow): Long
    @Update suspend fun updateHeader(row: MailHeaderRow)
    @Query("SELECT * FROM mail_headers WHERE account_id=:account AND folder=:folder AND remote_id=:remoteId")
    suspend fun header(account: String, folder: String, remoteId: String): MailHeaderRow?
    @Query("DELETE FROM mail_headers WHERE rowid=:rowId") suspend fun deleteHeader(rowId: Long)
    @Query("SELECT rowid FROM mail_headers WHERE account_id=:account AND folder=:folder") suspend fun folderRows(account: String, folder: String): List<Long>
    @Query("DELETE FROM mail_headers WHERE account_id=:account AND folder=:folder") suspend fun deleteFolder(account: String, folder: String)
    @Query("SELECT * FROM mail_headers WHERE account_id=:account AND (:folder IS NULL OR folder=:folder) ORDER BY received_at DESC,rowid DESC LIMIT :limit OFFSET :offset")
    suspend fun list(account: String, folder: String?, limit: Int, offset: Int): List<MailHeaderRow>

    @Insert suspend fun insertIndex(row: MailIndexRow)
    @Query("DELETE FROM mail_index WHERE rowid=:rowId") suspend fun deleteIndex(rowId: Long)
    @Query("SELECT h.*, i.body FROM mail_headers h JOIN mail_index i ON i.rowid=h.rowid WHERE h.account_id=:account AND h.folder=:folder AND h.remote_id=:remoteId")
    suspend fun indexed(account: String, folder: String, remoteId: String): IndexedMail?
    @Query("""SELECT h.*, i.body FROM mail_headers h JOIN mail_index i ON i.rowid=h.rowid
        WHERE h.account_id=:account AND (:folder IS NULL OR h.folder=:folder) AND mail_index MATCH :expression
        ORDER BY (instr(lower(h.subject),lower(:literal)) > 0) DESC, h.received_at DESC, h.rowid DESC LIMIT :limit""")
    suspend fun ftsSearch(account: String, expression: String, literal: String, limit: Int, folder: String?): List<IndexedMail>
    // Same bound substring supplement as file_search (including Chinese and words within tokens).
    @Query("""SELECT h.*, i.body FROM mail_headers h JOIN mail_index i ON i.rowid=h.rowid WHERE h.account_id=:account
        AND (:folder IS NULL OR h.folder=:folder)
        AND (instr(lower(h.subject),lower(:literal))>0 OR instr(lower(h.sender),lower(:literal))>0 OR instr(lower(i.body),lower(:literal))>0)
        ORDER BY (instr(lower(h.subject),lower(:literal)) > 0) DESC, h.received_at DESC, h.rowid DESC LIMIT :limit""")
    suspend fun literalSearch(account: String, literal: String, limit: Int, folder: String?): List<IndexedMail>

    @Query("SELECT * FROM mail_sync_cursors WHERE account_id=:account AND folder=:folder") suspend fun cursor(account: String, folder: String): MailCursorRow?
    @Upsert suspend fun saveCursor(row: MailCursorRow)
}
