package dev.aiharness.feature.chat

import android.app.Application
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatImageSourceTest {
    @Test
    fun `markdown only resolves matching local receipts and explicit web or inline sources`() {
        val photo = File(System.getProperty("java.io.tmpdir"), "chat image.png").absoluteFile
        val allow = setOf(photo.path)
        assertNull(resolveMarkdownImage(photo.toURI().toString()))
        assertEquals(ChatImageSource.Local(photo.path), resolveMarkdownImage(photo.toURI().toASCIIString(), allow))
        assertEquals(ChatImageSource.Local(photo.path), resolveMarkdownImage(photo.invariantSeparatorsPath, allow))
        assertNull(chatLocalPath(photo.toURI().toASCIIString().substringBeforeLast('/') + "/%2e%2e/chat.png"))
        assertNull(chatLocalPath(photo.toURI().toASCIIString().substringBeforeLast('/') + "/chat%00.png"))
        assertNull(resolveMarkdownImage("content://foreign.test/photo.png", allow))
        assertNull(resolveMarkdownImage("file://foreign.test/photo.png", allow))
        assertNull(resolveMarkdownImage("https://name:secret@example.test/photo.png", allow))
        assertIs<ChatImageSource.Remote>(resolveMarkdownImage("https://example.test/photo.png#private"))
            .also { assertNull(it.url.fragment) }
        assertIs<ChatImageSource.Inline>(resolveMarkdownImage("data:image/svg+xml,%3Csvg%3E"))
        assertNull(resolveMarkdownImage("data:text/html;base64,YQ=="))
        assertNull(resolveMarkdownImage("data:image/png;base64," + "A".repeat(3 * 1024 * 1024 + 1)))
    }

    @Test
    fun `typed previews stay inside authorized roots even through a symlink`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val workspace = File(app.filesDir, "agent-files").apply { mkdirs() }
        val available = File(workspace, "attachment.png").apply { writeBytes(byteArrayOf(1)) }
        val outside = File(app.filesDir, "private.png").apply { writeBytes(byteArrayOf(1)) }
        assertEquals(available.canonicalFile, resolveChatMediaFile(app, available.path))
        assertEquals(available.canonicalFile, resolveChatMediaFile(app, available.toURI().toASCIIString()))
        assertEquals(available.canonicalFile, resolveChatMediaFile(app, available.invariantSeparatorsPath))
        assertNull(resolveChatMediaFile(app, outside.path))
        val sibling = File(app.filesDir, "agent-files-private").apply { mkdirs() }
            .resolve("private.png").apply { writeBytes(byteArrayOf(1)) }
        assertNull(resolveChatMediaFile(app, sibling.path))
        assertNull(resolveChatMediaFile(app, File(workspace, "../private.png").path))
        File(workspace, ".tool-state").apply { mkdirs() }.resolve("private.png").apply { writeBytes(byteArrayOf(1)) }
            .also { assertNull(resolveChatMediaFile(app, it.path)) }
        val link = workspace.resolve("linked.png").toPath()
        val symlink = runCatching { Files.createSymbolicLink(link, outside.toPath()) }.getOrNull()
        if (symlink != null) assertNull(resolveChatMediaFile(app, link.toString()))
    }

    @Test
    fun `large raster and viewBox SVG preserve aspect within decoder bounds`() {
        assertEquals(ChatImageSize(1, 1024), fitChatImage(1, Int.MAX_VALUE, 1024))
        assertEquals(ChatImageSize(20, 10), fitChatImage(20, 10, 1024))
        val source = Bitmap.createBitmap(2400, 800, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use { buffer ->
            try {
                source.eraseColor(android.graphics.Color.MAGENTA)
                assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, buffer))
                buffer.toByteArray()
            } finally {
                source.recycle()
            }
        }
        val raster = decodeChatImageBytes(bytes, svg = false, edge = CHAT_THUMBNAIL_EDGE)
        try {
            assertEquals(1024, raster.width)
            assertEquals(341, raster.height)
        } finally {
            raster.recycle()
        }
        val svg = decodeChatImageBytes(
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 600 100"><rect width="600" height="100" fill="red"/></svg>""".toByteArray(),
            svg = true, edge = 600,
        )
        try {
            assertEquals(600, svg.width)
            assertEquals(100, svg.height)
            assertEquals(android.graphics.Color.RED, svg.getPixel(300, 50))
        } finally {
            svg.recycle()
        }
        assertFails { decodeChatImageBytes(byteArrayOf(1, 2, 3), svg = false, edge = 128) }
        assertFails { decodeChatImageBytes("<!DOCTYPE svg><svg/>".toByteArray(), svg = true, edge = 128) }
    }
}
