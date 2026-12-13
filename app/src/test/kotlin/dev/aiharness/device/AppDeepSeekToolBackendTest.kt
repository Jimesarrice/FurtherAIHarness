package dev.aiharness.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.engine.LocalContentSource
import dev.aiharness.core.engine.OutboundPrivacy
import dev.aiharness.core.engine.OutboundPrivacyDenied
import dev.aiharness.core.engine.fingerprint
import dev.aiharness.engine.cloud.DeepSeekApi
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppDeepSeekToolBackendTest {
    @Test fun firstPrivacyDenialPreservesAllQuotaAndSkipsTransport() = runBlocking {
        withBackend({ error("Unexpected transport") }) { backend, context, quota ->
            workspaceFile(context)
            val previousQuota = quota.status()
            var checks = 0
            withContext(OutboundPrivacy(emptySet(), "fixture denied") { _, _, sources ->
                assertEquals(setOf(LocalContentSource.DOCUMENT, LocalContentSource.FILE_PATH), sources)
                checks++
                false
            }) {
                assertEquals("fixture denied", assertFailsWith<OutboundPrivacyDenied> {
                    backend.ocr("fixture.pdf", false)
                }.guidance)
                assertEquals("fixture denied", assertFailsWith<OutboundPrivacyDenied> {
                    backend.analyzeFile("fixture.pdf", "question", false)
                }.guidance)
            }
            assertEquals(2, checks)
            assertEquals(previousQuota, quota.status())
        }
    }

    @Test fun relativeOcrPathChecksAndUploadsTheWorkspaceFile() = runBlocking {
        withBackend({ request ->
            assertEquals("/v1/tools/ocr", request.url.encodedPath)
            assertTrue("workspace fixture" in request.bodyText())
            """{"pages":[{"text":"recognized fixture"}]}"""
        }) { backend, context, quota ->
            val file = workspaceFile(context).canonicalFile
            val consent = OutboundPrivacy(emptySet(), "fixture denied") { _, request, _ ->
                assertEquals(fingerprint(file.path, DeepSeekFilePolicy.PURPOSE_TEXT), request)
                assertEquals(3, quota.remainingCalls)
                true
            }
            val result = withContext(consent) { backend.ocr("./fixture.pdf", false) }
            assertTrue("recognized fixture" in result)
            assertEquals(2, quota.remainingCalls)
        }
    }

    @Test fun docParseUsesOnlyInternalExtractionAndReportsUploadBeforeLaterDenial() = runBlocking {
        for (deleted in listOf(true, false)) {
            val requests = mutableListOf<String>()
            withBackend({ request ->
                val path = "${request.method} ${request.url.encodedPath}"
                requests += path
                when (path) {
                    "POST /files" -> {
                        val body = request.bodyText()
                        assertTrue("selected fixture text" in body)
                        assertFalse("workspace fixture" in body)
                        """{"id":"file-fixture","filename":"fixture.txt"}"""
                    }
                    "DELETE /files/file-fixture" -> """{"deleted":$deleted}"""
                    else -> error("Unexpected request $path")
                }
            }) { backend, context, quota ->
                val source = workspaceFile(context)
                val runner = DocumentParseRunner(
                    local = { _, _, _ -> "selected fixture text" },
                    sensitive = { false },
                    preflight = quota::checkAvailable,
                    analyze = { file, question ->
                        assertEquals(context.cacheDir.canonicalFile, file.canonicalFile.parentFile)
                        assertFailsWith<IllegalArgumentException> { backend.analyzeFile(file.path, question, false) }
                        backend.analyzeResolvedFile(file, question)
                    },
                    cache = context.cacheDir,
                )
                val previousFiles = context.cacheDir.list().orEmpty().toSet()
                var checks = 0
                val denial = withContext(OutboundPrivacy(emptySet(), "generic fixture denial") { _, _, _ ->
                    ++checks == 1
                }) {
                    assertFailsWith<OutboundPrivacyDenied> {
                        runner.run(source, "cloud", "cloud_allowed", false, "2", "question")
                    }
                }
                assertEquals(2, checks)
                assertEquals(listOf("POST /files", "DELETE /files/file-fixture"), requests)
                assertEquals(2, quota.remainingCalls)
                assertEquals(previousFiles, context.cacheDir.list().orEmpty().toSet())
                assertTrue("文件已上传至 DeepSeek（file-fixture）" in denial.guidance)
                assertTrue("而未发送" in denial.guidance)
                val cleanup = if (deleted) {
                    "临时云文件已删除。"
                } else {
                    "未确认临时云文件已删除。请用 deepseek_file_delete 删除 file-fixture。"
                }
                assertTrue(denial.guidance.endsWith(cleanup))
            }
        }
    }

    private suspend fun withBackend(
        respond: (Request) -> String,
        block: suspend (AppDeepSeekToolBackend, Context, CloudParseQuota) -> Unit,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java).build()
        try {
            val providers = ProviderRepository(database.providerDao(), database.modelDao(), FixtureVault())
            providers.save("Fixture", "openai", "https://api.deepseek.com", "fixture-key")
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(respond(request).toResponseBody()).build()
            }.build()
            val quota = CloudParseQuota.isolatedForAcceptance(context, "acceptance-quota-${UUID.randomUUID()}")
            quota.configureAll(1024, 4096, 3, 30, 10)
            quota.enabled = true
            val backend = AppDeepSeekToolBackend(providers, DeepSeekApi(client), quota, context, CapabilityBroker(context))
            block(backend, context, quota)
        } finally {
            database.close()
        }
    }

    private fun workspaceFile(context: Context): File =
        File(context.filesDir, "agent-files/fixture.pdf").apply { writeText("workspace fixture") }

    private fun Request.bodyText(): String = Buffer().also { checkNotNull(body).writeTo(it) }.readUtf8()

    private class FixtureVault : SecretVault {
        private val values = mutableMapOf<String, String>()
        override suspend fun put(keyRef: String, secret: String) { values[keyRef] = secret }
        override suspend fun get(keyRef: String): String? = values[keyRef]
        override suspend fun delete(keyRef: String) { values.remove(keyRef) }
        override suspend fun contains(keyRef: String): Boolean = keyRef in values
    }
}
