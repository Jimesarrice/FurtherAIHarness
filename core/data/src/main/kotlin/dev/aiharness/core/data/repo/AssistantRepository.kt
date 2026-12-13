package dev.aiharness.core.data.repo

import dev.aiharness.core.data.db.AssistantDao
import dev.aiharness.core.data.db.AssistantEntity
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * 助手配置的写入边界（R10）。
 *
 * 预设播种由 app 层调用 [seedIfEmpty]（core:data 不依赖 agent 的 AssistantPresets）；
 * toolSetJson 由调用方序列化为字符串，本层不解释工具名。
 */
class AssistantRepository(
    private val dao: AssistantDao,
) {

    fun observeAll(): Flow<List<AssistantEntity>> = dao.observeAll()

    suspend fun byId(id: String): AssistantEntity? = dao.byId(id)

    suspend fun save(
        id: String? = null,
        name: String,
        systemPrompt: String,
        defaultModelRef: String? = null,
        thinkingLevel: String = "medium",
        toolSetJson: String = "[]",
        contextLimit: Int = 4096,
        presetId: String? = null,
    ): AssistantEntity {
        require(name.isNotBlank()) { "助手名称不能为空" }
        require(systemPrompt.isNotBlank()) { "系统提示词不能为空" }
        val existing = id?.let { dao.byId(it) }
        val entity = if (existing == null) {
            AssistantEntity(
                id = id ?: UUID.randomUUID().toString(),
                name = name.trim(),
                systemPrompt = systemPrompt,
                defaultModelRef = defaultModelRef,
                thinkingLevel = thinkingLevel,
                toolSetJson = toolSetJson,
                contextLimit = contextLimit,
                presetId = presetId,
            ).also { dao.insert(it) }
        } else {
            existing.copy(
                name = name.trim(),
                systemPrompt = systemPrompt,
                defaultModelRef = defaultModelRef,
                thinkingLevel = thinkingLevel,
                toolSetJson = toolSetJson,
                contextLimit = contextLimit,
                presetId = presetId,
            ).also { dao.update(it) }
        }
        return entity
    }

    suspend fun delete(id: String) {
        dao.byId(id)?.let { dao.delete(it) }
    }

    /** 首次启动播种预设；表非空时不动（用户编辑过的预设不能被覆盖）。返回是否播种。 */
    suspend fun seedIfEmpty(presets: List<AssistantEntity>): Boolean {
        if (dao.count() > 0) return false
        presets.forEach { dao.insert(it) }
        return true
    }
}
