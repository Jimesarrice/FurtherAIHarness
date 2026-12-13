package dev.aiharness.device

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import dev.aiharness.agent.SafeFileSystem
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IndexAndToolchainDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun searchAndBreakdownOnAndroidSQLite() {
        val fixture = Files.createTempDirectory(context.cacheDir.toPath(), "index-probe-").toFile()
        val indexContext = object : ContextWrapper(context) {
            override fun getDatabasePath(name: String): File = File(fixture, name)
        }
        try {
            val root = File(fixture, "docs").apply { check(mkdir()) }
            File(root, "note.txt").writeText("原".repeat(350) + " jdtest JDTEST 中文全文检索")
            File(root, "JDTEST-filename.txt").writeText("fixture without the search term in its body")
            File(root, "blank.txt").writeText("  ")
            File(root, "unsupported.png").writeText("fixture")
            File(root, ".hidden.txt").writeText("hidden")
            val fs = SafeFileSystem(root)
            LocalFileIndex(indexContext).use { index ->
                val scan = index.build(fs, root, LocalDocumentParser(context))
                val match = index.search(fs, "test 全文检索")
                assertTrue("$scan\n$match", match.contains("note.txt") && match.contains("jdtest"))
                val folded = index.search(fs, "TEST")
                assertTrue(folded.contains("note.txt") && folded.contains("JDTEST-filename.txt"))
                val status = index.status()
                assertTrue(status.contains("indexed_files=2"))
                assertTrue(status.contains("skipped_reasons=no_text:1,unsupported_format:1"))
                assertTrue(status.contains("excluded_reasons=hidden:1"))
                println("Android SQLite: test matched jdtest, Chinese terms combined, skip/exclude reasons visible.")
            }
        } finally {
            fixture.deleteRecursively()
        }
    }

    @Test(timeout = 180_000) fun realSelfCheckUpdatesAllStatusSurfaces() = runBlocking {
        val app = EntryPointAccessors.fromApplication(context.applicationContext, MediaAcceptanceEntryPoint::class.java)
        val host = app.mediaHostTools()
        val client = host.apkDevelopment.client
        assumeTrue("Requires the user's existing explicit toolchain consent on a supported device", client.enabled && client.compatibility().compatible)
        val probe = client.request(buildJsonObject { put("op", "status") })
        assertEquals(probe.toString(), JsonPrimitive(true), probe["ok"])
        assertEquals(JsonPrimitive(true), probe["runtime_verified"])
        val statusResult = host.apkDevelopment.definitions().single { it.name == "apk_toolchain_status" }.executor.execute("{}")
        assertFalse(statusResult.isError)
        val status = Json.parseToJsonElement(statusResult.content).jsonObject
        val prepared = Json.parseToJsonElement(host.developmentInstaller.prepare(false, "status").content).jsonObject
        val compatible = status.getValue("compatibility").jsonObject
        assertEquals("READY", status.s("state"))
        assertEquals("HOST_COMPATIBLE_RUNTIME_VERIFIED", compatible.s("state"))
        assertEquals(JsonPrimitive(true), compatible["runtime_verified"])
        assertEquals(status["runtime_verified"], compatible["runtime_verified"])
        assertEquals("BUNDLED", prepared.s("state"))
        assertEquals(status["state"], prepared["runtime_state"])
        assertEquals(status["next_step"], prepared["next_step"])
        assertFalse(prepared.s("next_step").contains("手动"))
        println("Actual embedded self-check: READY, ${compatible.s("state")}, runtime_verified=true; ${prepared.s("next_step")}")
    }
}
