package dev.aiharness.device

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import dev.aiharness.toolchain.embedded.ProjectSigningStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
@Config(sdk=[30],shadows=[ProjectStorageEnvironment::class])
class EmbeddedSigningMigrationTest {
    private fun app()=ApplicationProvider.getApplicationContext<Application>()
    private fun archive(vararg entries:Pair<String,ByteArray>):ByteArray {val output=ByteArrayOutputStream();ZipOutputStream(output).use{zip->entries.forEach{(name,bytes)->zip.putNextEntry(ZipEntry(name));zip.write(bytes);zip.closeEntry()}};return output.toByteArray()}
    @Test fun keyPairsImportTogetherAndIdenticalRetryPreservesExistingKey() {
        val store=ProjectSigningStore(app());val project="migration_"+UUID.randomUUID().toString().take(8);val bytes=archive("$project.p12" to byteArrayOf(1,2,3),"$project.password" to "pass".toByteArray())
        var verified=0;assertEquals(1,store.importArchive(ByteArrayInputStream(bytes)){_,_->verified++});assertTrue(store.has(project));assertEquals(1,verified)
        assertEquals(1,store.importArchive(ByteArrayInputStream(bytes)){_,_->});assertTrue(store.has(project))
    }
    @Test fun conflictsAndInvalidArchivesNeverReplaceExistingKeys() {
        val store=ProjectSigningStore(app());val project="conflict_"+UUID.randomUUID().toString().take(8)
        store.importArchive(ByteArrayInputStream(archive("$project.p12" to byteArrayOf(1),"$project.password" to "pass".toByteArray()))){_,_->}
        assertFailsWith<IllegalArgumentException>{store.importArchive(ByteArrayInputStream(archive("$project.p12" to byteArrayOf(2),"$project.password" to "pass".toByteArray()))){_,_->}}
        assertContentEquals(byteArrayOf(1),File(app().filesDir,"embedded-toolchain/signing/$project/key.p12").readBytes())
        for(bytes in listOf(archive("../escape.p12" to byteArrayOf(1)),archive("missing.p12" to byteArrayOf(1)),archive("huge.p12" to ByteArray(262145),"huge.password" to byteArrayOf(2))))
            assertFailsWith<IllegalArgumentException>{store.importArchive(ByteArrayInputStream(bytes)){_,_->}}
    }
    @Test fun keyValidationFailurePublishesNoPair() {
        val project="rejected_"+UUID.randomUUID().toString().take(8);val store=ProjectSigningStore(app())
        assertFailsWith<IllegalStateException>{store.importArchive(ByteArrayInputStream(archive("$project.p12" to byteArrayOf(1),"$project.password" to byteArrayOf(2)))){_,_->error("invalid")}}
        assertFalse(store.has(project))
    }
    @Test fun legacyProjectStopsBeforeCreatingANewKeyOrChangingItsArtifact()=runBlocking {
        assumeTrue("Requires the sideload APK toolchain", BuildConfig.SIDELOAD)
        val app=app();ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"));ProjectStorageEnvironment.permitted=true
        app.getSharedPreferences("apk-toolchain-integrated",0).edit().clear().commit();val broker=CapabilityBroker(app);val client=ApkToolchainClient(app,broker);client.enabled=true
        val tools=ApkDevelopmentTools(app,client,broker);val name="legacy_"+UUID.randomUUID().toString().take(8);val definitions=tools.definitions().associateBy{it.name}
        definitions.getValue("apk_project_create").executor.execute("{\"name\":\"$name\",\"package\":\"dev.example.legacy\"}")
        val artifact=File(tools.projects,"$name/build/app-signed.apk").apply{parentFile!!.mkdirs();writeText("old artifact")}
        val response=definitions.getValue("apk_build").executor.execute("{\"name\":\"$name\"}")
        assertEquals("APK_PROJECT_SIGNING_MIGRATION_REQUIRED",Json.parseToJsonElement(response.content).jsonObject["error_code"]!!.jsonPrimitive.content)
        assertNotNull(response.terminalMessage);assertEquals("old artifact",artifact.readText());assertFalse(client.hasSigningKey(name));Unit
    }
}
