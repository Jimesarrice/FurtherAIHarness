package dev.aiharness.device

import android.content.Context
import dev.aiharness.agent.*
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*

/** Real policy/decorator/quota code, isolated preferences and a network-free backend. */
object SensitiveRouteAcceptance {
 suspend fun run(context:Context,host:AndroidHostTools,root:File):JsonObject {
  val productionQuota=host.cloudQuota.status();val oldRoute=host.route
  val file=File(root,"银行-审批测试.txt").apply{writeText("银行 密码 acceptance fixture")}
  val plain=File(root,"route-change.txt").apply{writeText("密码 fixture")}
  val pem=File(root,"credential.pem").apply{writeText("fixture credential only; not a real key")}
  val original=host.definitions().last{it.name=="doc_parse"}
  val cases=mutableListOf<JsonElement>()
  suspend fun scenario(mode:ApprovalMode,allow:Boolean,enabled:Boolean,engine:String="cloud"):JsonObject {
   val name="acceptance-quota-${UUID.randomUUID()}";val quota=CloudParseQuota.isolatedForAcceptance(context,name)
   var approvals=0;var backendCalls=0;val trace=mutableListOf<String>()
   try{
    quota.configureBudget(100,1);quota.enabled=enabled
    val runner=DocumentParseRunner(local={f,_,pages->LocalDocumentParser(context).parse(f,pages)},sensitive={AndroidHostTools.sensitive(it)},preflight={trace+="quota_check";quota.checkAvailable(it)},analyze={f,_->trace+="quota_reserve";quota.reserve(f.length());trace+="simulated_upload";backendCalls++;"模拟成功；无网络调用"},cache=context.cacheDir,approvalMode=mode.name)
    val raw=buildJsonObject{put("path",file.path);put("engine",engine)}.toString()
    val tool=host.decorate(original.copy(executor=ToolExecutor{runner.run(file,engine,"cloud_allowed",false,null,"fixture")}))
    val risk=tool.approvalLevel!!.invoke(raw);check(risk==if(engine=="auto")0 else 3)
    val gate=ApprovalGate(Approver{_,_,summary->approvals++;trace+="approval_$approvals";check(summary.startsWith("L$risk"));allow},mode={mode})
    val decision=gate.decide(tool,raw,"acceptance-${UUID.randomUUID()}")
    val result=if(decision==PreToolDecision.Allow)tool.executor.execute(raw) else {tool.onDenied?.invoke(raw,"acceptance denied");null}
    val calls=Json.parseToJsonElement(quota.status()).jsonObject["used_calls"]!!.jsonPrimitive.int
    val expectedApprovals=when{mode==ApprovalMode.FULL || engine=="auto"->0;else->1}
    check(approvals==expectedApprovals)
    val expectedBackend=if(engine=="cloud" && enabled && (allow || mode==ApprovalMode.FULL))1 else 0
    check(backendCalls==expectedBackend && calls==expectedBackend)
    if(engine=="auto")check(result!=null && !result.isError && result.content.contains("SENSITIVE_AUTO_LOCAL"))
    if(result!=null && engine=="cloud" && !enabled)check(result.content.contains("CLOUD_QUOTA_DISABLED"))
    if(mode!=ApprovalMode.FULL && allow && engine=="cloud")check(trace.indexOf("approval_1")<trace.indexOf("quota_check"))
    return buildJsonObject{put("mode",mode.name);put("engine",engine);put("quota_enabled",enabled);put("allow",allow);put("risk_level",risk);put("approval_rounds",approvals);put("decision",if(decision==PreToolDecision.Allow)"allow" else "deny");put("simulated_upload_calls",backendCalls);put("quota_used_calls",calls);put("trace",JsonArray(trace.map{JsonPrimitive(it)}));put("no_network",true)}
   }finally{check(context.deleteSharedPreferences(name)){"隔离配额清理失败"}}
  }
  try{
   host.route="cloud_allowed"
   cases+=scenario(ApprovalMode.AUTOMATIC,false,true)
   cases+=scenario(ApprovalMode.AUTOMATIC,true,true)
   cases+=scenario(ApprovalMode.MANUAL,true,true)
   cases+=scenario(ApprovalMode.FULL,true,true)
   cases+=scenario(ApprovalMode.AUTOMATIC,true,false)
   cases+=scenario(ApprovalMode.AUTOMATIC,true,true,"auto")
   val pemRaw=buildJsonObject{put("path",pem.path);put("engine","auto")}.toString();val pemTool=host.decorate(original)
   check(pemTool.approvalLevel!!.invoke(pemRaw)==0)
   val pemResult=pemTool.executor.execute(pemRaw);check(pemResult.isError && pemResult.content.contains("SENSITIVE_AUTO_LOCAL") && pemResult.content.contains("本地失败不会自动上传"))
   val changedRaw=buildJsonObject{put("path",plain.path);put("engine","auto")}.toString();val changed=host.decorate(original)
   check(changed.approvalLevel!!.invoke(changedRaw)==0);plain.writeText("benign replacement")
   val changedResult=changed.executor.execute(changedRaw);check(changedResult.isError && changedResult.content.contains("APPROVAL_CONTEXT_CHANGED"))
   check(host.cloudQuota.status()==productionQuota){"线上配额发生变化"}
   return buildJsonObject{put("cases",JsonArray(cases));put("pem_auto_expected_local_format_error",true);put("changed_route_expected_reapproval",true);put("production_quota_unchanged",true);put("gate_order","classification -> approval policy -> quota -> upload");put("network_requests",0)}
  }finally{host.route=oldRoute;check(host.cloudQuota.status()==productionQuota){"线上配额发生变化"}}
 }
}
