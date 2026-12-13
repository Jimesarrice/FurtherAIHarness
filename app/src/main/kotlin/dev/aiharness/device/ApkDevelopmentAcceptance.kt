package dev.aiharness.device

import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Explicit settings diagnostic: actual Agent executors and the APP-bundled runtime, no companion IPC. */
suspend fun runApkDevelopmentAcceptance(context:Context,tools:ApkDevelopmentTools):JsonObject=withContext(Dispatchers.IO){
    check(tools.client.enabled){"请先在本页手动加载D工具链"}
    val name="accept_"+UUID.randomUUID().toString().replace("-","").take(12);val pkg="dev.aiharness.generated.$name"
    val definitions=tools.definitions().associateBy{it.name}
    suspend fun call(tool:String,args:JsonObject)=definitions.getValue(tool).executor.execute(args.toString())
    fun args(vararg fields:Pair<String,String>)=buildJsonObject{put("name",name);fields.forEach{put(it.first,it.second)}}
    call("apk_project_create",args("package" to pkg,"title" to "Harness Agent端侧构建验收"))
    val first=call("apk_build",args());check(!first.isError){first.content};val firstJson=Json.parseToJsonElement(first.content).jsonObject
    val testPath="tests/${pkg.replace('.','/')}/LogicTest.java"
    val original=call("apk_project_file",args("op" to "read","path" to testPath)).content
    call("apk_project_file",args("op" to "write","path" to testPath,"content" to "package $pkg; public class LogicTest {public static void main(String[]args){throw new AssertionError(\"EXPECTED_AGENT_TEST_FAILURE\");}}"))
    val failure=call("apk_test",args());check(failure.isError && failure.content.contains("EXPECTED_AGENT_TEST_FAILURE")){"TEST_FAILURE_NOT_PROPAGATED"}
    val staleInstall=runCatching{call("apk_install",args())};check(staleInstall.exceptionOrNull()?.message?.contains("SOURCE_CHANGED_REBUILD_REQUIRED")==true){"STALE_BUILD_NOT_REJECTED"}
    call("apk_project_file",args("op" to "write","path" to testPath,"content" to original))
    val second=call("apk_build",args());check(!second.isError){second.content};val secondJson=Json.parseToJsonElement(second.content).jsonObject
    fun signer(j:JsonObject)=j.s("log").lineSequence().first{it.contains("certificate SHA-256 digest:")}
    check(signer(firstJson)==signer(secondJson)){"SIGNING_KEY_CHANGED"}
    val external=File(context.getExternalFilesDir(null),"apk-development-acceptance").apply{mkdirs()};val apk=File(secondJson.s("apk_path"));apk.copyTo(File(external,"agent-built.apk"),overwrite=true)
    val summary=buildJsonObject{put("ok",true);put("name",name);put("package",pkg);put("host_uid",android.os.Process.myUid());put("agent_executors_used",true);put("signature_binder_ipc",false);put("deployment","embedded");put("companion_required",false);put("intentional_test_failure_propagated",true);put("stale_install_rejected",true);put("signing_key_reused",true);put("installed",false);put("apk_path",apk.path);put("sha256",secondJson.s("sha256"));put("build",secondJson)}
    File(external,"result.json").writeText(summary.toString());summary
}
