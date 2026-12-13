package dev.aiharness.toolchain.embedded

import android.content.Context
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.TimeUnit

class ToolRuntime(private val context:Context){
    val native: File get() = context.applicationInfo.nativeLibraryDir?.let(::File) ?: throw MissingAsset("nativeLibraryDir")
    val root=File(context.filesDir,"embedded-toolchain/runtime-v1")
    val tools=File(root,"tools")
    val home=File(root,"runtime")
    private val assetRoot = "embedded-toolchain"
    private fun manifest() = JSONObject(openAsset("toolchain-manifest.json").bufferedReader().use { it.readText() })
    private class MissingAsset(path: String) : FileNotFoundException(path)
    private fun openAsset(path: String) = try {
        context.assets.open("$assetRoot/$path")
    } catch (_: FileNotFoundException) {
        throw MissingAsset(path)
    }
    fun prepareResult(): JSONObject? = try {
        prepare()
        null
    } catch (e: Exception) {
        failure("prepare", if (e is MissingAsset) "APK_TOOLCHAIN_ASSETS_MISSING" else "APK_TOOLCHAIN_PREPARE_FAILED", e)
    }
    fun prepare()=synchronized(PREPARE_LOCK){
        val stamp=context.packageManager.getPackageInfo(context.packageName,0).lastUpdateTime
        val marker=File(root,"ready-$stamp");if(marker.isFile)return@synchronized
        val inventory = manifest()
        val payload = inventory.optJSONArray("payload") ?: throw MissingAsset("runtime/tools inventory")
        for (i in 0 until payload.length()) openAsset(payload.getString(i)).close()
        val libraries = inventory.getJSONArray("native")
        for (i in 0 until libraries.length()) {
            val file = libraries.getJSONObject(i).getString("file")
            if (!File(native, file).isFile) throw MissingAsset(file)
        }
        val map=JSONObject(openAsset("runtime-native-map.json").bufferedReader().use{it.readText()})
        root.mkdirs();copy("runtime",home);copy("tools",tools)
        map.keys().forEach{rel->val link=File(home,rel);link.parentFile!!.mkdirs();java.nio.file.Files.deleteIfExists(link.toPath());Os.symlink(File(native,map.getString(rel)).path,link.path)}
        File(root,"tmp").mkdirs();marker.writeText("1")
    }
    private fun copy(asset:String,destination:File){
        val children=context.assets.list("$assetRoot/$asset").orEmpty()
        if(children.isNotEmpty()){destination.mkdirs();children.forEach{copy("$asset/$it",File(destination,it))}}
        else{destination.parentFile!!.mkdirs();openAsset(asset).use{input->destination.outputStream().use{input.copyTo(it)}}}
    }
    data class Result(val exit:Int,val output:String,val timedOut:Boolean=false)
    fun exec(argv:List<String>,cwd:File=root,timeout:Int=120):Result{
        require(argv.isNotEmpty() && File(argv.first()).canonicalFile.parentFile==native.canonicalFile)
        val process=ProcessBuilder(listOf(File(native,"libaihrunner.so").path,timeout.toString())+argv).directory(cwd).redirectErrorStream(true).apply{environment().apply{put("LD_LIBRARY_PATH",native.path);put("JAVA_HOME",home.path);put("HOME",root.path);put("TMPDIR",File(root,"tmp").path);put("PATH","${native.path}:/system/bin");put("LD_PRELOAD",File(native,"libaihcompat.so").path)}}.start()
        val output=StringBuilder();val reader=Thread{process.inputStream.bufferedReader().useLines{lines->lines.forEach{synchronized(output){output.append(it).append('\n');if(output.length>131072)output.delete(0,output.length-131072)}}}}.apply{start()}
        val complete=process.waitFor(timeout.toLong()+5,TimeUnit.SECONDS)
        if(!complete){process.destroy();if(!process.waitFor(2,TimeUnit.SECONDS))process.destroyForcibly()}
        reader.join(5000)
        return Result(if(complete)process.exitValue() else 124,synchronized(output){output.toString()},!complete)
    }
    fun java(main:String,args:List<String>,classpath:List<File> = emptyList(),cwd:File=root,timeout:Int=120)=exec(listOf(File(native,"libaihjava.so").path,home.path,classpath.joinToString(":"){it.path},main)+args,cwd,timeout)
    companion object {
        private val PREPARE_LOCK = Any()
        private fun failure(stage: String, code: String, error: Exception? = null): JSONObject {
            val (message, action) = when (code) {
                "APK_TOOLCHAIN_ASSETS_MISSING" -> "The app package is incomplete." to "Install a complete build of the same app."
                "APK_TOOLCHAIN_PREPARE_FAILED" -> "The embedded runtime could not be prepared." to "Check available storage and retry preparation."
                "TOOLCHAIN_TIMEOUT" -> "The toolchain check timed out." to "Retry the check when the device is less busy."
                else -> "The embedded toolchain check failed." to "Review the failed stage and run the check again."
            }
            return JSONObject().put("ok", false).put("runtime_verified", false).put("deployment", "embedded")
                .put("stage", stage).put("code", code).put("error_code", code).put("message", message).put("action", action)
                .apply {
                    if (code == "APK_TOOLCHAIN_ASSETS_MISSING") {
                        put("retryable", false); put("stop_development", true)
                    }
                    if (error != null) put("detail", "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                }
        }
    }
    fun probe():String = status().getString("probe")
    fun status():JSONObject {
        prepareResult()?.let { return it }
        val commands = listOf<Pair<String, () -> Result>>(
            "javac" to { java("com.sun.tools.javac.Main",listOf("-version")) },
            "D8" to { java("com.android.tools.r8.D8",listOf("--version"),listOf(File(tools,"d8.jar"))) },
            "apksigner" to { java("com.android.apksigner.ApkSignerTool",listOf("version"),listOf(File(tools,"apksigner.jar"))) },
            "aapt2" to { exec(listOf(File(native,"libaihaapt2.so").path,"version")) },
            "busybox" to { exec(listOf(File(native,"libaihbusybox.so").path,"echo","Harness toolchain ready")) }
        )
        val probe=StringBuilder();val stages=org.json.JSONArray();var failure:JSONObject?=null
        for ((name, command) in commands) {
            val result = try { command() } catch (e: Exception) {
                failure = failure(name, "APK_TOOLCHAIN_PROBE_FAILED", e)
                break
            }
            probe.append("$name exit=${result.exit}\n${result.output}\n")
            stages.put(JSONObject().put("name",name).put("exit",result.exit))
            if (RuntimeDiagnostics.isEnvironmentFailure(result)) {
                failure = RuntimeDiagnostics.failure(result).put("stage", name)
                break
            }
            if (result.exit != 0 && failure == null) {
                failure = failure(name, if (result.exit == 124) "TOOLCHAIN_TIMEOUT" else "APK_TOOLCHAIN_PROBE_FAILED")
                    .put("native_exit", result.exit)
            }
        }
        val response=failure ?: JSONObject().put("ok",true).put("runtime_verified",true)
        val version=manifest().getString("version")
        return response.put("version",version).put("deployment","embedded").put("uid",android.os.Process.myUid()).put("probe",probe.toString()).put("stages",stages)
            .put("formats","java_xml,webview; no Gradle dependency resolution")
    }
}
