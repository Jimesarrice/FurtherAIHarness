package dev.aiharness.core.engine

/**
 * 一次生成请求。云端适配器与端侧引擎共用。
 *
 * @property model 模型标识（云端 = 供应商模型 ID；端侧 = LocalModelCatalog 条目 id）。
 * @property messages 投影后的完整请求历史（含 system）。
 * @property contextLimit 用户自定义上下文长度上限（计划书 R7）。
 *           端侧据此裁剪历史并决定 KV 预算，云端据此做压缩判断。
 * @property thinkingLevel 思考强度档位（关闭/低/中/高/超高/最高，计划书 R8）。
 *           端侧 v0：MiniCPM-V 4.7 根目录 GGUF 模板硬禁思考，此字段仅透传记录；
 *           thinking/ 变体与云端映射由各自适配器处理（05 分册）。
 */
data class GenerateRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val sampling: SamplingParams = SamplingParams(),
    val contextLimit: Int = 4096,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    /** 端侧多模态：本轮新增图片（本地绝对路径）。历史图片由引擎自行管理缓存。 */
    val imagePaths: List<String> = emptyList(),
    /** 会话标识，用于日志与取消路由；无会话场景可空。 */
    val sessionId: String? = null,
    /** 本轮可用工具定义（R9）；空=不启用工具。适配器按协议注入 tools 字段。 */
    val tools: List<ToolSchema> = emptyList(),
    /** Advertised model output capacity, used only by protocols requiring an explicit bound. */
    val modelMaxOutput: Int? = null,
)

/**
 * 思考强度预设（计划书 R8：低/中/高/超高/最高，另加「关闭」共六档）。
 *
 * [wireKey] 是 05 分册 §1 定义的内部枚举名，也是持久化与日志用的稳定键。
 * 刻意与 Kotlin 常量名分开：Kotlin 侧用 VERY_HIGH（避免与 MAX 语义混淆），
 * 线上/存储侧用 05 分册的 `xhigh`。两套名字各自稳定，改一边不会波及另一边。
 * 全局默认档位是 DEFAULT：新会话不强制思考强度，由供应商决定。
 */
enum class ThinkingLevel(val wireKey: String) {
    /** 不发送思考参数，交给供应商/模型自己的默认行为。 */
    DEFAULT("default"),
    OFF("off"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    VERY_HIGH("xhigh"),
    MAX("max"),
    ;

    companion object {
        /** 未知/缺失键回落 DEFAULT（供应商默认），不抛异常（旧库前向兼容）。 */
        fun fromWire(key: String?): ThinkingLevel =
            entries.firstOrNull { it.wireKey == key } ?: DEFAULT
    }
}