package dev.aiharness.agent

import dev.aiharness.core.engine.*
import dev.aiharness.core.session.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*
import kotlinx.serialization.json.*

class ScriptToolsTest {
    @get:Rule val temp=TemporaryFolder()
    private fun script(source:String,allowed:Set<String> = emptySet())=ScriptTools.Script("script_test","test",buildJsonObject{put("type","object")},allowed,source)
    private val none=ToolInvoker{_,_->error("unexpected bridge")}
    @Test fun pureJsHasNoJavaPackagesOrFilesystemAndCannotEscapeViaBridge()=runBlocking{
        val tools=ScriptTools(temp.newFolder())
        val ok=tools.run(script("function main(a){return {sum:a.x+2,java:typeof java,packages:typeof Packages,loader:typeof getClass};}"),"""{"x":3}""",none)
        assertFalse(ok.isError,ok.content);assertTrue(ok.content.contains("undefined"));assertTrue(ok.content.contains("sum"))
        listOf("java.lang.Runtime.getRuntime()","Packages.java.lang.System.exit(0)","__bridge('file_delete','{}')","tools.call('termux_run',{})").forEach{expression->
            val result=tools.run(script("function main(a){return $expression;}"),"{}",none)
            assertTrue(result.isError,"unexpected escape: $expression ${result.content}")
        }
    }
    @Test fun runtimeStopsInfiniteLoopsAndHonorsCancellation()=runBlocking{
        val tools=ScriptTools(temp.newFolder());val result=withTimeout(10000){tools.run(script("function main(a){while(true){}}"),"{}",none)}
        assertTrue(result.isError);assertTrue(result.content.contains("SCRIPT_CPU_LIMIT"))
        val task=launch{tools.run(script("function main(a){while(true){}}"),"{}",none)};delay(30);task.cancelAndJoin();assertTrue(task.isCancelled)
    }
    @Test fun registeredScriptsPersistAndRejectModificationBetweenDefinitionAndExecution()=runBlocking{
        val root=temp.newFolder();val tools=ScriptTools(root)
        val raw="""{"name":"script_test","description":"echo","allowed_tools":[],"parameters":{"type":"object"},"source":"function main(a){return a;}"}"""
        val register=tools.definitions().first{it.name=="script_register"};assertFalse(register.executor.execute(raw).isError)
        val old=ScriptTools(root).definitions().first{it.name=="script_test"}
        assertFalse(old.executor.executeWithTools("{}",none).isError)
        register.executor.execute(raw.replace("return a;","return 7;"))
        assertFailsWith<IllegalArgumentException>{old.executor.executeWithTools("{}",none)}
        assertEquals(1,ScriptTools(root).list().size)
        assertFailsWith<IllegalArgumentException>{register.executor.execute(raw.replace("script_test","../bad"))}
        assertFailsWith<IllegalArgumentException>{register.executor.execute(raw.replace("\"allowed_tools\":[]","\"allowed_tools\":[\"termux_run\"]"))}
        Unit
    }
    @Test fun nestedWriteUsesRealAgentApprovalGateAndNeverRunsWhenDenied()=runBlocking{
        val root=temp.newFolder();val scripts=ScriptTools(root)
        scripts.definitions().first{it.name=="script_register"}.executor.execute("""{"name":"script_test","description":"write","allowed_tools":["file_write"],"source":"function main(a){return tools.call('file_write',{path:'a.txt',content:'hello'});}"}""")
        var writes=0;var prompts=0
        val write=ToolDefinition(ToolSchema("file_write","write","{}"),false,false,ToolExecutor{writes++;ToolResult("written")},approvalLevel={2})
        val registry=ToolRegistry(scripts.definitions()+write)
        var request=0
        val engine=object:CompletionEngine{
            override val id="script-test"
            override fun stream(req:GenerateRequest):Flow<StreamChunk> = flow{
                if(request++==0){emit(StreamChunk.BlockEnd(0,ContentBlock.ToolCall("parent","script_test","{}")));emit(StreamChunk.Finish(FinishReason.TOOL_CALLS))}
                else {emit(StreamChunk.TextDelta(0,"done"));emit(StreamChunk.Finish(FinishReason.STOP))}
            }
            override suspend fun stop(){}
        }
        AgentLoop(engine,registry,ApprovalGate(Approver{_,name,_->if(name=="file_write"){prompts++;false}else true},mode={ApprovalMode.AUTOMATIC})).run(GenerateRequest("m",listOf(ChatMessage(Role.USER,"run")))).toList()
        assertEquals(1,prompts);assertEquals(0,writes)
        val direct=scripts.run(script("function main(a){return tools.call('file_write',{});}",setOf("file_write")),"{}",ToolInvoker{_,_->ToolResult("not visible in registry",true)})
        assertTrue(direct.content.contains("not visible"))
    }
    @Test fun callAndOutputLimitsDoNotExposeRawHostObjects()=runBlocking{
        val tools=ScriptTools(temp.newFolder());var calls=0
        val result=tools.run(script("function main(a){for(var i=0;i<30;i++)tools.call('calculate',{});return 1;}",setOf("calculate")),"{}",ToolInvoker{_,_->calls++;ToolResult("1")})
        assertEquals(20,calls);assertTrue(result.isError);assertTrue(result.content.contains("SCRIPT_CALL_LIMIT"))
    }
}
