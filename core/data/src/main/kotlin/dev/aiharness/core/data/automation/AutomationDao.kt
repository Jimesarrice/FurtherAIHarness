package dev.aiharness.core.data.automation

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "automation_rules")
data class AutomationRule(
    @PrimaryKey val id: String,
    val name: String,
    val template: String,
    val trigger: String,
    val parameters: String,
    val enabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(tableName = "automation_runs", primaryKeys = ["ruleId", "plannedAt"],
    foreignKeys = [ForeignKey(entity = AutomationRule::class, parentColumns = ["id"], childColumns = ["ruleId"], onDelete = ForeignKey.CASCADE)])
data class AutomationRun(
    val ruleId: String,
    val plannedAt: Long,
    val startedAt: Long,
    val endedAt: Long?,
    val status: String,
    val catchup: Boolean,
    val errorCode: String?,
    val summary: String,
)

@Entity(tableName = "automation_drafts", indices = [Index("ruleId")],
    foreignKeys = [ForeignKey(entity = AutomationRule::class, parentColumns = ["id"], childColumns = ["ruleId"], onDelete = ForeignKey.CASCADE)])
data class AutomationDraft(
    @PrimaryKey val id: String,
    val ruleId: String,
    val tool: String,
    val arguments: String,
    val createdAt: Long,
    val expiresAt: Long,
)

@Dao
interface AutomationDao {
    @Insert suspend fun insertRule(rule: AutomationRule)
    @Query("SELECT * FROM automation_rules ORDER BY createdAt DESC") fun observeRules(): Flow<List<AutomationRule>>
    @Query("SELECT * FROM automation_rules ORDER BY createdAt DESC") suspend fun rules(): List<AutomationRule>
    @Query("SELECT * FROM automation_rules WHERE id = :id") suspend fun rule(id: String): AutomationRule?
    @Query("UPDATE automation_rules SET enabled = :enabled, updatedAt = :now WHERE id = :id AND enabled != :enabled")
    suspend fun setEnabled(id: String, enabled: Boolean, now: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun claim(run: AutomationRun): Long
    @Update suspend fun finish(run: AutomationRun)
    @Query("UPDATE automation_runs SET endedAt = :now, errorCode = 'PROCESS_INTERRUPTED' WHERE endedAt IS NULL")
    suspend fun closeInterrupted(now: Long)
    @Query("SELECT plannedAt FROM automation_runs WHERE ruleId = :id AND plannedAt >= :since")
    suspend fun claimed(id: String, since: Long): List<Long>
    @Query("SELECT * FROM automation_runs WHERE ruleId = :id ORDER BY plannedAt DESC LIMIT :limit")
    suspend fun runs(id: String, limit: Int): List<AutomationRun>
    @Query("SELECT * FROM automation_runs WHERE ruleId = :id ORDER BY plannedAt DESC LIMIT 100")
    fun observeRuns(id: String): Flow<List<AutomationRun>>
    @Query("SELECT * FROM automation_runs WHERE (ruleId, plannedAt) IN (SELECT ruleId, MAX(plannedAt) FROM automation_runs GROUP BY ruleId)")
    fun observeLatestRuns(): Flow<List<AutomationRun>>

    @Insert suspend fun insertDrafts(drafts: List<AutomationDraft>)
    @Query("SELECT * FROM automation_drafts ORDER BY createdAt DESC") fun observeDrafts(): Flow<List<AutomationDraft>>
    @Query("SELECT * FROM automation_drafts WHERE id = :id AND expiresAt > :now") suspend fun activeDraft(id: String, now: Long): AutomationDraft?
    @Query("DELETE FROM automation_drafts WHERE id = :id AND expiresAt > :now") suspend fun consumeDraft(id: String, now: Long): Int
    @Query("DELETE FROM automation_drafts WHERE id = :id") suspend fun discardDraft(id: String)
    @Query("DELETE FROM automation_drafts WHERE expiresAt <= :now") suspend fun expireDrafts(now: Long)
}
