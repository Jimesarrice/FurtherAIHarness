package dev.aiharness.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.agent.DirectoryArchive
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.FileOperations
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** App-UID filesystem acceptance; touches only a newly created fixture directory. No permission grants or user-directory moves. */
@RunWith(AndroidJUnit4::class)
class FileFrameworkDeviceTest {
    @Test fun scannedPdfOcrIsLocal()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File(context.cacheDir,"ocr-acceptance.pdf")
        val pdf=android.graphics.pdf.PdfDocument()
        try{
            val page=pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(600,200,1).create())
            val paint=android.graphics.Paint().apply{color=android.graphics.Color.BLACK;textSize=36f;isAntiAlias=true}
            val bitmap=android.graphics.Bitmap.createBitmap(600,200,android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.WHITE);android.graphics.Canvas(bitmap).drawText("LOCAL OCR ACCEPTANCE 2026",20f,100f,paint)
            page.canvas.drawBitmap(bitmap,0f,0f,null);pdf.finishPage(page);file.outputStream().use{pdf.writeTo(it)};bitmap.recycle()
        }finally{pdf.close()}
        val text=LocalDocumentParser(context).ocr(file)
        assertTrue(text,text.contains("2026"));File(context.filesDir,"pdf-ocr-acceptance.txt").writeText(text)
    }
    @Test fun storageAndReversibleDirectoryArchive()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val base=File(context.filesDir,"framework-acceptance-${System.currentTimeMillis()}");assertTrue(base.mkdirs())
        val fs=SafeFileSystem(base);val inbox=File(base,"inbox").apply{mkdir()}
        File(inbox,"meeting.txt").writeText("归档验收：真实文件内容\n")
        File(inbox,"receipt.csv").writeText("date,amount\n2026-11-15,12.5\n")
        File(inbox,"images").mkdir();File(inbox,"images/sample.bin").writeBytes(ByteArray(4096){(it%251).toByte()})
        val before=inbox.walkTopDown().filter{it.isFile}.associate{it.relativeTo(inbox).path to FileOperations.hash(it)}
        val archive=DirectoryArchive(fs)
        val plan=archive.definitions.first{it.name=="archive_plan"}.executor.execute(buildJsonObject{put("path",inbox.path);put("destination",File(base,"organized").path)}.toString())
        assertFalse(plan.content,plan.isError);val id=plan.content.substringAfter("plan_id=").substringBefore('\n')
        val applied=archive.definitions.first{it.name=="archive_apply"}.executor.execute(buildJsonObject{put("plan_id",id)}.toString());assertFalse(applied.content,applied.isError)
        assertEquals(0,inbox.walkTopDown().count{it.isFile})
        val undone=DirectoryArchive(fs).undo(id);assertFalse(undone.content,undone.isError)
        val after=inbox.walkTopDown().filter{it.isFile}.associate{it.relativeTo(inbox).path to FileOperations.hash(it)};assertEquals(before,after)
        val diagnostic=StorageDiagnostics(context,CapabilityBroker(context)).report()
        val evidence=buildJsonObject{put("archive_fixture",base.path);put("file_count",before.size);put("hashes_match",before==after);put("diagnostic",Json.parseToJsonElement(diagnostic))}.toString()
        File(context.filesDir,"framework-acceptance.json").writeText(evidence)
        android.util.Log.i("FileFrameworkAcceptance",evidence)
        Unit
    }
}
