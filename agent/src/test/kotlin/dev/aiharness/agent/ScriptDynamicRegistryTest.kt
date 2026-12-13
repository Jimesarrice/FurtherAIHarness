package dev.aiharness.agent

import dev.aiharness.core.engine.*
import java.io.File
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class ScriptDynamicRegistryTest {
    @get:Rule val temp=TemporaryFolder()
    @Test fun createThenCallScriptWithinSameTurnUsesRefreshedSchemas()=runTest{
        val scripts=ScriptTools(temp.newFolder());var requests=0
        val engine=object:CompletionEngine{
            override val id="dynamic-test"
            override suspend fun stop(){}
            override fun stream(request:GenerateRequest):Flow<StreamChunk> = flow{
                when(requests++){
                    0->{assertFalse(request.tools.any{it.name=="script_new"});emit(StreamChunk.BlockEnd(0,ContentBlock.ToolCall("register","script_register","""{"name":"script_new","description":"return sum","allowed_tools":[],"source":"function main(a){return a.x+7;}"}""")));emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))}
                    1->{assertTrue(request.tools.any{it.name=="script_new"});emit(StreamChunk.BlockEnd(0,ContentBlock.ToolCall("invoke","script_new","""{"x":3}""")));emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))}
                    else->{assertTrue(request.messages.any{it.role==Role.TOOL && it.toolCallId=="invoke" && it.content.contains("10")});emit(StreamChunk.TextDelta(0,"10"));emit(StreamChunk.Finish(FinishReason.STOP))}
                }
            }
        }
        val registry=ToolRegistry(scripts.definitions())
        val result=AgentLoop(engine,registry,ApprovalGate(Approver{_,_,_->true},mode={ApprovalMode.AUTOMATIC}),refreshDynamicTools={scripts.definitions()},
            authorizeLocalContent={ it == setOf(LocalContentSource.SENSITIVE_TEXT) }).run(GenerateRequest("m",listOf(ChatMessage(Role.USER,"create and run")),tools=registry.schemas())).toList()
        assertEquals(3,requests);assertEquals(2,result.filterIsInstance<AgentEvent.ToolExecuted>().size);assertTrue(result.filterIsInstance<AgentEvent.ToolExecuted>().all{!it.result.isError})
    }
}
