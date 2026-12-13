package dev.aiharness.device

import androidx.test.core.app.ApplicationProvider
import android.app.Application
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import dev.aiharness.feature.workspace.SimpleDocxWriter
import dev.aiharness.feature.workspace.SimplePdfWriter
import java.io.File
import kotlin.test.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownPdfExportTest {
    @Test fun realPdfContainsAllPaginatedContentAndMatchingDocxSample(){
        val context=ApplicationProvider.getApplicationContext<Application>()
        PDFBoxResourceLoader.init(context)
        val markdown=buildString{
            append("# Markdown 排版验收\n\n## 语义与中文\n\n**粗体重点**、*斜体说明*、[链接](https://example.com)。\n\n> 引用内容。\n\n3. 第一个任务\n4. 第二个任务\n\n- [x] 已完成\n- [ ] 待办\n\n```kotlin\nval message = \"你好\"\n```\n\n## 跨页表格\n\n| 名称 | 数值 | 说明 |\n| --- | --- | --- |\n")
            repeat(100){append("| 项目${it+1} | ${it+1}.25 | 中文表格测试，内容完整保留。 |\n")}
            append("\n## 结尾\n\nEND_OF_DOCUMENT 全文结束。\n")
        }
        val root=File("build/outputs/markdown-acceptance").apply{mkdirs()}
        File(root,"sample.md").writeText(markdown)
        File(root,"sample.docx").writeBytes(SimpleDocxWriter.write(markdown))
        val probe=android.graphics.pdf.PdfDocument()
        val nativeHandle=org.robolectric.util.ReflectionHelpers.getField<Long>(probe,"mNativeDocument")
        probe.close()
        org.junit.Assume.assumeTrue("Android native PDF backend is unavailable in this JVM; use ConversationMediaDeviceTest on device",nativeHandle!=0L)
        val pdf=SimplePdfWriter.write("Markdown 排版验收",markdown)
        File(root,"sample.pdf").writeBytes(pdf)
        assertEquals("%PDF-",pdf.take(5).toByteArray().toString(Charsets.US_ASCII))
        PDDocument.load(pdf).use{document->
            assertTrue(document.numberOfPages>=3)
            val text=PDFTextStripper().getText(document)
            assertContains(text,"END_OF_DOCUMENT")
            assertContains(text,"100.25")
            assertFalse(text.contains("**粗体重点**"))
        }
    }
}
