package dev.aiharness.toolchain

import android.content.Context
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class ToolRuntime(private val context:Context){
    val native=File(context.applicationInfo.nativeLibraryDir)
    val root=File(context.filesDir,"runtime-v1")
    val tools=File(root,"tools")
    val home=File(root,"runtime")
    fun prepare()=synchronized(PREPARE_LOCK){
        val stamp=context.packageManager.getPackageInfo(context.packageName,0).lastUpdateTime
        val marker=File(root,"ready-$stamp");if(marker.isFile)return@synchronized
        root.mkdirs();copy("runtime",home);copy("tools",tools)
        val map=JSONObject(context.assets.open("runtime-native-map.json").bufferedReader().use{it.readText()})
        map.keys().forEach{rel->val link=File(home,rel);link.parentFile!!.mkdirs();java.nio.file.Files.deleteIfExists(link.toPath());Os.symlink(File(native,map.getString(rel)).path,link.path)}
        File(root,"tmp").mkdirs();marker.writeText("1")
    }
    private fun copy(asset:String,destination:File){
        val children=context.assets.list(asset).orEmpty()
        if(children.isNotEmpty()){destination.mkdirs();children.forEach{copy("$asset/$it",File(destination,it))}}
        else{destination.parentFile!!.mkdirs();context.assets.open(asset).use{input->destination.outputStream().use{input.copyTo(it)}}}
    }
    data class Result(val exit:Int,val output:String,val timedOut:Boolean=false)
    fun exec(argv:List<String>,cwd:File=root,timeout:Int=120):Result{
        require(argv.isNotEmpty() && File(argv.first()).canonicalFile.parentFile==native.canonicalFile)
        val process=ProcessBuilder(listOf(File(native,"libaihrunner.so").path,timeout.toString())+argv).directory(cwd).redirectErrorStream(true).apply{environment().apply{put("LD_LIBRARY_PATH",native.path);put("JAVA_HOME",home.path);put("HOME",context.filesDir.path);put("TMPDIR",File(root,"tmp").path);put("PATH","${native.path}:/system/bin");put("LD_PRELOAD",File(native,"libaihcompat.so").path)}}.start()
        val output=StringBuilder();val reader=Thread{process.inputStream.bufferedReader().useLines{lines->lines.forEach{synchronized(output){output.append(it).append('\n');if(output.length>131072)output.delete(0,output.length-131072)}}}}.apply{start()}
        val complete=process.waitFor(timeout.toLong()+5,TimeUnit.SECONDS)
        if(!complete){process.destroy();if(!process.waitFor(2,TimeUnit.SECONDS))process.destroyForcibly()}
        reader.join(5000)
        return Result(if(complete)process.exitValue() else 124,synchronized(output){output.toString()},!complete)
    }
    fun java(main:String,args:List<String>,classpath:List<File> = emptyList(),cwd:File=root,timeout:Int=120)=exec(listOf(File(native,"libaihjava.so").path,home.path,classpath.joinToString(":"){it.path},main)+args,cwd,timeout)
    companion object {private val PREPARE_LOCK=Any()}
    fun probe():String = status().getString("probe")
    fun status():JSONObject {
        prepare()
        val commands = listOf<Pair<String, () -> Result>>(
            "javac" to { java("com.sun.tools.javac.Main",listOf("-version")) },
            "D8" to { java("com.android.tools.r8.D8",listOf("--version"),listOf(File(tools,"d8.jar"))) },
            "apksigner" to { java("com.android.apksigner.ApkSignerTool",listOf("version"),listOf(File(tools,"apksigner.jar"))) },
            "aapt2" to { exec(listOf(File(native,"libaihaapt2.so").path,"version")) },
            "busybox" to { exec(listOf(File(native,"libaihbusybox.so").path,"echo","Harness toolchain ready")) }
        )
        val probe=StringBuilder();val stages=org.json.JSONArray();var failure:JSONObject?=null;var allPassed=true
        for ((name, command) in commands) {
            val result=command();probe.append("$name exit=${result.exit}\n${result.output}\n")
            stages.put(JSONObject().put("name",name).put("exit",result.exit))
            if(result.exit!=0)allPassed=false
            if(RuntimeDiagnostics.isEnvironmentFailure(result)){failure=RuntimeDiagnostics.failure(result);break}
        }
        val response=failure ?: JSONObject().put("ok",allPassed).put("runtime_verified",allPassed)
        @Suppress("DEPRECATION") val version=context.packageManager.getPackageInfo(context.packageName,0).versionName
        return response.put("version",version).put("probe",probe.toString()).put("stages",stages)
            .put("formats","java_xml,webview; no Gradle dependency resolution")
    }
}
