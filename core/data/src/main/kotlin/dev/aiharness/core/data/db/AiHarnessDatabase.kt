package dev.aiharness.core.data.db

import dev.aiharness.core.data.automation.*
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.aiharness.core.data.mail.MailAccountRow
import dev.aiharness.core.data.mail.MailCursorRow
import dev.aiharness.core.data.mail.MailDao
import dev.aiharness.core.data.mail.MailHeaderRow
import dev.aiharness.core.data.mail.MailIndexRow
import dev.aiharness.core.data.todo.TodoChangeRow
import dev.aiharness.core.data.todo.TodoDao
import dev.aiharness.core.data.todo.TodoRow
import dev.aiharness.core.data.todo.TodoReminderDao
import dev.aiharness.core.data.todo.TodoReminderRow

/**
 * 应用数据库 v7：新增会话分组、显示序位与独立归档索引。
 *
 * exportSchema = true：schema JSON 落到 core/data/schemas/，
 * 是后续手写 Migration 与迁移测试的唯一依据（计划书 §5「迁移全量手写 + 测试」）。
 * v1 → v2 添加草稿与临时状态；显式迁移保留原会话，旧行不参与临时会话自动清理。
 */
@Database(
    entities = [
        ProviderEntity::class,
        ModelEntity::class,
        AssistantEntity::class,
        SessionEntity::class,
        SessionGroupEntity::class,
        SessionArchiveEntity::class,
        EventEntity::class,
        DocumentEntity::class,
        DocVersionEntity::class,
        MeetingEntity::class,
        LibraryItemEntity::class,
        ChunkEntity::class,
        DownloadEntity::class,
        TodoRow::class,
        TodoChangeRow::class,
        TodoReminderRow::class,
        MailAccountRow::class,
        MailHeaderRow::class,
        MailCursorRow::class,
        MailIndexRow::class,
        AutomationRule::class,
        AutomationRun::class,
        AutomationDraft::class,
    ],
    version = 7,
    exportSchema = true,
)
abstract class AiHarnessDatabase : RoomDatabase() {
    abstract fun providerDao(): ProviderDao
    abstract fun modelDao(): ModelDao
    abstract fun assistantDao(): AssistantDao
    abstract fun sessionDao(): SessionDao
    abstract fun sessionGroupDao(): SessionGroupDao
    abstract fun sessionArchiveDao(): SessionArchiveDao
    abstract fun eventDao(): EventDao
    abstract fun documentDao(): DocumentDao
    abstract fun meetingDao(): MeetingDao
    abstract fun libraryDao(): LibraryDao
    abstract fun downloadDao(): DownloadDao
    internal abstract fun todoDao(): TodoDao
    internal abstract fun todoReminderDao(): TodoReminderDao
    abstract fun automationDao(): AutomationDao
    internal abstract fun mailDao(): MailDao

