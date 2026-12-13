package dev.aiharness.feature.chat

import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.db.ProviderEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.FinishReason
import dev.aiharness.core.engine.ThinkingLevel
import dev.aiharness.core.engine.TokenUsage
import dev.aiharness.core.session.ChangePreview
import dev.aiharness.core.ui.effects.GlowEngine
import dev.aiharness.core.ui.effects.GlowPhase

enum class ChatError {
    NO_SESSION,
    NO_MODEL,
    PROVIDER_NOT_FOUND,
    SEND_FAILED,
    LOAD_FAILED,
}

data class ModelOption(
    val modelEntityId: String,
    val modelId: String,
    val label: String,
    val providerName: String,
    val provider: ProviderEntity,
    val model: ModelEntity,
)

data class CitationUi(
    val title: String,
    val url: String,
)

data class ToolCardUi(
    val callId: String,
    val name: String,
    val argumentsJson: String,
    val result: String? = null,
    val isError: Boolean = false,
    val citations: List<CitationUi> = emptyList(),
    val streamIndex: Int? = null,
    val media: List<dev.aiharness.core.engine.ChatMedia> = emptyList(),
    val localSources: Set<dev.aiharness.core.engine.LocalContentSource> = emptySet(),
    val changes: ChangePreview = ChangePreview.Empty,
)

/** 从 web_search 结果中提取 `[n] 标题` + 下一行 URL，去重后最多 8 条。 */
internal fun parseCitations(text: String): List<CitationUi> {
    val header = Regex("""^\[(\d+)]\s+(.+)$""")
    val lines = text.lines()
    val out = ArrayList<CitationUi>()
    for (i in lines.indices) {
        val match = header.find(lines[i].trim()) ?: continue
        var j = i + 1
        while (j < lines.size && lines[j].isBlank()) j++
        val url = lines.getOrNull(j)?.trim().orEmpty()
        if (url.startsWith("http://") || url.startsWith("https://")) {
            out += CitationUi(match.groupValues[2].trim().take(120), url)
        }
    }
    return out.distinctBy { it.url }.take(8)
}

enum class ApprovalKind { TOOL, LOCAL_CONTENT, BIOMETRIC, MEETING_ACTION }

/** Identity prevents a stale dialog callback from answering a subsequent approval. */
class ApprovalPrompt(
    val callId: String,
    val toolName: String,
    val argumentsJson: String,
    val kind: ApprovalKind = ApprovalKind.TOOL,
)

/** 聊天附件：已复制到应用缓存的本机文件，供 DeepSeek 文件类 Skill 读取。 */
data class ChatAttachment(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val sizeLabel: String,
    val mimeType: String? = null,
) {
    val isImage: Boolean
        get() = mimeType?.startsWith("image/") == true || dev.aiharness.core.engine.ChatMedia.mimeForName(name)?.startsWith("image/") == true
    val media: dev.aiharness.core.engine.ChatMedia?
        get() = (mimeType?.takeIf{it.startsWith("image/") || it.startsWith("video/")} ?: dev.aiharness.core.engine.ChatMedia.mimeForName(name))
            ?.let{dev.aiharness.core.engine.ChatMedia(path,it,sessionOwned=true)}
    val isMedia: Boolean get() = media!=null
}

data class ChatUiState(
    val session: SessionEntity? = null,
    val historyLoaded: Boolean = false,
    val messages: List<ChatMessage> = emptyList(),
    /** 可点击进入“修改输入”的消息下标；压缩摘要等合成消息不在其中。 */
    val editableMessageIndices: Set<Int> = emptySet(),
    val streamingText: String = "",
    val streamingReasoning: String = "",
    val reasoningExpanded: Boolean = false,
    val toolCards: List<ToolCardUi> = emptyList(),
    val transcript: LiveTranscript = LiveTranscript(),
    val approval: ApprovalPrompt? = null,
    val running: Boolean = false,
    val glowEngine: GlowEngine? = null,
    val glowPhase: GlowPhase? = null,
    val runErrorCount: Long = 0,
    val pendingInputs:List<dev.aiharness.core.session.PendingInput> = emptyList(),
    val queuePaused:Boolean=false,
    val branching:Boolean=false,
    val error: ChatError? = null,
    val errorDetail: String? = null,
    val models: List<ModelOption> = emptyList(),
    val selectedModelEntityId: String? = null,
    internal val unavailableModelReason: String? = null,
    val assistants: List<dev.aiharness.core.data.db.AssistantEntity> = emptyList(),
    val selectedAssistantId: String? = null,
    val assistantName: String? = null,
    val contextCompacted: Boolean = false,
    val lastCompactionSummary: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.MEDIUM,
    val usage: TokenUsage? = null,
    val statistics:dev.aiharness.core.session.SessionStatistics=dev.aiharness.core.session.SessionStatistics(),
    val finishReason: FinishReason? = null,
    val attachment: ChatAttachment? = null,
    val searchesUsed: Int = 0,
    val maxSearches: Int = 5,
    val readsUsed: Int = 0,
    val maxReads: Int = 8,
    val taskBudget: dev.aiharness.core.session.TaskBudgetState? = null,
    /** Indexed by history message position, never included in model messages. */
    val historyChanges: Map<Int, ChangePreview> = emptyMap(),
    /** Document files belong to the UI and event log, independently of model-facing excerpts. */
    internal val documentAttachments: Map<Int, List<String>> = emptyMap(),
    val taskList: dev.aiharness.core.session.TaskListDisplay? = null,
    internal val taskListThroughSeq: Long = 0,
    internal val liveTaskListTurn: String? = null,
    internal val lastRunEnd: ChatRunEnd? = null,
    internal val runCount: Long = 0,
)

data class SessionsUiState(
    val sessions: List<SessionEntity> = emptyList(),
    val creating: Boolean = false,
    val models: List<ModelOption> = emptyList(),
    val selectedModelId: String? = null,
    val drafts: Map<String, String> = emptyMap(),
    val draftSnapshots: Map<String, dev.aiharness.core.session.SessionDraft> = emptyMap(),
    val pendingDraftIds: Set<String> = emptySet(),
    val savingRecordingDraftIds: Set<String> = emptySet(),

    val error: ChatError? = null,
    val sessionGroups: List<dev.aiharness.core.data.db.SessionGroupEntity> = emptyList(),
    val sessionListPreferences: dev.aiharness.core.data.settings.SessionListPreferences = dev.aiharness.core.data.settings.SessionListPreferences(),
) {
    fun sessionList(query: String = ""): SessionListProjection =
        projectSessionList(sessions, sessionGroups, sessionListPreferences, query)
}
