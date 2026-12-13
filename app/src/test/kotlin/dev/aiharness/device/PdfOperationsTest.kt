package dev.aiharness.device
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import dev.aiharness.agent.*
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*
@RunWith(RobolectricTestRunner::class) @Config(sdk=[34])
class PdfOperationsTest {
 @get:Rule val temp=TemporaryFolder()
 private fun args(vararg a:Pair<String,String>)=buildJsonObject{a.forEach{put(it.first,it.second)}}.toString()
 @Test fun pageRangesRejectDuplicatesAndInvalidRanges(){assertEquals(listOf(3,1,2),PdfOperations.pageNumbers("3,1-2",3));listOf("0","4","3-1","1,1","x").forEach{assertFails{PdfOperations.pageNumbers(it,3)}}}
 @Test fun splitMergePreservePageOrderAndUndoOutput()=runTest{
  val root=temp.newFolder();val fs=SafeFileSystem(root);val files=FileOperations(fs);val tools=PdfOperations(ApplicationProvider.getApplicationContext<Context>(),fs,files).definitions
  val source=File(root,"input.pdf");PDDocument().use{doc->repeat(3){i->val page=PDPage().apply{rotation=i*90};doc.addPage(page);com.tom_roush.pdfbox.pdmodel.PDPageContentStream(doc,page).use{stream->stream.beginText();stream.setFont(com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA,12f);stream.newLineAtOffset(40f,700f);stream.showText("PAGE${i+1}");stream.endText()}};doc.save(source)}
  val split=tools.last().executor.execute(args("path" to source.path,"pages" to "3,1","destination" to File(root,"split.pdf").path));assertFalse(split.isError,split.content)
  PDDocument.load(File(root,"split.pdf")).use{assertEquals(2,it.numberOfPages);assertEquals(180,it.getPage(0).rotation);assertEquals(0,it.getPage(1).rotation);val text=com.tom_roush.pdfbox.text.PDFTextStripper().getText(it);assertTrue(text.indexOf("PAGE3")<text.indexOf("PAGE1"));assertTrue(text.contains("PAGE3"))}
  val merge=tools.first().executor.execute(buildJsonObject{put("paths",JsonArray(listOf(JsonPrimitive(source.path),JsonPrimitive(File(root,"split.pdf").path))));put("destination",File(root,"merged.pdf").path)}.toString());assertFalse(merge.isError,merge.content)
  PDDocument.load(File(root,"merged.pdf")).use{assertEquals(5,it.numberOfPages);assertEquals(180,it.getPage(3).rotation)}
  assertFalse(files.restoreToken(merge.content.substringAfter("undo_token=")).isError);assertFalse(File(root,"merged.pdf").exists());assertTrue(source.exists())
  assertTrue(tools.last().executor.execute(args("path" to source.path,"pages" to "1","destination" to source.path)).isError)
 }
 @Test fun longSourceAllowsSmallSplitAndSelectedTextWhileBlankPdfIsExplicitError()=runTest{
  val context=ApplicationProvider.getApplicationContext<Context>();val root=temp.newFolder();val fs=SafeFileSystem(root);val ops=FileOperations(fs);val tools=PdfOperations(context,fs,ops).definitions
  val source=File(root,"long-book.pdf")
  PDDocument().use{doc->repeat(501){i->val page=PDPage();doc.addPage(page);if(i==500)com.tom_roush.pdfbox.pdmodel.PDPageContentStream(doc,page).use{stream->stream.beginText();stream.setFont(com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA,12f);stream.newLineAtOffset(40f,700f);stream.showText("LASTPAGE501");stream.endText()}};doc.save(source)}
  val before=FileOperations.hash(source)
  val result=tools.last().executor.execute(args("path" to source.path,"pages" to "501,1","destination" to File(root,"selected.pdf").path))
  assertFalse(result.isError,result.content);PDDocument.load(File(root,"selected.pdf")).use{assertEquals(2,it.numberOfPages);assertTrue(com.tom_roush.pdfbox.text.PDFTextStripper().getText(it).contains("LASTPAGE501"))}
  val parser=LocalDocumentParser(context);val text=parser.parse(source,"501")
  assertTrue(text.contains("LASTPAGE501"));assertTrue(text.contains("总页数=501"));assertTrue(text.contains("未处理页数=500"))
  val blank=assertFailsWith<IllegalArgumentException>{parser.parse(source,"1-2")};assertTrue(blank.message!!.contains("PDF_NO_TEXT_LAYER"));assertTrue(blank.message!!.contains("ocr=true"))
  val oldExtractor=assertFailsWith<IllegalArgumentException>{dev.aiharness.feature.workspace.FileTextExtractor.extract(context,"blank.pdf",File(root,"selected.pdf").let{file->val empty=File(root,"empty.pdf");PDDocument().use{doc->doc.addPage(PDPage());doc.save(empty)};empty.readBytes()})}
  assertTrue(oldExtractor.message!!.contains("PDF_NO_TEXT_LAYER"))
  assertEquals(before,FileOperations.hash(source));assertEquals(listOf(501,1),PdfPages.select("501,1",501,50));assertFails{PdfPages.select(null,501,50)}
  assertFails{PdfPages.select("1-2147483647",Int.MAX_VALUE,50)};assertFails{PdfPages.select("1-51",501,50)}
 }

 @Test fun missingInputHasSpecificErrorBeforeCreatingOutput()=runTest{
  val root=temp.newFolder();val fs=SafeFileSystem(root);val tools=PdfOperations(ApplicationProvider.getApplicationContext<Context>(),fs,FileOperations(fs)).definitions
  val valid=File(root,"valid.pdf");PDDocument().use{doc->doc.addPage(PDPage());doc.save(valid)}
  val missing=File(root,"deleted.pdf");val destination=File(root,"output.pdf")
  val result=tools.first().executor.execute(buildJsonObject{put("paths",JsonArray(listOf(JsonPrimitive(valid.path),JsonPrimitive(missing.path))));put("destination",destination.path)}.toString())
  assertTrue(result.isError);assertTrue(result.content.contains("PDF_NOT_FOUND"));assertTrue(result.content.contains("不存在"));assertFalse(result.content.contains("40MiB"));assertFalse(destination.exists())
  for((input,code) in listOf(root to "PDF_NOT_FILE",File(root,"empty.pdf").apply{createNewFile()} to "PDF_EMPTY",File(root,"wrong.txt").apply{writeText("text")} to "PDF_FORMAT_REQUIRED")){
   val split=tools.last().executor.execute(args("path" to input.path,"pages" to "1","destination" to destination.path));assertTrue(split.isError);assertTrue(split.content.contains(code),split.content)
  }
 }

}
