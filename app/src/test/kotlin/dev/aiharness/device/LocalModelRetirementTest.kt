package dev.aiharness.device

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.engine.ChatMessage
import dev.aiharness.core.engine.CompletionEngine
import dev.aiharness.core.engine.GenerateRequest
import dev.aiharness.core.engine.LocalInferenceGuard
import dev.aiharness.core.engine.Role
import dev.aiharness.core.engine.StreamChunk
import dev.aiharness.core.engine.isTextOnly
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalModelRetirementTest {
    @get:Rule val temp = TemporaryFolder()

    private val legacyName = "Qwen3.5-35B-A3B-UD-IQ4_NL.gguf"
    private val supportedName = "Qwen3.5-9B-Q4_K_M.gguf"

    @Test fun chatExcludesRetiredWeightsButKeepsThemInModelManagement() = runBlocking {
        val context = fixtureContext()
        val store = LocalModelStore(context)
        val source = AppLocalChatModelSource(context, store, MobiInferRuntime(context))
        val reason = assertNotNull(source.unavailableSelection(legacyName))
        assertTrue(reason.contains("已退役"))
        assertEquals(reason, assertFailsWith<IllegalStateException> { source.createEngine(legacyName) }.message)

        writeGguf(File(store.modelsDir, legacyName), "qwen35moe")
        writeGguf(File(store.modelsDir, supportedName), "qwen35")
        store.refresh()
        assertEquals(setOf(legacyName, supportedName), store.listForManagement().map { it.name }.toSet())
        assertEquals(listOf(supportedName), source.observeModels().first().map { it.fileName })
        assertEquals(reason, source.unavailableSelection(legacyName))
        assertEquals(reason, assertFailsWith<IllegalStateException> { source.createEngine(legacyName) }.message)
        assertEquals(Qwen4MobiModel.IMPORT_REQUIRED, source.unavailableSelection(Qwen4MobiModel.NAME))
        assertNull(source.unavailableSelection(supportedName))
    }

    @Test fun visionProjectorsNeverAppearAsPrimaryModelsEvenWhenRenamed() {
        val store = LocalModelStore(fixtureContext())
        writeGguf(File(store.modelsDir, "renamed.gguf"), "clip")
        writeGguf(File(store.modelsDir, "mmproj-mislabeled.gguf"), "qwen35")
        writeGguf(File(store.modelsDir, supportedName), "qwen35")
        store.refresh()

        assertEquals(listOf(supportedName), store.listForManagement().map { it.name })
        assertEquals(listOf(supportedName), store.models.value.map { it.name })
        assertNull(store.byName("renamed.gguf"))
        assertNull(store.visionProjectorFor(supportedName))
    }

    @Test fun gemmaCapabilityComesFromGgufMetadataBeforeLoad() = runBlocking {
        val context = fixtureContext()
        val store = LocalModelStore(context)
        val source = AppLocalChatModelSource(context, store, MobiInferRuntime(context))
        writeGguf(File(store.modelsDir, "renamed-model.gguf"), "gemma3n")
        writeGguf(File(store.modelsDir, supportedName), "qwen35")
        store.refresh()

        assertEquals(16_384, source.boundedTextContext("renamed-model.gguf"))
        assertNull(source.boundedTextContext(supportedName))
        for ((name, textOnly) in listOf("renamed-model.gguf" to true, supportedName to false)) {
            val engine = source.createEngine(name)
            try {
                assertEquals(textOnly, engine.isTextOnly)
            } finally {
                source.releaseEngine(engine)
            }
        }
        source.unloadForMeeting()
    }

    @Test fun gemmaEngineSharesLeasesAtTheSameEffectiveContext() = runBlocking {
        val context = fixtureContext()
        val store = LocalModelStore(context)
        val source = AppLocalChatModelSource(context, store, MobiInferRuntime(context))
        val fileName = "renamed-model.gguf"
        writeGguf(File(store.modelsDir, fileName), "gemma3n")
        store.refresh()

        val chat = source.createEngine(fileName, contextLimit = 16_384)
        try {
            val sameContext = source.createEngine(fileName, contextLimit = 65_536)
            try {
                assertSame(chat, sameContext)
            } finally {
                source.releaseEngine(sameContext)
            }
            val smallerChat = source.createEngine(fileName, contextLimit = 8_192)
            try {
                assertNotSame(chat, smallerChat)
            } finally {
                source.releaseEngine(smallerChat)
            }
        } finally {
            source.releaseEngine(chat)
            source.unloadForMeeting()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun chatRetainsStateAcrossIdleAndTitlesUntilAnotherModelRuns() = runTest {
        val context = fixtureContext()
        val store = LocalModelStore(context)
        val small = "model-2B.gguf"
        writeGguf(File(store.modelsDir, small), "qwen35")
        writeGguf(File(store.modelsDir, supportedName), "qwen35")
        store.refresh()
        val events = mutableListOf<String>()
        var loadedModel: String? = null
        val source = AppLocalChatModelSource(context, store, MobiInferRuntime(context)) { config ->
            val fileName = File(config.modelPath).name
            var loaded = false
            var turns = 0
            val engine = object : CompletionEngine {
                override val id = fileName
                override fun stream(request: GenerateRequest) = flow {
                    if (!loaded) {
                        assertNull(loadedModel)
                        loaded = true
                        loadedModel = fileName
                        events += "load $fileName"
                    }
                    emit(StreamChunk.TextDelta(0, (++turns).toString()))
                }
                override suspend fun stop() = Unit
            }
            AppLocalChatModelSource.DenseBackend(engine, isLoaded = { loaded }, unload = {
                assertEquals(fileName, loadedModel)
                events += "unload $fileName"
                loadedModel = null
                loaded = false
                turns = 0
            })
        }
        suspend fun CompletionEngine.turn(fileName: String): String {
            val request = GenerateRequest(fileName, listOf(ChatMessage(Role.USER, "Fixture")))
            return (stream(request).first() as StreamChunk.TextDelta).text
        }
        suspend fun chatTurn(fileName: String): String {
            val engine = source.createEngine(fileName)
            try { return engine.turn(fileName) } finally { source.releaseEngine(engine) }
        }

        try {
            val title = assertNotNull(source.createTitleEngine(small, 8192))
            try { assertEquals("1", title.turn(small)) } finally { source.releaseEngine(title) }
            assertNull(loadedModel)

            assertEquals("1", chatTurn(supportedName))
            advanceTimeBy(6 * 60_000L)
            assertNull(source.createTitleEngine(small, 8192))
            val unused = source.createEngine(small)
            source.releaseEngine(unused)
            assertEquals("2", chatTurn(supportedName))
            assertEquals("1", chatTurn(small))
            val borrowed = assertNotNull(source.createTitleEngine(small, 2048))
            try {
                assertNull(source.createTitleEngine(small, 2048))
                assertEquals("2", borrowed.turn(small))
            } finally {
                source.releaseEngine(borrowed)
            }
            assertEquals("3", chatTurn(small))
            assertEquals("1", chatTurn(supportedName))
            assertEquals(listOf(
                "load $small", "unload $small",
                "load $supportedName", "unload $supportedName",
                "load $small", "unload $small", "load $supportedName",
            ), events)
            LocalInferenceGuard.maintainModels { source.unloadForMeeting() }
            assertEquals("unload $supportedName", events.last())
            assertNull(loadedModel)
        } finally {
            source.unloadForMeeting()
        }
    }

    @Test fun diagnosticsRejectRetiredWeightsBeforeJniAndExplainMissingWeights() = runBlocking {
        val context = fixtureContext()
        val store = LocalModelStore(context)
        val source = AppLocalChatModelSource(context, store, MobiInferRuntime(context))
        val manager = LocalInferenceManager(context, source)
        val probe = LocalContextProbe(context, store, source)
        val reason = assertNotNull(source.unavailableSelection(legacyName))
        val blocked = ContextProbeResult(legacyName, null, emptyList(), reason)
        assertEquals(blocked, probe.probe(legacyName))

        writeGguf(File(store.modelsDir, legacyName), "qwen35moe")
        val model = assertNotNull(store.byName(legacyName))
        assertEquals(reason, assertFailsWith<IllegalArgumentException> { manager.previewRoute(model) }.message)
        assertEquals(reason, assertFailsWith<IllegalArgumentException> {
            manager.runSelfTest(model) { error("retired model emitted text") }
        }.message)
        assertEquals(blocked, probe.probe(legacyName) { error("retired model started a context probe") })
    }

    @Test fun qwen4RejectsHeavyToolSchemasBeforeStartingAWorker() = runBlocking {
        val engine = MobiInferRuntime(fixtureContext()).engine(Qwen4MobiModel.STANDARD_CONTEXT) {
            error("A rejected request must not start a worker")
        }
        assertTrue(engine.usesCompactSystemPrompt)
        val names = (engine as dev.aiharness.core.engine.ToolLimitedEngine).supportedToolNames
        assertTrue(names.containsAll(setOf("doc_edit", "doc_export", "office_replace", "web_search", "read_url", "calculate")))
        for (name in listOf("apk_toolchain_prepare", "video_render", "termux_prepare", "script_register", "media_generate")) {
            assertTrue(name !in names)
            val request = dev.aiharness.core.engine.GenerateRequest("qwen4", listOf(
                dev.aiharness.core.engine.ChatMessage(dev.aiharness.core.engine.Role.USER, "Fixture"),
            ), tools = listOf(dev.aiharness.core.engine.ToolSchema(name, "Fixture", "{}")))
            val failure = engine.stream(request).first() as dev.aiharness.core.engine.StreamChunk.Error
            assertEquals(dev.aiharness.core.engine.LlmErrorCode.INVALID_REQUEST, failure.failure.code)
        }
    }

    private fun fixtureContext(): Context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun getFilesDir() = temp.root
        override fun getNoBackupFilesDir() = File(temp.root, "no-backup")
        override fun getApplicationInfo() = android.content.pm.ApplicationInfo(super.getApplicationInfo()).apply {
            nativeLibraryDir = temp.root.absolutePath
        }
    }

    private fun writeGguf(file: File, architecture: String) {
        // One metadata field and one synthetic tensor satisfy the store's architecture check.
        val buffer = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        fun text(value: String) {
            val bytes = value.toByteArray()
            buffer.putLong(bytes.size.toLong()).put(bytes)
        }
        buffer.put("GGUF".toByteArray()).putInt(3).putLong(1L).putLong(1L)
        text("general.architecture")
        buffer.putInt(8)
        text(architecture)
        text("fixture.weight")
        buffer.putInt(1).putLong(1L).putInt(0).putLong(0L)
        while (buffer.position() % 32 != 0) buffer.put(0.toByte())
        buffer.putFloat(0f)
        file.writeBytes(buffer.array().copyOf(buffer.position()))
    }
}
