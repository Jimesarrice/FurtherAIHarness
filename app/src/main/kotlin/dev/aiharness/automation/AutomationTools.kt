package dev.aiharness.automation

import dev.aiharness.agent.*
import dev.aiharness.core.data.automation.*
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import kotlinx.serialization.json.*
import java.time.*
import java.util.UUID

internal data class RuleSpec(val name: String, val template: TemplateKind, val trigger: Trigger,
    val script: String? = null, val scriptHash: String? = null, val scriptArgs: JsonObject = JsonObject(emptyMap())) {
    fun row(now: Long) = AutomationRule(UUID.randomUUID().toString(), name, template.name, trigger.type(), config().toString(), true, now, now)
    private fun config() = buildJsonObject {
        when (val t = trigger) {
            is Trigger.Daily -> put("time", t.time.toString())
            is Trigger.Weekly -> { put("time", t.time.toString()); put("weekday", t.day.value) }
            is Trigger.Calendar -> put("minutes", t.minutes)
            is Trigger.Notice -> put("package", t.pkg)
            is Trigger.Wifi -> t.ssid?.let { put("ssid", it) }
        }
        script?.let { put("script", it); put("script_args", scriptArgs) }
        scriptHash?.let { put("script_hash", it) }
    }
    companion object {
        fun preset(kind: TemplateKind, name: String) = RuleSpec(name, kind, when (kind) {
            TemplateKind.MORNING -> Trigger.Daily(LocalTime.of(8, 0))
            TemplateKind.MEETING -> Trigger.Calendar(10)
            TemplateKind.WEEKLY -> Trigger.Weekly(DayOfWeek.FRIDAY, LocalTime.of(17, 0))
            TemplateKind.CUSTOM -> error("自定义规则必须指定触发器")
        })
        fun parse(raw: JsonObject): RuleSpec {
            val kind = TemplateKind.valueOf((raw.text("template") ?: "custom").uppercase(java.util.Locale.ROOT))
            val default = when (kind) {
                TemplateKind.MORNING -> "每日晨报"
                TemplateKind.MEETING -> "会前十分钟"
                TemplateKind.WEEKLY -> "周五周报"
                TemplateKind.CUSTOM -> null
            }
            val name = (raw.text("name") ?: default ?: error("自定义规则必须填写 name")).trim()
            require(name.length in 1..80 && name.none(Char::isISOControl))
            if (kind != TemplateKind.CUSTOM) { raw.requireOnly("template", "name"); return preset(kind, name) }
            val type = requireNotNull(raw.text("trigger"))
            val specific = when (type) {
                "daily" -> arrayOf("time")
                "weekly" -> arrayOf("time", "weekday")
                "calendar" -> arrayOf("minutes")
                "notice" -> arrayOf("package")
                "wifi" -> arrayOf("ssid")
                else -> error("无效触发类型")
            }
            raw.requireOnly("template", "name", "trigger", "script", "script_args", *specific)
            val script = raw.text("script")?.also { require(it.matches(Regex("script_[a-z][a-z0-9_]{0,47}"))) }
            val args = raw["script_args"]?.let { requireNotNull(it as? JsonObject) } ?: JsonObject(emptyMap())
            require((script != null || "script_args" !in raw) && args.toString().length <= 8192)
            return RuleSpec(name, kind, parseTrigger(type, raw), script, scriptArgs = args)
        }
    }
}

