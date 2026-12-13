package dev.aiharness.agent
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*
class FileUtilitiesTest {
 @get:Rule val temp=TemporaryFolder()
 @Test fun duplicatesReportOnlyAndDiffTracksUnicodeLines()=runTest{
  val root=temp.newFolder();File(root,"a.txt").writeText("相同\n旧行\n");File(root,"copy.txt").writeText("相同\n旧行\n");File(root,"b.txt").writeText("相同\n新行\n")
  val tools=FileUtilities(SafeFileSystem(root)).definitions
  val dup=tools.first{it.name=="file_duplicates"}.executor.execute("""{"path":"."}""");assertFalse(dup.isError,dup.content);val data=Json.parseToJsonElement(dup.content).jsonObject;assertEquals(1,data["groups"]!!.jsonArray.size);assertEquals(3,root.listFiles()!!.size)
  val diff=tools.first{it.name=="text_diff"}.executor.execute("""{"path":"a.txt","other_path":"b.txt"}""");assertFalse(diff.isError);val d=Json.parseToJsonElement(diff.content).jsonObject;assertEquals(1,d["added_lines"]!!.jsonPrimitive.int);assertEquals(1,d["removed_lines"]!!.jsonPrimitive.int)
 }
 @Test fun binaryOversizeAndTraversalAreRejected()=runTest{
  val root=temp.newFolder();File(root,"a.txt").writeBytes(byteArrayOf(0));File(root,"b.txt").writeText("x")
  val tool=FileUtilities(SafeFileSystem(root)).definitions.last();assertTrue(tool.executor.execute("""{"path":"a.txt","other_path":"b.txt"}""").isError)
  File(root,"a.txt").writeText("x".repeat(262145));assertTrue(tool.executor.execute("""{"path":"a.txt","other_path":"b.txt"}""").isError)
  assertTrue(tool.executor.execute("""{"path":"../outside","other_path":"b.txt"}""").isError)
 }
}
