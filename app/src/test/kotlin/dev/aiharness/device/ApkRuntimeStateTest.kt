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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[30])
class ApkRuntimeStateTest {
    private fun setup():ApkToolchainClient {
        val app=ApplicationProvider.getApplicationContext<Application>();app.getSharedPreferences("apk-toolchain-integrated",0).edit().clear().commit()
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"));return ApkToolchainClient(app,CapabilityBroker(app))
    }
    private fun updateHost(){val app=ApplicationProvider.getApplicationContext<Application>();@Suppress("DEPRECATION") val info=app.packageManager.getPackageInfo(app.packageName,0);info.lastUpdateTime+=1000;Shadows.shadowOf(app.packageManager).installPackage(info)}
    private fun failure()=buildJsonObject{put("ok",false);put("log","Pointer tag for 0x123 was truncated.");put("stages",buildJsonArray{add(buildJsonObject{put("name","javac");put("exit",134)})})}
    @Test fun api30BundledRuntimeDoesNotRequireCompanionAndLegacyConsentIsNotInherited()=runBlocking {
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        val client=setup();val app=ApplicationProvider.getApplicationContext<Application>();app.getSharedPreferences("apk-toolchain",0).edit().putBoolean("enabled",true).commit()
        assertFalse(client.enabled);assertNull(client.developmentRejection())
        val status=Json.parseToJsonElement(client.status()).jsonObject
        assertEquals("embedded",status["deployment"]!!.jsonPrimitive.content);assertFalse(status["companion_required"]!!.jsonPrimitive.boolean)
        assertFalse(status["runtime_verified"]!!.jsonPrimitive.boolean)
        val disabled=client.request(buildJsonObject{put("op","status")})
        assertEquals("APK_TOOLCHAIN_DISABLED",disabled.s("code"))
        assertEquals(JsonPrimitive(false),disabled["runtime_verified"])
        assertTrue(disabled.s("action").isNotBlank())
    }
    @Test fun knownFailureSurvivesRecreationAndHostUpdateInvalidatesIt() {
        val client=setup();client.recordRuntimeResult(failure(),false)
        val app=ApplicationProvider.getApplicationContext<Application>();val recreated=ApkToolchainClient(app,CapabilityBroker(app))
        assertNotNull(recreated.developmentRejection()?.terminalMessage);updateHost()
        assertNull(recreated.runtimeFailure());assertFalse(recreated.runtimeVerified())
    }
    @Test fun successfulExplicitProbeClearsFailureButInitializationAndCompileDoNot() {
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        val client=setup();client.recordRuntimeResult(failure(),false)
        client.recordRuntimeResult(buildJsonObject{put("state","BUNDLED")},true);assertNotNull(client.runtimeFailure())
        client.recordRuntimeResult(buildJsonObject{put("ok",true)},false);assertNotNull(client.runtimeFailure());assertFalse(client.runtimeVerified())
        client.recordRuntimeResult(buildJsonObject{put("ok",true);put("runtime_verified",true)},true)
        assertNull(client.runtimeFailure());assertTrue(client.runtimeVerified());updateHost();assertFalse(client.runtimeVerified())
    }
    @Test fun readyProbeHasConsistentCompatibilityAndPrepareStatus() {
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        val client=setup()
        val app=ApplicationProvider.getApplicationContext<Application>()
        val broker=CapabilityBroker(app)
        val installer=DevelopmentInstaller(app,broker,client,TermuxBridge(app,DevelopmentAccess(app),broker))
        client.enabled=true
        fun assertState(state:String, compatibility:String, verified:Boolean) {
            val status=client.statusJson()
            val prepare=Json.parseToJsonElement(installer.status(false)).jsonObject
            assertEquals(state,status.s("state"))
            assertEquals(JsonPrimitive(verified),status["runtime_verified"])
            val nested=status.getValue("compatibility").jsonObject
            assertEquals(compatibility,nested.s("state"))
            assertEquals(status["runtime_verified"],nested["runtime_verified"])
            assertEquals("BUNDLED",prepare.s("state"))
            assertEquals(status["state"],prepare["runtime_state"])
            assertEquals(status["runtime_verified"],prepare["runtime_verified"])
            assertEquals(status["next_step"],prepare["next_step"])
            assertTrue(prepare.s("next_step").isNotBlank())
        }
        assertState("BUNDLED_NOT_RUNTIME_VERIFIED","HOST_COMPATIBLE_NOT_RUNTIME_VERIFIED",false)
        client.recordRuntimeResult(buildJsonObject{put("ok",true);put("runtime_verified",true)},true)
        assertState("READY","HOST_COMPATIBLE_RUNTIME_VERIFIED",true)
        assertFalse(client.statusJson().s("next_step").contains("手动"))
        client.enabled=false
        assertState("DISABLED","HOST_COMPATIBLE_RUNTIME_VERIFIED",true)
        client.enabled=true
        client.recordRuntimeResult(failure(),false)
        assertState(ApkRuntimeCompatibility.ERROR,ApkRuntimeCompatibility.ERROR,false)
        updateHost()
        assertState("BUNDLED_NOT_RUNTIME_VERIFIED","HOST_COMPATIBLE_NOT_RUNTIME_VERIFIED",false)
    }
    @Test fun incompletePackageReturnsStructuredFailureAndPersistsIt() = runBlocking {
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        setup()
        val app=ApplicationProvider.getApplicationContext<Application>()
        val context=object : android.content.ContextWrapper(app) {
            override fun getAssets() = android.content.res.Resources.getSystem().assets
        }
        val client=ApkToolchainClient(context,CapabilityBroker(app)).apply { enabled=true }
        val result=client.initialize()
        assertEquals("APK_TOOLCHAIN_ASSETS_MISSING",result.s("code"))
        assertEquals("prepare",result.s("stage"))
        assertEquals(JsonPrimitive(false),result["ok"])
        assertEquals(JsonPrimitive(false),result["runtime_verified"])
        assertTrue(result.s("message").isNotBlank())
        assertTrue(result.s("action").isNotBlank())
        assertEquals(result,ApkToolchainClient(context,CapabilityBroker(app)).runtimeFailure())
        assertEquals("APK_TOOLCHAIN_ASSETS_MISSING",client.statusJson().s("state"))
    }
    @Test fun artifactLookupRejectsExternalProvidersAndPathTraversal() {
        val client=setup()
        for(uri in listOf("content://com.jimes.aiharness.toolchain.artifacts/a/app-signed.apk","embedded://other/123/app-signed.apk","embedded://${client.packageName}/../../settings","file:///data/local/tmp/app.apk"))
            assertFailsWith<IllegalArgumentException>{client.artifactFile(uri)}
    }
}