private fun Trigger.type() = when (this) {
    is Trigger.Daily -> "daily"
    is Trigger.Weekly -> "weekly"
    is Trigger.Calendar -> "calendar"
    is Trigger.Notice -> "notice"
    is Trigger.Wifi -> "wifi"
}
internal fun JsonObject.text(key: String): String? = get(key)?.let {
    require(it is JsonPrimitive && it.isString) { "$key 必须为字符串" }; it.content
}
private fun JsonObject.int(key: String): Int? = get(key)?.let {
    require(it is JsonPrimitive && !it.isString && it.intOrNull != null) { "$key 必须为整数" }; it.int
}
private fun JsonObject.requireOnly(vararg keys: String) { require(this.keys.all { it in keys }) { "包含未声明的参数" } }
private fun parseTrigger(type: String, raw: JsonObject): Trigger {
    fun time(): LocalTime {
        val value = raw.text("time").orEmpty()
        require(value.matches(Regex("[0-9]{2}:[0-9]{2}"))) { "time 格式为 HH:mm" }
        return LocalTime.parse(value)
    }
    return when (type) {
        "daily" -> Trigger.Daily(time())
        "weekly" -> Trigger.Weekly(DayOfWeek.of(requireNotNull(raw.int("weekday"))), time())
        "calendar" -> Trigger.Calendar(requireNotNull(raw.int("minutes")).also { require(it in 1..1440) })
        "notice" -> Trigger.Notice(requireNotNull(raw.text("package")).also {
            require(it.length <= 255 && it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")))
        })
        "wifi" -> Trigger.Wifi(raw.text("ssid")?.also { require(it.isNotBlank() && it.toByteArray().size <= 32 && it.none(Char::isISOControl)) })
        else -> error("无效触发类型")
    }
}
internal fun AutomationRule.config() = ToolArguments.parseObject(parameters)
internal fun AutomationRule.asTrigger() = parseTrigger(trigger, config())

internal interface AutomationActions {
    suspend fun prepare(spec: RuleSpec): RuleSpec = spec
    suspend fun create(spec: RuleSpec): AutomationRule
    suspend fun rules(): List<AutomationRule>
    suspend fun runs(id: String, limit: Int): List<AutomationRun>
    suspend fun setEnabled(id: String, enabled: Boolean): Boolean
}
internal class AutomationTools(private val actions: AutomationActions) {
    val definitions = listOf(
        tool("automation_create", 2,
            "添加周期性后台规则，用户确认一次后生效。晨报每天8点，会议提前10分钟，周报周五17点；自定义可按时间、日历、白名单通知或Wi-Fi触发。无SSID可见性时匹配任意Wi-Fi。仅接受已注册脚本；后台绝不执行写入、发送或计费。",
            """{"type":"object","additionalProperties":false,"properties":{"template":{"type":"string","enum":["morning","meeting","weekly","custom"],"description":"模板，默认custom"},"name":{"type":"string","description":"规则名称；自定义必填"},"trigger":{"type":"string","enum":["daily","weekly","calendar","notice","wifi"],"description":"自定义规则触发类型"},"time":{"type":"string","description":"设备本地时区 HH:mm"},"weekday":{"type":"integer","minimum":1,"maximum":7,"description":"周一为1，周日为7"},"minutes":{"type":"integer","minimum":1,"maximum":1440,"description":"日历事件开始前的分钟数"},"package":{"type":"string","description":"侧载版白名单中的应用包名"},"ssid":{"type":"string","description":"Wi-Fi 名称；不可读取时降级为任意 Wi-Fi"},"script":{"type":"string","description":"可选的已注册脚本工具名"},"script_args":{"type":"object","description":"脚本固定输入；勿填敏感正文或密钥"}}}""",
            summary = { summary(RuleSpec.parse(it)) },
        ) { a -> ToolResult("rule_id=${actions.create(RuleSpec.parse(a)).id}") }.copy(prepareApproval = { raw ->
            val snapshot = actions.prepare(RuleSpec.parse(ToolArguments.parseObject(raw)))
            PreparedToolCall(summary(snapshot), execute = { ToolResult("rule_id=${actions.create(snapshot).id}") })
        }),
        tool("automation_list", 0, "列出本机自动化规则的编号、名称、模板、触发类型和启用状态；不读取来源正文。",
            """{"type":"object","additionalProperties":false,"properties":{}}""") { a ->
            a.requireOnly()
            ToolResult(JsonArray(actions.rules().map { rule -> buildJsonObject {
                put("rule_id", rule.id); put("name", rule.name); put("template", rule.template)
                put("trigger", rule.trigger); put("enabled", rule.enabled)
            } }).toString())
        },
        tool("automation_run_log", 0, "按规则编号查询计划时间、运行时间、状态、补跑标记、错误码和结构化统计；不返回个人正文或草稿。",
            """{"type":"object","additionalProperties":false,"properties":{"rule_id":{"type":"string","description":"规则编号"},"limit":{"type":"integer","minimum":1,"maximum":100,"description":"记录数，默认20"}},"required":["rule_id"]}""") { a ->
            a.requireOnly("rule_id", "limit")
            val limit = (a.int("limit") ?: 20).also { require(it in 1..100) }
            ToolResult(JsonArray(actions.runs(ruleId(a), limit).map { run -> buildJsonObject {
                put("planned_at", run.plannedAt); put("started_at", run.startedAt); put("ended_at", run.endedAt)
                put("status", run.status); put("catchup", run.catchup); put("error_code", run.errorCode); put("summary", run.summary)
            } }).toString())
        },
        tool("automation_disable", 1, "停用规则并取消后续调度；enabled=true 可重新启用，从现在起计算触发。不会删除历史。",
            """{"type":"object","additionalProperties":false,"properties":{"rule_id":{"type":"string","description":"规则编号"},"enabled":{"type":"boolean","description":"启用为true，停用为false（默认）"}},"required":["rule_id"]}""") { a ->
            a.requireOnly("rule_id", "enabled")
            val enabled = a["enabled"]?.let { require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null); it.boolean } ?: false
            require(actions.setEnabled(ruleId(a), enabled)) { "规则不存在" }
            ToolResult("enabled=$enabled")
        },
    )
    private fun tool(name: String, level: Int, description: String, schema: String, summary: ((JsonObject) -> String)? = null,
        run: suspend (JsonObject) -> ToolResult) = ToolDefinition(
        ToolSchema(name, description, schema), level == 0, false,
        ToolExecutor { raw ->
            try { run(ToolArguments.parseObject(raw)) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { ToolResult("自动化操作失败：请检查参数、脚本注册、规则编号和触发授权。", true) }
        }, approvalLevel = { level }, approvalSummary = summary?.let { format -> { format(ToolArguments.parseObject(it)) } },
        requiresConfirmation = level == 2,
    )
    private fun summary(spec: RuleSpec) = buildString {
        appendLine("规则：${spec.name}\n类型：${spec.template}\n触发：${spec.trigger}\n脚本：${spec.script ?: "无"}")
        spec.scriptHash?.let { appendLine("脚本 SHA-256：$it") }
        appendLine("将持续在后台运行；写入、发送、计费必须回到前台逐条确认。")
        if (spec.script != null) append(spec.scriptArgs)
    }
    private fun ruleId(a: JsonObject): String = requireNotNull(a.text("rule_id")).also {
        require(UUID.fromString(it).toString() == it) { "无效的规则编号" }
    }
}
