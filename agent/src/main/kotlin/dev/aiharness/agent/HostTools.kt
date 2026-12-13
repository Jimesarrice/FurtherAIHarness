package dev.aiharness.agent

/** Android capabilities supplied by the app; each registry is scoped to a model turn. */
interface HostTools {
    fun sessionActivity(sessionId:String,title:String,running:Boolean,awaitingApproval:Boolean) = Unit
    fun sessionReference(sessionId: String, maxChars:Int = 18000): String = ""
    suspend fun readExactMeeting(id: String): dev.aiharness.core.workspace.MeetingView? = null
    suspend fun translateOffline(text: String, sourceLang: String, targetLang: String): String? = null
    fun approvalMode(): ApprovalMode = ApprovalMode.AUTOMATIC
    fun dynamicDefinitions(): List<ToolDefinition> = emptyList()
    fun definitions(): List<ToolDefinition>
    fun decorate(tool: ToolDefinition): ToolDefinition = tool
}
