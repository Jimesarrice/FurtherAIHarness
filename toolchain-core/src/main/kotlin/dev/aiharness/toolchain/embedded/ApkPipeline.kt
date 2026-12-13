package dev.aiharness.toolchain.embedded

import android.os.Process
import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream
import java.util.zip.ZipFile
import java.security.MessageDigest

/** Embedded Java/XML pipeline. Native/JVM children share the host UID; explicit D consent is required. */
class ApkPipeline(private val context:Context){
    private val runtime=ToolRuntime(context)
    private val jobs=File(context.filesDir,"embedded-toolchain/jobs").apply{mkdirs()}
    fun perform(request:JSONObject):JSONObject {
        if(request.optString("op")=="status")return runtime.status()
        runtime.prepareResult()?.let { return it }
        val project=request.getString("project");require(Regex("[a-z][a-z0-9_-]{0,47}").matches(project))
        val id=UUID.randomUUID().toString();val job=File(jobs,id).apply{check(mkdir())};val source=File(job,"project").apply{mkdir()}
        File(request.getString("source_zip")).also{require(it.canonicalFile.parentFile==File(context.cacheDir,"outgoing").canonicalFile && it.isFile && it.length()<=64L*1024*1024){"SOURCE_ARCHIVE_INVALID"}}.inputStream().use{input->ZipInputStream(input).use{zip->
            var count=0;var total=0L
            while(true){val entry=zip.nextEntry?:break;require(++count<=4096 && !entry.name.startsWith("/") && entry.name.split('/').none{it==".."});val dest=File(source,entry.name).canonicalFile;require(dest.path.startsWith(source.canonicalPath+File.separator) && !entry.name.contains('\\')){"PROJECT_ZIP_PATH"}
                if(entry.isDirectory){dest.mkdirs();continue};dest.parentFile!!.mkdirs();dest.outputStream().use{out->val buffer=ByteArray(32768);var fileBytes=0L;while(true){val n=zip.read(buffer);if(n<0)break;total+=n;fileBytes+=n;require(total<=64L*1024*1024 && fileBytes<=16L*1024*1024){"PROJECT_SIZE_LIMIT"};out.write(buffer,0,n)}}
            }
        }}
        val config=JSONObject(File(source,"project.json").readText());val pkg=config.getString("package");require(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+").matches(pkg));require(!pkg.startsWith("com.jimes.aiharness") && !pkg.startsWith("com.ruijiewl.furtherharness")){"RESERVED_PACKAGE"}
        val output=File(job,"out").apply{mkdir()};val log=StringBuilder();val stages=org.json.JSONArray();var runtimeFailure:JSONObject?=null;var failedStage:String?=null
        fun step(name:String,run:()->ToolRuntime.Result){val start=System.currentTimeMillis();failedStage=name;val r=run();if(RuntimeDiagnostics.isEnvironmentFailure(r))runtimeFailure=RuntimeDiagnostics.failure(r);log.append("=== $name exit=${r.exit} ===\n${r.output}\n");File(job,"build.log").writeText(log.toString());stages.put(JSONObject().put("name",name).put("exit",r.exit).put("elapsed_ms",System.currentTimeMillis()-start));check(r.exit==0){"$name failed (exit=${r.exit}): ${r.output.takeLast(16000)}"};failedStage=null}
        try {
            val classes=File(output,"classes").apply{mkdir()};val dex=File(output,"dex").apply{mkdir()};val android=File(runtime.tools,"android.jar")
            val sources=File(source,"src").walkTopDown().filter{it.isFile && it.extension=="java"}.sortedBy{it.path}.toList();require(sources.isNotEmpty() && sources.size<=512){"SOURCE_JAVA_REQUIRED"}
            val libs=File(source,"libs").listFiles().orEmpty().filter{it.isFile && it.extension=="jar"};require(libs.size<=20){"PROJECT_SIZE_LIMIT"}
            val resource=File(output,"resources.apk");val compiled=File(output,"resources.zip");val aapt=File(runtime.native,"libaihaapt2.so").path
            val res=File(source,"res");if(res.isDirectory && res.walkTopDown().any{it.isFile})step("resources_compile"){runtime.exec(listOf(aapt,"compile","--dir",res.path,"-o",compiled.path),source)}
            val link=mutableListOf(aapt,"link","-o",resource.path,"--manifest",File(source,"AndroidManifest.xml").path,"-I",android.path,"--min-sdk-version","26","--target-sdk-version","36","--java",File(output,"generated").path,"--auto-add-overlay")
            if(compiled.isFile)link+=listOf("-R",compiled.path);File(source,"assets").takeIf{it.isDirectory}?.let{link+=listOf("-A",it.path)}
            step("resources_link"){runtime.exec(link,source)}
            val generated=File(output,"generated").walkTopDown().filter{it.isFile && it.extension=="java"}.toList()
            step("javac"){runtime.java("com.sun.tools.javac.Main",listOf("-proc:none","-encoding","UTF-8","-source","17","-target","17","-classpath",(listOf(android)+libs).joinToString(":"){it.path},"-d",classes.path)+(sources+generated).map{it.path},cwd=source)}
            val testFiles=File(source,"tests").walkTopDown().filter{it.isFile && it.extension=="java"}.toList();var tested=false
            if(testFiles.isNotEmpty()){
                require(testFiles.size<=256){"PROJECT_SIZE_LIMIT"};val tests=File(output,"tests").apply{mkdir()}
                step("test_compile"){runtime.java("com.sun.tools.javac.Main",listOf("-proc:none","-encoding","UTF-8","-classpath",(listOf(classes,android)+libs).joinToString(":"){it.path},"-d",tests.path)+testFiles.map{it.path},cwd=source)}
                val main=config.optString("test_main");require(Regex("[A-Za-z_$][A-Za-z0-9_.$]*").matches(main)){"TEST_MAIN_REQUIRED"}
                step("logic_tests"){runtime.java(main,emptyList(),listOf(tests,classes)+libs,source,30)};tested=true
            }
            if(request.optString("op")=="test")return JSONObject().put("ok",tested).put("deployment","embedded").put("uid",Process.myUid()).put("project",project).put("job_id",id).put("tests_ran",tested).apply { if(!tested) put("code","NO_LOGIC_TESTS") }.put("message",if(tested)"JVM logic tests passed; Android UI not exercised" else "No tests supplied; do not report tested").put("stages",stages).put("log",log.toString().takeLast(24000))
            val classfiles=classes.walkTopDown().filter{it.isFile && it.extension=="class"}.map{it.path}.toList();require(classfiles.size<=2048){"PROJECT_SIZE_LIMIT"}
            step("d8"){runtime.java("com.android.tools.r8.D8",listOf("--min-api","26","--lib",android.path,"--output",dex.path)+classfiles+libs.map{it.path},listOf(File(runtime.tools,"d8.jar")),source,180)}
            val unsigned=File(output,"unsigned.apk")
            step("package_align"){runtime.java("dev.aiharness.toolchain.support.ArchiveMain",listOf(resource.path,dex.path,unsigned.path),listOf(File(runtime.tools,"aih-build-support.jar")),source)}
            val keys=File(context.filesDir,"embedded-toolchain/signing/$project").apply{mkdirs()};val key=File(keys,"key.p12");val passwordFile=File(keys,"password")
            if(!key.exists()){
                check(!request.optBoolean("require_existing_signing")){"APK_PROJECT_SIGNING_MIGRATION_REQUIRED"}
                if(!passwordFile.exists())passwordFile.writeText(UUID.randomUUID().toString()+UUID.randomUUID())
                val stagedKey=File(job,"signing-key.p12")
                step("create_project_signing_key"){runtime.java("sun.security.tools.keytool.Main",listOf("-genkeypair","-storetype","PKCS12","-keystore",stagedKey.path,"-storepass:file",passwordFile.path,"-keypass:file",passwordFile.path,"-alias","app","-keyalg","RSA","-keysize","2048","-validity","10000","-dname","CN=Harness generated $project","-noprompt"),cwd=source)}
                java.nio.file.Files.move(stagedKey.toPath(),key.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            }
            require(passwordFile.isFile){"SIGNING_PASSWORD_MISSING"}
            val signed=File(output,"app-signed.apk")
            step("sign"){runtime.java("com.android.apksigner.ApkSignerTool",listOf("sign","--ks",key.path,"--ks-key-alias","app","--ks-pass","file:${passwordFile.path}","--min-sdk-version","26","--out",signed.path,unsigned.path),listOf(File(runtime.tools,"apksigner.jar")),source)}
            step("verify_signature"){runtime.java("com.android.apksigner.ApkSignerTool",listOf("verify","--verbose","--print-certs",signed.path),listOf(File(runtime.tools,"apksigner.jar")),source)}
            @Suppress("DEPRECATION") val parsed=context.packageManager.getPackageArchiveInfo(signed.path,0)?:error("APK_PARSE_FAILED")
            check(parsed.packageName==pkg){"MANIFEST_PACKAGE_MISMATCH"}
            ZipFile(signed).use{z->check(z.getEntry("AndroidManifest.xml")!=null && z.getEntry("classes.dex")!=null)}
            val hash=MessageDigest.getInstance("SHA-256").digest(signed.readBytes()).joinToString(""){"%02x".format(it)}
            val result=JSONObject().put("ok",true).put("deployment","embedded").put("uid",Process.myUid()).put("project",project).put("job_id",id).put("package",pkg).put("tests_ran",tested).put("stages",stages).put("sha256",hash).put("bytes",signed.length()).put("artifact_uri","embedded://${context.packageName}/$id/app-signed.apk").put("log",log.toString().takeLast(24000)).put("test_scope",if(tested)"JVM logic tests; Android UI requires installation/runtime acceptance" else "Build and signature verification only; no logic tests supplied")
            File(job,"result.json").writeText(result.toString());return result
        }catch(e:Exception){return (runtimeFailure ?: JSONObject()).put("ok",false).put("deployment","embedded").put("uid",Process.myUid()).put("project",project).put("job_id",id).put("error",e.message).put("stage",failedStage).put("stages",stages).put("log",log.toString().takeLast(24000))}
    }
}
