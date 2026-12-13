package dev.aiharness

import dev.aiharness.agent.AssistantPresets
import dev.aiharness.core.data.db.AssistantEntity
import dev.aiharness.core.data.repo.AssistantRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 首次启动播种 5 套助手预设（R10）。
 *
 * 只在 assistants 表为空时插入；用户编辑过的预设不会被覆盖。
 * core:data 不依赖 agent，故预设 → Entity 的映射放在 app 组装层。
 */
@Singleton
class AssistantSeeder @Inject constructor(
    private val repository: AssistantRepository,
) {
    suspend fun seed() = withContext(Dispatchers.IO) {
        repository.seedIfEmpty(
            AssistantPresets.all.map { preset ->
                AssistantEntity(
                    id = preset.id,
                    name = preset.name,
                    systemPrompt = preset.systemPrompt,
                    defaultModelRef = preset.defaultModel,
                    thinkingLevel = preset.thinkingLevel.wireKey,
                    toolSetJson = preset.toolSet.sorted()
                        .joinToString(prefix = "[", postfix = "]", separator = ",") { "\"$it\"" },
                    contextLimit = preset.contextLimit,
                    presetId = preset.id,
                )
            }
        )
    }
}
