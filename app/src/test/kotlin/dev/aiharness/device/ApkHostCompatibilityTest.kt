package dev.aiharness.device

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[26],shadows=[ProjectStorageEnvironment::class])
class ApkHostCompatibilityTest {
    @Test fun androidApiBoundaryArchitectureAndPageSizes() {
        assertFalse(ApkHostCompatibility(25,listOf("arm64-v8a"),4096,true).compatible)
        for(api in listOf(26,27,28,29,30,31,32,33,34,35,36,37)) for(page in listOf(4096L,16384L)) {
            val c=ApkHostCompatibility(api,listOf("arm64-v8a","armeabi-v7a"),page,true)
            assertTrue(c.compatible);assertNull(c.rejection())
            assertEquals(36,c.json()["compile_api"]!!.jsonPrimitive.int)
            assertEquals(26,c.json()["host_min_api"]!!.jsonPrimitive.int)
        }
        for(abi in listOf("armeabi-v7a","x86","x86_64",""))assertFalse(ApkHostCompatibility(36,listOf(abi),4096,true).compatible)
        assertFalse(ApkHostCompatibility(36,listOf("arm64-v8a"),65536,true).compatible)
        assertFalse(ApkHostCompatibility(36,listOf("arm64-v8a"),4096,false).compatible)
    }
    @Test fun structuredRejectionIsTerminalAndContainsActualAndRequiredVersions() {
        val result=ApkHostCompatibility(25,listOf("x86"),4096,true).rejection()!!
        assertTrue(result.isError);assertNotNull(result.terminalMessage)
        val j=Json.parseToJsonElement(result.content).jsonObject
        assertEquals("APK_DEVELOPMENT_INCOMPATIBLE",j["error_code"]!!.jsonPrimitive.content)
        assertFalse(j["retryable"]!!.jsonPrimitive.boolean);assertTrue(j["stop_development"]!!.jsonPrimitive.boolean)
        assertEquals(25,j["compatibility"]!!.jsonObject["current_api"]!!.jsonPrimitive.int)
        assertTrue(result.terminalMessage!!.contains("API 26"));assertTrue(result.terminalMessage!!.contains("不要重试"))
    }
    @Test fun incompatibleCallsStopBeforeConfigurationPermissionsProjectCreationOrNetwork()=runBlocking {
        ShadowBuild.setSupportedAbis(arrayOf("x86_64"))
        val app=ApplicationProvider.getApplicationContext<Application>();app.getSharedPreferences("apk-toolchain-integrated",0).edit().clear().commit()
        ProjectStorageEnvironment.permitted=false
        val broker=CapabilityBroker(app);val client=ApkToolchainClient(app,broker);val tools=ApkDevelopmentTools(app,client,broker)
        for(tool in tools.definitions()) {
            val result=tool.executor.execute("{}")
            assertTrue(result.isError,tool.name);assertNotNull(result.terminalMessage,tool.name)
            assertNotNull(tool.preflight!!.invoke(),tool.name)
        }
        val installer=DevelopmentInstaller(app,broker,client,TermuxBridge(app,DevelopmentAccess(app),broker))
        for(action in listOf("status","download","install","open","settings")) assertNotNull(installer.prepare(false,action).terminalMessage)
        assertNotNull(installer.definitions().first{it.name=="apk_development_guide"}.executor.execute("{}").terminalMessage)
        assertFailsWith<IllegalStateException>{client.initialize()}
        assertEquals("APK_DEVELOPMENT_INCOMPATIBLE",client.request(buildJsonObject{put("op","status")})["error_code"]!!.jsonPrimitive.content)
        assertFalse(client.enabled)
        Unit
    }
    @Test fun lowestSupportedApiCanReportHostCompatibilityWithoutRunningToolchain() {
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))
        val app=ApplicationProvider.getApplicationContext<Application>();val client=ApkToolchainClient(app,CapabilityBroker(app))
        assertTrue(client.compatibility().compatible)
        val c=Json.parseToJsonElement(client.status()).jsonObject["compatibility"]!!.jsonObject
        assertEquals(26,c["current_api"]!!.jsonPrimitive.int);assertFalse(c["runtime_verified"]!!.jsonPrimitive.boolean)
    }
}
