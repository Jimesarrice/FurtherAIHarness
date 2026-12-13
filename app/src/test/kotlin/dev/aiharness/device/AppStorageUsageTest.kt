package dev.aiharness.device

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class) @Config(sdk=[34])
class AppStorageUsageTest {
    @get:Rule val temp=TemporaryFolder()
    @Test fun ownModelMetadataExplainsBytesWithoutReadingBodyOrGrantingParentAccess(){
        val context=ApplicationProvider.getApplicationContext<Context>()
        val model=File(context.filesDir,"models/usage-fixture.gguf").apply{parentFile!!.mkdirs();writeText("PRIVATE_MODEL_BODY")}
        val prefs=File(context.filesDir.parentFile,"shared_prefs/secret-usage-fixture.xml").apply{parentFile!!.mkdirs();writeText("SECRET_API_KEY_BODY")}
        try{
            val usage=AppStorageUsage(context);val summary=Json.parseToJsonElement(usage.report()).jsonObject
            assertTrue(summary["categories"]!!.jsonArray.any{it.jsonObject["category"]!!.jsonPrimitive.content=="models" && it.jsonObject["logical_bytes"]!!.jsonPrimitive.long>=model.length()})
            val detail=usage.report("models");assertTrue(detail.contains("usage-fixture.gguf"));assertFalse(detail.contains("PRIVATE_MODEL_BODY"))
            val preferences=usage.report("preferences");assertFalse(preferences.contains("secret-usage-fixture"));assertFalse(preferences.contains("SECRET_API_KEY_BODY"))
            assertFails{usage.report("../shared_prefs")}
            val fs=dev.aiharness.agent.SafeFileSystem(File(context.filesDir,"agent-files").apply{mkdirs()});assertFails{fs.resolve(context.filesDir.path)}
        }finally{model.delete();prefs.delete()}
    }
    @Test fun summaryCountsExternalImageStagingAndWorkspaceBackupsExactlyOnce() {
        val root = temp.newFolder("app-usage-fixture")
        fun fixture(relative: String, bytes: Int) = File(root, relative).apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(bytes))
        }
        fixture("private/files/models/model.gguf", 3)
        fixture("private/files/agent-files/file.txt", 5)
        fixture("private/files/agent-files/.tool-state/trash/fixture.txt", 7)
        fixture("external/files/qwen_image21/weights", 11)
        fixture("external/files/.qwen_image21.download/weights.part", 13)
        fixture("external/files/other.dat", 17)
        fixture("external/cache/audio.dat", 19)
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getFilesDir() = File(root, "private/files")
            override fun getCacheDir() = File(root, "private/cache")
            override fun getCodeCacheDir() = File(root, "private/code_cache")
            override fun getNoBackupFilesDir() = File(root, "private/no_backup")
            override fun getExternalFilesDir(type: String?) = File(root, "external/files")
            override fun getExternalCacheDir() = File(root, "external/cache")
        }
        val summary = AppStorageUsage(context).summary().associate { it.id to it.size.bytes }
        assertEquals(3L, summary["models"])
        assertEquals(12L, summary["workspace"])
        assertEquals(24L, summary["image_models"])
        assertEquals(17L, summary["other_external"])
        assertEquals(19L, summary["external_cache"])
        assertEquals(75L, summary.values.sum())
    }

    @Test fun cleanupRecognizesOnlyExactLegacyFixtureAndPreservesEditedOrUnknownFiles(){
        val workspace=temp.newFolder("fixtures")
        fun fixture():File=File(workspace,"v04-${UUID.randomUUID()}").apply{mkdirs();File(this,"delete-中文.txt").writeText("v04indexfixture 原文恢复验收");File(this,"银行-测试.txt").writeText("银行 密码 仅本地");File(this,"folder").mkdir();File(this,"folder/nested.txt").writeText("v04indexfixture 原文恢复验收")}
        val exact=fixture();val edited=fixture().apply{File(this,"银行-测试.txt").writeText("用户修改的内容")};val extra=fixture().apply{File(this,"personal.txt").writeText("preserve")}
        val result=Json.parseToJsonElement(LegacyFixtureCleanup.clean(workspace)).jsonObject
        assertEquals(1,result["removed_fixture_directories"]!!.jsonPrimitive.int);assertEquals(2,result["preserved_modified_or_unknown"]!!.jsonPrimitive.int)
        assertFalse(exact.exists());assertTrue(edited.exists());assertEquals("preserve",File(extra,"personal.txt").readText())
        assertEquals(0,Json.parseToJsonElement(LegacyFixtureCleanup.clean(workspace)).jsonObject["removed_fixture_directories"]!!.jsonPrimitive.int)
    }
}
