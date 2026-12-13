package dev.aiharness.device

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolInvoker
import dev.aiharness.agent.ToolResult
import dev.aiharness.core.data.security.SecretVault
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PdfSignToolsTest {
    @get:Rule val temp = TemporaryFolder()

    private class MemoryVault : SecretVault {
        val entries = ConcurrentHashMap<String, String>()
        override suspend fun put(keyRef: String, secret: String) { entries[keyRef] = secret }
        override suspend fun get(keyRef: String): String? = entries[keyRef]
        override suspend fun delete(keyRef: String) { entries.remove(keyRef) }
        override suspend fun contains(keyRef: String): Boolean = entries.containsKey(keyRef)
    }

    private class Env(val file: File) {
        val files = FileOperations(SafeFileSystem(file.parentFile!!))
        val vault = MemoryVault()
        val broker = PdfSignBroker(vault)
        val tool = PdfSignTools(
            ApplicationProvider.getApplicationContext<Context>(), SafeFileSystem(file.parentFile!!), files, broker,
        ).definition

        suspend fun sign(page: Int = 1, sessionId: String = SESSION): ToolResult = tool.executor.executeWithContext(
            buildJsonObject { put("path", file.path); put("page", page) }.toString(),
            ToolInvoker { _, _ -> error("pdf_sign should not invoke another tool") },
            ToolExecutionContext(sessionId = sessionId),
        )

        suspend fun withUi(page: Int = 1, answer: (PdfSignBroker.Request) -> Unit): ToolResult = coroutineScope {
            broker.attachUi(SESSION)
            val responder = launch(start = CoroutineStart.UNDISPATCHED) {
                val request = broker.request.filterNotNull().first()
                assertEquals(SESSION, request.sessionId)
                assertEquals(page, request.page)
                answer(request)
            }
            try {
                sign(page)
            } finally {
                responder.cancelAndJoin()
                broker.detachUi(SESSION)
            }
        }
    }

    private fun env(configure: PDDocument.() -> Unit = { addPage(PDPage()) }): Env {
        val file = File(temp.newFolder(), "input.pdf")
        PDDocument().use { doc -> doc.configure(); doc.save(file) }
        return Env(file)
    }

    // A 24×12 RGB PNG with a black diagonal stroke on white; no desktop image APIs are needed.
    private fun signaturePng(): ByteArray = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAABgAAAAMCAIAAAD3UuoiAAAAMUlEQVR4nGP4TyXAMIwMYmBA0UuyQQwwQKaLcOkn1iCC+gkYRLx+7AaRoZ+Ai4aFQQBDwiz+3y5AgQAAAABJRU5ErkJggg==",
        Base64.NO_WRAP,
    )

    @Test fun stampsOnlyTheRequestedPageAndUndoRestoresTheOriginalHash() = runTest {
        val e = env {
            addPage(PDPage())
            addPage(PDPage(PDRectangle(-20f, 30f, 300f, 500f)))
        }
        val before = FileOperations.hash(e.file)
        val png = signaturePng()
        val result = e.withUi(page = 2) { request ->
            assertFalse(request.hasSaved)
            assertEquals(PdfSignPageBounds(-20f, 30f, 280f, 530f, true), request.bounds)
            e.broker.respond(request.id, PdfSignBroker.Placement(png, -20f, 30f, 80f, false))
        }
        assertFalse(result.isError, result.content)
        assertNotEquals(before, FileOperations.hash(e.file))
        assertTrue(e.vault.entries.isEmpty())
        PDDocument.load(e.file).use { doc ->
            assertTrue(doc.getPage(0).resources?.xObjectNames?.none() != false)
            val page = doc.getPage(1)
            val resources = page.resources
            val image = assertIs<PDImageXObject>(resources.getXObject(resources.xObjectNames.single()))
            assertEquals(24, image.width)
            assertEquals(12, image.height)
            val parser = PDFStreamParser(page).apply { parse() }
            val matrix = parser.tokens.indexOfFirst { it is Operator && it.name == "cm" }
            assertTrue(matrix >= 6)
            assertEquals(listOf(80f, 0f, 0f, 40f, -20f, 30f), parser.tokens.subList(matrix - 6, matrix).map { (it as COSNumber).floatValue() })
        }
        val pdf = result.media.single()
        assertEquals("application/pdf", pdf.mimeType, "签名结果须带 PDF 入口，聊天里才能查看")
        assertEquals(e.file.canonicalFile, java.io.File(pdf.path).canonicalFile)
        assertFalse(pdf.sessionOwned, "工作区文件不能被会话清理当作自有媒体删除")
        val token = result.content.substringAfter("undo_token=", "").trim()
        assertTrue(token.isNotEmpty())
        val undo = e.files.restoreToken(token)
        assertFalse(undo.isError, undo.content)
        assertEquals(before, FileOperations.hash(e.file))
    }

    @Test fun cancellationAwaitsNewUserInputAndDoesNotWrite() = runTest {
        val e = env()
        val before = FileOperations.hash(e.file)
        val result = e.withUi { e.broker.respond(it.id, null) }
        assertTrue(result.isError)
        assertTrue(result.awaitUser)
        assertEquals(before, FileOperations.hash(e.file))
        assertTrue(e.vault.entries.isEmpty())
        assertNull(e.broker.request.value)
    }

    @Test fun leavingTheChatCancelsAnOutstandingSignature() = runTest {
        val e = env()
        val before = FileOperations.hash(e.file)
        val result = e.withUi { e.broker.detachUi(SESSION) }
        assertTrue(result.isError)
        assertTrue(result.awaitUser)
        assertEquals(before, FileOperations.hash(e.file))
    }

    @Test fun rejectsAStampThatWouldHangOffThePage() = runTest {
        val e = env()
        val before = FileOperations.hash(e.file)
        val result = e.withUi {
            e.broker.respond(it.id, PdfSignBroker.Placement(signaturePng(), it.bounds.right - 1f, 0f, 80f, true))
        }
        assertTrue(result.isError, result.content)
        assertTrue(result.content.contains("签名位置须完全在页面内"), result.content)
        assertEquals(before, FileOperations.hash(e.file))
        assertTrue(e.vault.entries.isEmpty())
    }

    @Test fun rejectsRotatedPagesBeforeAskingForAStamp() = runTest {
        val e = env { addPage(PDPage().apply { rotation = 90 }) }
        val before = FileOperations.hash(e.file)
        val result = e.withUi { error("Rotated page must never reach the signing dialog") }
        assertTrue(result.isError)
        assertTrue(result.content.contains("旋转"), result.content)
        assertEquals(before, FileOperations.hash(e.file))
    }

    @Test fun rejectsEncryptedPdfsWithOrWithoutAnOpenPassword() = runTest {
        for (password in listOf("", "fixture-password")) {
            val e = env {
                addPage(PDPage())
                protect(StandardProtectionPolicy("fixture-owner", password, AccessPermission()))
            }
            val before = FileOperations.hash(e.file)
            val result = e.withUi { error("Encrypted PDF must never reach the signing dialog") }
            assertTrue(result.isError)
            assertTrue(result.content.contains("加密 PDF"), result.content)
            assertEquals(before, FileOperations.hash(e.file))
        }
    }

    @Test fun optionallyStoresReusablePngOnlyInTheVault() = runTest {
        val e = env()
        val png = signaturePng()
        val encoded = Base64.encodeToString(png, Base64.NO_WRAP)
        ShadowLog.clear()
        val result = e.withUi {
            e.broker.respond(it.id, PdfSignBroker.Placement(png, 60f, 90f, 100f, true))
        }
        assertFalse(result.isError, result.content)
        assertEquals(mapOf(PdfSignBroker.KEY to encoded), e.vault.entries)
        assertContentEquals(png, e.broker.savedSignature())
        val pdfBytes = e.file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(pdfBytes.contains(encoded))
        assertFalse(pdfBytes.contains(png.toString(Charsets.ISO_8859_1)))
        assertFalse(result.content.contains(encoded))
        assertFalse(ShadowLog.getLogs().any { it.msg.contains(encoded) || it.msg.contains(png.toString(Charsets.ISO_8859_1)) })
        val subsequent = e.withUi {
            assertTrue(it.hasSaved)
            e.broker.respond(it.id, null)
        }
        assertTrue(subsequent.awaitUser)
    }

    @Test fun requiresTheRequestingChatToBeAttached() = runTest {
        val e = env()
        val before = FileOperations.hash(e.file)
        assertFalse(e.broker.uiAttached)
        val detached = e.sign()
        assertTrue(detached.isError)
        assertTrue(detached.content.contains("CHAT_UI_REQUIRED"), detached.content)
        e.broker.attachUi("another-chat")
        val wrongSession = e.sign()
        assertTrue(wrongSession.isError)
        assertTrue(wrongSession.content.contains("CHAT_UI_REQUIRED"), wrongSession.content)
        assertEquals(before, FileOperations.hash(e.file))
        assertNull(e.broker.request.value)
    }

    @Test fun doesNotOverwriteWhenTheSourceChangedDuringPlacement() = runTest {
        val e = env()
        val replacement = env { addPage(PDPage()); addPage(PDPage()) }.file
        val result = e.withUi {
            replacement.copyTo(e.file, overwrite = true)
            e.broker.respond(it.id, PdfSignBroker.Placement(signaturePng(), 60f, 90f, 100f, true))
        }
        assertTrue(result.isError)
        assertTrue(result.content.contains("已变更"), result.content)
        assertEquals(FileOperations.hash(replacement), FileOperations.hash(e.file))
        assertTrue(e.vault.entries.isEmpty())
    }

    private companion object { const val SESSION = "signature-test-chat" }
}
