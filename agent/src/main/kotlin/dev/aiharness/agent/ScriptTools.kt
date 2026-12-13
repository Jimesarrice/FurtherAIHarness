package dev.aiharness.agent

import dev.aiharness.core.engine.ToolSchema
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.mozilla.javascript.*

/** JSON-only Rhino interpreter: no Java objects, packages, reflection, I/O or process APIs.
 * Tool bridge is resolved by AgentLoop in the current turn, with normal per-call approvals.
 */
class ScriptTools(private val root:File,private val enabled:()->Boolean={true}) {
    data class Script(val name:String,val description:String,val parameters:JsonObject,val allowed:Set<String>,val source:String) {
        val hash:String get()=java.security.MessageDigest.getInstance("SHA-256").digest(buildJsonObject{put("name",name);put("description",description);put("parameters",parameters);put("allowed_tools",JsonArray(allowed.sorted().map{JsonPrimitive(it)}));put("source",source)}.toString().toByteArray()).joinToString(""){"%02x".format(it)}
    }
    private val lock=Any()
    private fun record(name:String):File {require(Regex("script_[a-z][a-z0-9_]{0,47}").matches(name) && name !in setOf("script_register","script_list","script_remove")){"SCRIPT_NAME_INVALID：名称须为script_开头"};return File(root,"$name.json")}
    private fun decode(o:JsonObject):Script {
        val name=o["name"]!!.jsonPrimitive.content;record(name)
        val description=o["description"]!!.jsonPrimitive.content;require(description.length in 1..1000 && description.isNotBlank())
        val source=o["source"]!!.jsonPrimitive.content;require(source.toByteArray().size in 1..32768){"SCRIPT_SIZE_LIMIT：脚本最多32KiB"}
        val params=o["parameters"]?.jsonObject?:buildJsonObject{put("type","object");put("properties",buildJsonObject{})}
        require(params["type"]?.jsonPrimitive?.content=="object" && params.toString().length<=8192)
        val allowed=o["allowed_tools"]!!.jsonArray.map{it.jsonPrimitive.content}.toSet()
        require(allowed.size<=20 && allowed.all{Regex("[a-z][a-z0-9_]{0,63}").matches(it) && !it.startsWith("script_") && !it.startsWith("termux_") && it !in setOf("permission_request","request_approval","skill_create","mcp_add")}){"SCRIPT_BRIDGE_DENIED：不能调用脚本、Termux或变更权限/配置的工具"}
        return Script(name,description,params,allowed,source)
    }
    private fun encode(s:Script)=buildJsonObject{put("name",s.name);put("description",s.description);put("parameters",s.parameters);put("allowed_tools",JsonArray(s.allowed.sorted().map{JsonPrimitive(it)}));put("source",s.source);put("sha256",s.hash)}
    fun list():List<Script> = synchronized(lock){root.listFiles()?.filter{it.isFile && it.extension=="json" && !Files.isSymbolicLink(it.toPath())}?.sortedBy{it.name}?.take(50)?.mapNotNull{runCatching{decode(Json.parseToJsonElement(it.readText()).jsonObject).takeIf { script -> script.name == it.nameWithoutExtension }}.getOrNull()}.orEmpty()}
    fun definitions():List<ToolDefinition> {
        if(!enabled())return emptyList()
        val management=listOf(
            ToolDefinition(ToolSchema("script_register","保存脚本manifest并注册为下一轮可调用工具。JavaScript定义function main(args)，通过tools.call(name,args)调用allowed_tools；每个嵌套调用仍经过本轮工具可见性/审批/审计。纯解释器，无Java/文件/网络隐式访问；32KiB源，最多20次桥接，解释执行2秒（桥接等待除外）。替换需重新审批。",REGISTER_PARAMS),false,false,ToolExecutor{raw->
                require(enabled()){"SCRIPT_DISABLED"};val s=decode(Json.parseToJsonElement(raw).jsonObject)
                synchronized(lock){check(root.mkdirs()||root.isDirectory);require(record(s.name).exists()||list().size<50){"SCRIPT_REGISTRY_FULL：最多50个脚本"};val temp=File(root,"${s.name}.tmp");temp.writeText(encode(s).toString());Files.move(temp.toPath(),record(s.name).toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE)}
                ToolResult("已保存 ${s.name}\nsha256=${s.hash}\n后续模型请求可调用；桥接权限仅为：${s.allowed.joinToString()}")
            },approvalLevel={2},approvalSummary={raw->val s=decode(Json.parseToJsonElement(raw).jsonObject);"保存脚本 ${s.name}\nSHA-256=${s.hash}\n可调用工具=${s.allowed.joinToString()}\n嵌套操作仍逐次审批\n源代码：\n${s.source}"}),
            ToolDefinition(ToolSchema("script_list","列出已注册脚本manifest、源代码与哈希；不执行。","""{"type":"object","properties":{}}"""),true,false,ToolExecutor{require(enabled());ToolResult(JsonArray(list().map{encode(it)}).toString())}),
            ToolDefinition(ToolSchema("script_remove","移除name脚本注册；不修改脚本曾操作的文件。","""{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}"""),false,false,ToolExecutor{raw->require(enabled());val name=Json.parseToJsonElement(raw).jsonObject["name"]!!.jsonPrimitive.content;synchronized(lock){require(record(name).isFile){"SCRIPT_NOT_FOUND：$name"};check(record(name).delete())};ToolResult("已移除 $name")},approvalLevel={2}),
        )
        return management+list().map{s->ToolDefinition(ToolSchema(s.name,"${s.description}\n脚本sha256=${s.hash}；允许桥接：${(s.allowed - dev.aiharness.core.engine.TodoToolNames.all).joinToString()}；每个子调用独立审批。",s.parameters.toString()),true,false,object:ToolExecutor{
            override suspend fun execute(argumentsJson:String)=ToolResult("SCRIPT_NO_SCOPED_BRIDGE：必须从会话工具循环调用",true)
            override suspend fun executeWithTools(argumentsJson:String,invoker:ToolInvoker):ToolResult {
                require(enabled()){"SCRIPT_DISABLED"};require(synchronized(lock){record(s.name).isFile && decode(Json.parseToJsonElement(record(s.name).readText()).jsonObject).hash==s.hash}){"SCRIPT_CHANGED：脚本已更新，请重新获取工具列表"}
                return run(s,argumentsJson,invoker)
            }
        }, nestedTodoTools = s.allowed intersect dev.aiharness.core.engine.TodoToolNames.all, sandboxedScript = true)}
    }
    suspend fun run(script:Script,args:String,invoker:ToolInvoker):ToolResult=withContext(Dispatchers.Default){
        require(enabled()){"SCRIPT_DISABLED"};require(args.length<=32768)
        val job=currentCoroutineContext()[Job]
        val trace=mutableListOf<JsonObject>();var calls=0;var deadline=System.nanoTime()+2_000_000_000L
        val factory=object:ContextFactory(){
            override fun makeContext():org.mozilla.javascript.Context=super.makeContext().apply{optimizationLevel=-1;languageVersion=org.mozilla.javascript.Context.VERSION_ES6;instructionObserverThreshold=1000;maximumInterpreterStackDepth=128;setClassShutter{false}}
            override fun observeInstructionCount(cx:org.mozilla.javascript.Context,count:Int){job?.ensureActive();check(System.nanoTime()<deadline){"SCRIPT_CPU_LIMIT：解释执行超过2秒"}}
        }
        try {
            val output=factory.call(ContextAction<String>{cx->
                val scope=cx.initSafeStandardObjects()
                val bridge=object:BaseFunction(){override fun call(cx:org.mozilla.javascript.Context,scope:Scriptable,thisObj:Scriptable,args:Array<out Any>):Any {
                    require(enabled());require(++calls<=20){"SCRIPT_CALL_LIMIT：最多20次工具桥接"};require(args.size==2 && args[0] is String && args[1] is String){"SCRIPT_BRIDGE_JSON_REQUIRED"}
                    val name=args[0] as String;val raw=args[1] as String
                    require(name in script.allowed && !name.startsWith("script_") && !name.startsWith("termux_")){"SCRIPT_TOOL_NOT_DECLARED：$name"};require(raw.length<=32768)
                    Json.parseToJsonElement(raw).jsonObject
                    val started=System.nanoTime()
                    val result=try{runBlocking(job?:kotlin.coroutines.EmptyCoroutineContext){invoker.invoke(name,raw)}}finally{deadline+=System.nanoTime()-started}
                    trace+=buildJsonObject{put("tool",name);put("is_error",result.isError);put("result",result.content.take(2048))}
                    return buildJsonObject{put("content",result.content.take(65536));put("isError",result.isError)}.toString()
                }}
                ScriptableObject.defineProperty(scope,"__bridge",bridge,ScriptableObject.READONLY or ScriptableObject.PERMANENT)
                cx.evaluateString(scope,"var tools=Object.freeze({call:function(n,a){return JSON.parse(__bridge(String(n),JSON.stringify(a)));}});", "bridge",1,null)
                cx.evaluateString(scope,script.source,"${script.name}.js",1,null)
                val parsed=cx.evaluateString(scope,"JSON.parse(${JsonPrimitive(args)})","args",1,null)
                val main=ScriptableObject.getProperty(scope,"main") as? org.mozilla.javascript.Function ?:error("SCRIPT_MAIN_REQUIRED：请定义function main(args)")
                val value=main.call(cx,scope,scope,arrayOf(parsed));ScriptableObject.putProperty(scope,"__result",value)
                org.mozilla.javascript.Context.toString(cx.evaluateString(scope,"JSON.stringify(__result)","result",1,null)).also{require(it.length<=65536){"SCRIPT_OUTPUT_LIMIT"}}
            })
            ToolResult(buildJsonObject{put("script",script.name);put("sha256",script.hash);put("result",output);put("calls",JsonArray(trace))}.toString())
        }catch(e:CancellationException){throw e}catch(e:Throwable){ToolResult("SCRIPT_EXECUTION_FAILED：${e.javaClass.name}: ${e.message}; cause=${e.cause?.toString()}\n${e.stackTrace.take(8).joinToString("\n")}\n已执行子调用（副作用不会自动撤销）：${JsonArray(trace)}",true)}
    }
    companion object {const val REGISTER_PARAMS="""{"type":"object","properties":{"name":{"type":"string","description":"script_开头"},"description":{"type":"string"},"parameters":{"type":"object"},"allowed_tools":{"type":"array","items":{"type":"string"}},"source":{"type":"string","description":"function main(args){return tools.call('file_read',{path:args.path});}"}},"required":["name","description","allowed_tools","source"]}"""}
}
