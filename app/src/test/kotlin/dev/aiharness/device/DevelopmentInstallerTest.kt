package dev.aiharness.device

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class DevelopmentInstallerTest{
    private fun setup():Pair<DevelopmentInstaller,DevelopmentAccess>{val app=ApplicationProvider.getApplicationContext<Application>();org.robolectric.shadows.ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"));app.getSharedPreferences("apk-toolchain-integrated",0).edit().clear().commit();val access=DevelopmentAccess(app);access.revokeTermux();val broker=CapabilityBroker(app);return DevelopmentInstaller(app,broker,ApkToolchainClient(app,broker),TermuxBridge(app,access,broker)) to access}
    @Test fun readOnlyStatusAndGuideDoNotAuthorizeOrLaunch()=runBlocking{
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        val(installer,access)=setup();assertFalse(installer.client.enabled)
        assertTrue(installer.client.status().contains("\"companion_required\":false"))
        assertTrue(installer.prepare(false,"status").content.contains("BUNDLED"));assertTrue(installer.prepare(true,"status").content.contains("NOT_INSTALLED"))
        val guide=installer.definitions().first{it.name=="apk_development_guide"}.executor.execute("{}").content
        assertTrue(guide.contains("apk_toolchain_prepare"));assertTrue(guide.contains("termux_prepare"));assertTrue(guide.contains("完整内置"));assertTrue(guide.contains(DevelopmentDownloads.TERMUX_MIRROR_URL));assertTrue(installer.status(true).contains(DevelopmentDownloads.TERMUX_MIRROR_URL));assertFalse(installer.client.enabled);assertFalse(access.termuxAuthorized);Unit
    }
    @Test fun installationAndInitializationRequireL3ButDownloadOnlyL2(){
        val(installer,_)=setup();val definitions=installer.definitions();assertTrue(definitions.none{it.name.contains("enable") || it.name.contains("authorize")})
        definitions.filter{it.name=="termux_prepare"}.forEach{tool->
            assertEquals(3,tool.approvalLevel!!.invoke("{}"));assertEquals(3,tool.approvalLevel!!.invoke("{\"action\":\"open\"}"));assertEquals(2,tool.approvalLevel!!.invoke("{\"action\":\"download\"}"));assertEquals(0,tool.approvalLevel!!.invoke("{\"action\":\"status\"}"))
        }
        val bundled=definitions.first{it.name=="apk_toolchain_prepare"}
        assertEquals(0,bundled.approvalLevel!!.invoke("{}"));assertEquals(3,bundled.approvalLevel!!.invoke("{\"action\":\"open\"}"))
        assertTrue(definitions.first{it.name=="apk_development_guide"}.isReadOnly)
    }
    @Test fun bundledSkillDocumentMatchesThePromptSkill() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val text = app.assets.open("skills/apk-development/SKILL.md").bufferedReader().use { it.readText() }
        val instructions = dev.aiharness.agent.ApkDevelopmentSkill.skill.instructions
        // Git may check out the Markdown asset with CRLF; Kotlin string literals use LF.
        assertTrue(text.contains(instructions) || text.contains(instructions.replace("\n", "\r\n")))
    }
    @Test fun unknownActionIsRejectedWithoutGrantingExecution() = runBlocking {
        val (installer, access) = setup()
        val result = installer.prepare(false, "enable")
        assertTrue(result.isError)
        assertEquals("DEVELOPMENT_PREPARE_ACTION_INVALID", Json.parseToJsonElement(result.content).jsonObject["code"]?.jsonPrimitive?.content)
        assertFalse(installer.client.enabled)
        assertFalse(access.termuxAuthorized)
    }
}
