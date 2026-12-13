package dev.aiharness.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Skill = 注入提示词的玩法说明（不是可执行函数）；执行能力仍由 [ToolDefinition] 提供。
 * 内置清单移植自 DSH 中可在 Android 安全运行的 Skill 语义：工作区读写、联网调研、
 * DeepSeek 工具、办公写作；不移植 shell/本地进程类能力。
 */
data class AgentSkill(
    val id: String,
    val name: String,
    val description: String,
    val instructions: String,
    val tools: Set<String>,
)

data class CustomSkill(
    val id: String,
    val name: String,
    val description: String,
    val instructions: String,
    val tools: List<String> = emptyList(),
) {
    fun toAgentSkill(): AgentSkill = AgentSkill(
        id = "custom:$id",
        name = name,
        description = description,
        instructions = instructions,
        tools = tools.toSet(),
    )
}

object SkillCatalog {

    val builtIn: List<AgentSkill> = listOf(
        ApkDevelopmentSkill.skill,
        AgentSkill(
            id = "core",
            name = "基础工具",
            description = "计算、日期时间与网页精读。",
            instructions = "需要精确计算、当前时间或读取网页正文时使用对应工具；不要凭记忆猜日期或算术。",
            tools = setOf("calculate", "datetime", "read_url"),
        ),
        AgentSkill(
            id = "workspace",
            name = "工作区",
            description = "读写本地文档、检索资料库与会议纪要。",
            instructions = "涉及用户文档时先 doc_read/library_search 查证，再回答；写文档必须走 doc_write/doc_edit 并等待审批。",
            tools = setOf("doc_read", "doc_write", "doc_edit", "library_search", "meeting_read"),
        ),
        AgentSkill(
            id = "files",
            name = "文件工作区",
            description = "在应用私有目录读写、列目录与搜索文本（DSH Read/Write/Glob/Grep 的安卓移植）。",
            instructions = "先 file_list/file_search 找文件，再 file_read；写入使用 file_write 并等待审批；不要访问私有目录之外的路径。",
            tools = setOf("file_read", "file_write", "file_list", "file_search"),
        ),
        AgentSkill(
            id = "research",
            name = "联网调研",
            description = "搜索互联网并精读来源，回答带引用。",
            instructions = "先 web_search 找来源，再用 read_url 精读；只引用实际读到的内容，区分事实与推测。",
            tools = setOf("web_search", "read_url"),
        ),
        AgentSkill(
            id = "deepseek",
            name = "DeepSeek 工具",
            description = "搜索、抓取、OCR、文件分析、余额与模型查询。",
            instructions = "需要 DeepSeek 官方搜索/OCR/文件分析时调用对应 Skill；文件类工具必须传本机可读路径。",
            tools = setOf(
                "deepseek_search", "deepseek_fetch", "deepseek_ocr", "deepseek_file_analyze",
                "deepseek_files", "deepseek_file_delete", "deepseek_balance", "deepseek_models",
            ),
        ),
    )

    fun byId(id: String): AgentSkill? = builtIn.firstOrNull { it.id == id }

    fun selected(ids: Set<String>, custom: List<CustomSkill> = emptyList()): List<AgentSkill> {
        if (ids.isEmpty()) return emptyList()
        return (builtIn + custom.map { it.toAgentSkill() }).filter { it.id in ids }
    }

    /** 标准模式：全部内置 Skill（工具是否真正可用由注册表决定）。 */
    fun standard(): List<AgentSkill> = builtIn

    /** 极简模式：只保留基础工具说明。 */
    fun minimal(): List<AgentSkill> = builtIn.filter { it.id == "core" }

    fun toolsOf(skills: List<AgentSkill>): Set<String> = skills.flatMap { it.tools }.toSet()

    fun renderForPrompt(skills: List<AgentSkill>, availableTools: Set<String> = toolsOf(skills)): String {
        val visible = skills.filter { it.tools.isEmpty() || it.tools.any(availableTools::contains) }
        if (visible.isEmpty()) return ""
        return buildString {
            append("## 可用 Skill\n")
            visible.forEach { skill ->
                append("- ").append(skill.name).append("：").append(skill.description)
                val missing = skill.tools - availableTools
                val instructions = if (missing.isEmpty()) skill.instructions else {
                    append(" 本轮可用工具：").append(skill.tools.intersect(availableTools).sorted().joinToString("、"))
                    skill.instructions.lineSequence()
                        .filter { line -> missing.none { name -> line.contains(name) } }
                        .joinToString("\n").trim()
                }
                if (instructions.isNotBlank()) append(" 用法：").append(instructions)
                append('\n')
            }
        }.trimEnd()
    }
}

object CustomSkillCodec {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun encode(skills: List<CustomSkill>): String = buildJsonArray {
        skills.forEach { skill ->
            add(
                buildJsonObject {
                    put("id", skill.id)
                    put("name", skill.name)
                    put("description", skill.description)
                    put("instructions", skill.instructions)
                    put("tools", buildJsonArray { skill.tools.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                }
            )
        }
    }.toString()

    fun decode(raw: String): List<CustomSkill> {
        val array = runCatching { json.parseToJsonElement(raw) as JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val instructions = obj["instructions"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val tools = (obj["tools"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
            CustomSkill(
                id = id,
                name = name,
                description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                instructions = instructions,
                tools = tools,
            )
        }
    }
}