    companion object {
        const val NAME: String = "aiharness.db"
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN draft_text TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE sessions ADD COLUMN temporary INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS `todos` (
                    `id` TEXT NOT NULL PRIMARY KEY, `details_json` TEXT NOT NULL, `due_at` INTEGER,
                    `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, `completed_at` INTEGER,
                    `deleted_at` INTEGER, `row_version` INTEGER NOT NULL)""")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_todos_deleted_at_due_at` ON `todos` (`deleted_at`, `due_at`)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS `todo_changes` (
                    `id` TEXT NOT NULL PRIMARY KEY, `todo_id` TEXT NOT NULL, `action` TEXT NOT NULL,
                    `created_at` INTEGER NOT NULL, `after_version` INTEGER NOT NULL, `before_json` TEXT,
                    `consumed_at` INTEGER)""")
            }
        }
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS `todo_reminders` (
                    `todo_id` TEXT NOT NULL PRIMARY KEY, `due_at` INTEGER NOT NULL, `fire_at` INTEGER NOT NULL,
                    `token` TEXT NOT NULL, `epoch` TEXT, `state` TEXT NOT NULL, `delivered_version` INTEGER,
                    FOREIGN KEY(`todo_id`) REFERENCES `todos`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)""")
            }
        }
        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS `mail_accounts` (`id` TEXT NOT NULL PRIMARY KEY,
                    `alias` TEXT NOT NULL, `address` TEXT NOT NULL, `preset` TEXT NOT NULL, `key_ref` TEXT NOT NULL,
                    `oauth_client_id` TEXT, `oauth_redirect_uri` TEXT)""")
                db.execSQL("""CREATE TABLE IF NOT EXISTS `mail_headers` (`rowid` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `account_id` TEXT NOT NULL, `folder` TEXT NOT NULL, `remote_id` TEXT NOT NULL, `subject` TEXT NOT NULL,
                    `sender` TEXT NOT NULL, `received_at` INTEGER NOT NULL, `is_read` INTEGER NOT NULL,
                    `internet_message_id` TEXT, `reply_to` TEXT,
                    FOREIGN KEY(`account_id`) REFERENCES `mail_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)""")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_mail_headers_account_id_folder_remote_id` ON `mail_headers` (`account_id`, `folder`, `remote_id`)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS `mail_sync_cursors` (`account_id` TEXT NOT NULL, `folder` TEXT NOT NULL,
                    `uid_validity` INTEGER, `last_uid` INTEGER NOT NULL, `graph_link` TEXT, `error_code` TEXT, `failures` INTEGER NOT NULL,
                    `updated_at` INTEGER NOT NULL, PRIMARY KEY(`account_id`, `folder`),
                    FOREIGN KEY(`account_id`) REFERENCES `mail_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)""")
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `mail_index` USING FTS4(`subject` TEXT NOT NULL, `sender` TEXT NOT NULL, `body` TEXT NOT NULL)")
            }
        }
        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `automation_rules` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `template` TEXT NOT NULL, `trigger` TEXT NOT NULL, `parameters` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `automation_runs` (`ruleId` TEXT NOT NULL, `plannedAt` INTEGER NOT NULL, `startedAt` INTEGER NOT NULL, `endedAt` INTEGER, `status` TEXT NOT NULL, `catchup` INTEGER NOT NULL, `errorCode` TEXT, `summary` TEXT NOT NULL, PRIMARY KEY(`ruleId`, `plannedAt`), FOREIGN KEY(`ruleId`) REFERENCES `automation_rules`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `automation_drafts` (`id` TEXT NOT NULL, `ruleId` TEXT NOT NULL, `tool` TEXT NOT NULL, `arguments` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `expiresAt` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`ruleId`) REFERENCES `automation_rules`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_automation_drafts_ruleId` ON `automation_drafts` (`ruleId`)")
            }
        }

        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE `session_groups` (
                    `id` TEXT NOT NULL PRIMARY KEY, `name` TEXT NOT NULL,
                    `created_at` INTEGER NOT NULL, `manual_position` INTEGER)""")
                // Add a nullable FK in place. Dropping sessions would cascade-delete its original events.
                db.execSQL("ALTER TABLE `sessions` ADD COLUMN `group_id` TEXT REFERENCES `session_groups`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL")
                db.execSQL("ALTER TABLE `sessions` ADD COLUMN `manual_position` INTEGER")
                db.execSQL("ALTER TABLE `sessions` ADD COLUMN `last_used_at` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `sessions` SET `last_used_at` = `updated_at`")
                db.execSQL("CREATE INDEX `index_sessions_group_id` ON `sessions` (`group_id`)")
                db.execSQL("""CREATE TABLE `session_archives` (
                    `session_id` TEXT NOT NULL PRIMARY KEY, `title` TEXT NOT NULL, `archived_at` INTEGER NOT NULL,
                    `file_name` TEXT NOT NULL, `format_version` INTEGER NOT NULL,
                    `size_bytes` INTEGER NOT NULL, `sha256` TEXT NOT NULL)""")
                db.execSQL("CREATE UNIQUE INDEX `index_session_archives_file_name` ON `session_archives` (`file_name`)")
            }
        }

        val ALL_MIGRATIONS: Array<Migration> get() = arrayOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7,
        )
    }
}