package dev.aiharness.device

import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolInvoker
import dev.aiharness.agent.media.MediaProtocol
import dev.aiharness.core.data.security.SecretVault
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the Android HTTP parser, app task store and image decoder without provider charges. */
@RunWith(AndroidJUnit4::class)
class MediaClientRegressionDeviceTest {
    @Test fun imageResponseSurvivesReorderedPreviewAndTaskReload() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val scratch = Files.createTempDirectory(target.cacheDir.toPath(), "media-regression-").toFile()
        val preferences = "media-regression-${scratch.name}"
        val sandbox = object : ContextWrapper(target) {
            override fun getFilesDir() = scratch
            override fun getCacheDir() = scratch
            override fun getSharedPreferences(name: String, mode: Int) = target.getSharedPreferences(preferences, mode)
        }
        val vault = FixtureVault()
        val store = MediaServiceStore(sandbox, vault)
        val transport = ReplayTransport()
        val tools = MediaGenerationTools(sandbox, store, transport, CapabilityBroker(sandbox))
        val context = ToolExecutionContext("offline-preview", "turn-1", "在本机验证图片预览")
        val toolInvoker = ToolInvoker { _, _ -> error("unexpected nested tool") }
        suspend fun invoke(name: String, arguments: String) = tools.definitions.single { it.name == name }
            .executor.executeWithContext(arguments, toolInvoker, context)
        try {
            val templates = JsonObject(MediaProtocol.presets().mapValues { it.value.json() })
            store.save(true, "Fixture", "https://tokenmetro.com/v1", "fixture-only", templates.toString())
            val expected = "https://tokenmetro.com/v1/images/generations"
            val stock = invoke("media_request_preview", """{"mode":"t2i","model":"gpt-image-2.6-sunburst","prompt":"fixture"}""")
            check(Json.parseToJsonElement(stock.content).jsonObject.s("url") == expected)
            val preview = """{"mode":"t2i","model":"gpt-image-2.6-sunburst","prompt":"fixture","request_template":{"submit_path":"/v1/images/generations","body":{"model":"${'$'}model","prompt":"${'$'}prompt","n":1,"size":"1024x1024"},"result_paths":["data.0.url","data.url"]}}"""
            val submit = """{"request_template":{"result_paths":["data.0.url","data.url"],"body":{"size":"1024x1024","n":1,"prompt":"${'$'}prompt","model":"${'$'}model"},"submit_path":"/v1/images/generations"},"prompt":"fixture","model":"gpt-image-2.6-sunburst","mode":"t2i"}"""
            invoke("media_request_preview", preview)
            val result = invoke("media_generate", submit)
            check(!result.isError) { result.content }
            val summary = Json.parseToJsonElement(result.content).jsonObject
            check(summary.s("status") == "SUCCEEDED" && summary.i("preview_count") == 1)
            val image = result.media.single()
            val decoded = checkNotNull(BitmapFactory.decodeFile(image.path))
            try {
                check(decoded.width == 2 && decoded.height == 1 && image.mimeType == "image/png")
            } finally { decoded.recycle() }
            val restored = MediaGenerationTools(sandbox, MediaServiceStore(sandbox, vault), transport, CapabilityBroker(sandbox))
            check(restored.download(summary.s("id")).s("path") == image.path)
            check(transport.requests == 1 && transport.output.size() > 0)
            check(!File(image.path).name.endsWith(".part"))
        } finally {
            target.deleteSharedPreferences(preferences)
            scratch.deleteRecursively()
        }
    }

    private class FixtureVault : SecretVault {
        private val values = mutableMapOf<String, String>()
        override suspend fun get(keyRef: String) = values[keyRef]
        override suspend fun put(keyRef: String, secret: String) { values[keyRef] = secret }
        override suspend fun contains(keyRef: String) = keyRef in values
        override suspend fun delete(keyRef: String) { values.remove(keyRef) }
    }

    private class ReplayTransport : MediaHttpClient() {
        var requests = 0
        val output = ByteArrayOutputStream()
        override fun connection(url: URL): HttpURLConnection {
            check(url.toString() == "https://tokenmetro.com/v1/images/generations")
            requests++
            return object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = output
                override fun getResponseCode() = 200
                override fun getInputStream() = ByteArrayInputStream(
                    """{"data":[{"b64_json":"$TEST_PNG"}]}""".toByteArray(),
                )
            }
        }
    }

    private companion object {
        const val TEST_PNG = "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGM4G6CgcHomAAl0AsIFKeo+AAAAAElFTkSuQmCC"
    }
}
