package dev.aiharness.device

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],shadows=[ProjectStorageEnvironment::class])
class ApkDevelopmentToolsTest {
    private fun setup():Pair<ApkToolchainClient,ApkDevelopmentTools>{val app=ApplicationProvider.getApplicationContext<Application>();org.robolectric.shadows.ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"));app.getSharedPreferences("apk-toolchain-integrated",0).edit().clear().commit();ProjectStorageEnvironment.permitted=true;val broker=CapabilityBroker(app);val client=ApkToolchainClient(app,broker);return client to ApkDevelopmentTools(app,client,broker)}
    private fun assertCode(result: dev.aiharness.agent.ToolResult, code: String) {
        assertTrue(result.isError)
        assertNull(result.terminalMessage, "Correctable validation errors should not end the tool loop")
        val data=Json.parseToJsonElement(result.content).jsonObject
        assertEquals(code,data.s("code"))
        assertTrue(data.s("message").isNotBlank())
        assertTrue(data.s("action").isNotBlank())
    }
    @Test fun defaultDisabledAndNoAgentToolCanEnableIt()=runBlocking {
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        val(client,tools)=setup();assertFalse(client.enabled);assertTrue(tools.definitions().none{it.name.contains("enable") || it.name.contains("download")})
        val create=tools.definitions().first{it.name=="apk_project_create"};assertCode(create.executor.execute("{}"),"APK_TOOLCHAIN_DISABLED")
        assertTrue(tools.definitions().first{it.name=="apk_toolchain_status"}.executor.execute("{}").content.contains("\"enabled\":false"));Unit
    }
    @Test fun sourceCannotEscapeAndGeneratedBuildRequiresL3()=runBlocking {
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        val(client,tools)=setup();client.enabled=true;val name="test_${UUID.randomUUID().toString().replace("-","").take(12)}"
        tools.definitions().first{it.name=="apk_project_create"}.executor.execute("""{"name":"$name","package":"dev.example.acceptance","title":"A & B"}""")
        val file=tools.definitions().first{it.name=="apk_project_file"}
        listOf("../outside.java","../../project.json","/data/escape","build/app-signed.apk","bad\\\\path.java").forEach{path->assertTrue(file.executor.execute("""{"name":"$name","op":"write","path":"$path","content":"not allowed"}""").isError)}
        tools.definitions().filter{it.name in setOf("apk_build","apk_test","apk_install","apk_run")}.forEach{assertEquals(3,it.approvalLevel!!.invoke("{}"))}
        assertEquals(0,file.approvalLevel!!.invoke("""{"op":"read"}"""));assertTrue(File(tools.projects,"$name/AndroidManifest.xml").readText().contains("A &amp; B"));val config=org.json.JSONObject(File(tools.projects,"$name/project.json").readText());assertEquals("dev.example.acceptance",config.getString("package"));assertEquals("dev.example.acceptance.LogicTest",config.getString("test_main"));Unit
    }
    @Test fun projectWritesHaveLimitsAndRuntimeIsBundled()=runBlocking {
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        val(client,tools)=setup();assertTrue(client.status().contains("\"deployment\":\"embedded\""));assertFalse(client.enabled)
        client.enabled=true;assertCode(tools.definitions().first{it.name=="apk_project_create"}.executor.execute("""{"name":"invalid","package":"com.jimes.aiharness.fake"}"""),"PACKAGE_INVALID_OR_RESERVED")
        assertCode(tools.definitions().first{it.name=="apk_project_create"}.executor.execute("""{"name":"invalid2","package":"com.ruijiewl.furtherharness.fake"}"""),"PACKAGE_INVALID_OR_RESERVED")
        assertFalse(File(tools.projects,"invalid").exists());Unit
    }
}
