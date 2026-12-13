package dev.aiharness.device

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Explicit settings diagnostic: real tools download and verify, without installing or authorizing. */
suspend fun runDevelopmentDownloadAcceptance(context:Context,installer:DevelopmentInstaller,access:DevelopmentAccess):String=withContext(Dispatchers.IO){
    val enabled=installer.client.enabled;val authorized=access.termuxAuthorized
    val defs=installer.definitions()
    val guide=defs.first{it.name=="apk_development_guide"}.executor.execute("{}");check(!guide.isError && guide.content.contains("apk_toolchain_prepare") && guide.content.contains("termux_prepare"))
    val toolchain=defs.first{it.name=="apk_toolchain_prepare"}.executor.execute("{\"action\":\"download\"}");check(!toolchain.isError)
    val termux=defs.first{it.name=="termux_prepare"}.executor.execute("{\"action\":\"download\"}");check(!termux.isError)
    val tc=Json.parseToJsonElement(toolchain.content).jsonObject;val tx=Json.parseToJsonElement(termux.content).jsonObject
    check(tc["state"]!!.jsonPrimitive.content=="BUNDLED" && tc["deployment"]!!.jsonPrimitive.content=="embedded" && tc["download_required"]!!.jsonPrimitive.boolean==false);check(tx["sha256"]!!.jsonPrimitive.content==DevelopmentDownloads.TERMUX_SHA256)
    val mirror=installer.verifyTermuxFallback();check(DevelopmentDownloads.sha256(mirror)==DevelopmentDownloads.TERMUX_SHA256)
    check(installer.client.enabled==enabled && access.termuxAuthorized==authorized){"EXECUTION_AUTHORIZATION_CHANGED"}
    val result=buildJsonObject{put("ok",true);put("host_uid",android.os.Process.myUid());put("actual_agent_executors_used",true);put("toolchain",tc);put("termux",tx);put("fallback",buildJsonObject{put("github_failure_simulated",true);put("mirror_network_download_real",true);put("fresh_isolated_cache",true);put("url",DevelopmentDownloads.TERMUX_MIRROR_URL);put("sha256",DevelopmentDownloads.sha256(mirror));put("bytes",mirror.length())});put("skill_built_in",dev.aiharness.agent.SkillCatalog.byId("apk-development")!=null);put("guide_available",true);put("d_enabled_before",enabled);put("d_enabled_after",installer.client.enabled);put("termux_authorized_before",authorized);put("termux_authorized_after",access.termuxAuthorized);put("installation_requested",false)}.toString()
    val out=File(context.getExternalFilesDir(null),"development-download-acceptance").apply{mkdirs()};File(out,"result.json").writeText(result);result
}
