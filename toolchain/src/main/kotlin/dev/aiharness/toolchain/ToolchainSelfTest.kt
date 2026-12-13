package dev.aiharness.toolchain

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

/** Explicit diagnostics: owned fixed sources, no downloaded project, no installation or network. */
object ToolchainSelfTest {
 fun run(context:Context):JSONObject{
    val id="selfcheck_"+UUID.randomUUID().toString().replace("-","").take(12);val base=File(context.cacheDir,id).apply{mkdirs()};val zip=File(base,"source.zip")
    val pkg="dev.aiharness.generated.selfcheck";val path=pkg.replace('.','/')
    val entries=linkedMapOf(
        "project.json" to JSONObject().put("package",pkg).put("test_main","$pkg.LogicTest").toString(),
        "AndroidManifest.xml" to """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg" android:versionCode="1" android:versionName="1.0"><uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/><application android:label="Harness 端侧构建验收" android:theme="@android:style/Theme.Material.Light.NoActionBar" android:allowBackup="false"><activity android:name=".MainActivity" android:exported="true"><intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity></application></manifest>""",
        "res/values/strings.xml" to """<resources><string name="welcome">此APK由手机离线编译、测试和签名</string></resources>""",
        "src/$path/MainActivity.java" to """package $pkg;public class MainActivity extends android.app.Activity{public void onCreate(android.os.Bundle b){super.onCreate(b);android.widget.TextView view=new android.widget.TextView(this);view.setText(R.string.welcome);view.setTextSize(24);view.setPadding(32,80,32,32);setContentView(view);}}""",
        "src/$path/Logic.java" to """package $pkg;public class Logic{public static int add(int a,int b){return a+b;}}""",
        "tests/LogicTest.java" to """package $pkg;public class LogicTest{public static void main(String[]args){if(Logic.add(20,22)!=42)throw new AssertionError("bad math");System.out.println("PASS: 20+22=42");}}"""
    )
    fun pack(){ZipOutputStream(zip.outputStream()).use{out->entries.forEach{(path,text)->out.putNextEntry(ZipEntry(path));out.write(text.toByteArray());out.closeEntry()}}}
    fun perform(op:String):JSONObject{pack();return ApkPipeline(context).perform(JSONObject().put("op",op).put("project",id).put("source_uri",Uri.fromFile(zip).toString()))}
    val first=perform("build");check(first.optBoolean("ok")){first.toString()};val firstSigner=first.getString("log").lineSequence().first{it.contains("certificate SHA-256 digest:")}
    entries["tests/LogicTest.java"]="""package $pkg;public class LogicTest{public static void main(String[]args){throw new AssertionError("INTENTIONAL_SELFTEST_FAILURE");}}"""
    val failed=perform("test");check(!failed.optBoolean("ok") && failed.toString().contains("INTENTIONAL_SELFTEST_FAILURE")){"TEST_FAILURE_NOT_PROPAGATED"}
    entries["tests/LogicTest.java"]="""package $pkg;public class LogicTest{public static void main(String[]args){if(Logic.add(20,22)!=42)throw new AssertionError();System.out.println("PASS updated test");}}"""
    entries["AndroidManifest.xml"]=entries.getValue("AndroidManifest.xml").replace("versionCode=\"1\"","versionCode=\"2\"")
    val second=perform("build");check(second.optBoolean("ok")){second.toString()};val secondSigner=second.getString("log").lineSequence().first{it.contains("certificate SHA-256 digest:")};check(firstSigner==secondSigner){"PROJECT_SIGNING_KEY_CHANGED"}
    val saved=File(context.getExternalFilesDir(null),"selftest-app.apk");context.contentResolver.openInputStream(Uri.parse(second.getString("artifact_uri")))!!.use{input->saved.outputStream().use{input.copyTo(it)}}
    val result=JSONObject().put("ok",true).put("uid",android.os.Process.myUid()).put("page_size",android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)).put("tests_ran",true).put("intentional_test_failure_propagated",true).put("signing_key_reused",true).put("app_installed",false).put("apk_path",saved.path).put("build",second)
    File(context.getExternalFilesDir(null),"selftest-result.json").writeText(result.toString());android.util.Log.i("AIH-TOOLCHAIN-TEST",result.toString());return result
 }
}
