package dev.aiharness.agent
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*
class BatchRenameTest{
 @get:Rule val temp=TemporaryFolder()
 private fun args(vararg a:Pair<String,String>)=buildJsonObject{a.forEach{put(it.first,it.second)}}.toString()
 @Test fun previewApplyRestartUndoAndConflictPreflight()=runTest{
  val root=temp.newFolder();val folder=File(root,"photos").apply{mkdir()};File(folder,"照片一.jpg").writeText("one");File(folder,"照片二.jpg").writeText("two")
  val fs=SafeFileSystem(root);val rename=BatchRename(fs)
  suspend fun call(name:String,raw:String)=rename.definitions.first{it.name==name}.executor.execute(raw)
  val plan=call("rename_plan",args("path" to folder.path,"prefix" to "旅行-"));assertFalse(plan.isError,plan.content);val id=plan.content.substringAfter("plan_id=").substringBefore('\n');assertTrue(File(folder,"照片一.jpg").exists())
  assertFalse(call("rename_apply",args("plan_id" to id)).isError);assertEquals("one",File(folder,"旅行-照片一.jpg").readText())
  File(folder,"照片二.jpg").writeText("new personal file")
  assertTrue(call("rename_undo",args("undo_token" to id)).isError);assertFalse(File(folder,"照片一.jpg").exists())
  File(folder,"照片二.jpg").delete();BatchRename(fs).undo(id);assertEquals("one",File(folder,"照片一.jpg").readText());assertEquals("two",File(folder,"照片二.jpg").readText())
 }
 @Test fun sourceChangeAndDuplicateDestinationsRefuseApply()=runTest{
  val root=temp.newFolder();val dir=File(root,"files").apply{mkdir()};File(dir,"a.txt").writeText("a");File(dir,"b.txt").writeText("b");val rename=BatchRename(SafeFileSystem(root))
  val plan=rename.definitions.first().executor.execute(args("path" to dir.path,"prefix" to "new-"));val id=plan.content.substringAfter("plan_id=").substringBefore('\n');File(dir,"a.txt").writeText("changed")
  assertTrue(rename.definitions[1].executor.execute(args("plan_id" to id)).isError);assertFalse(File(dir,"new-b.txt").exists())
  assertTrue(rename.definitions.first().executor.execute(args("path" to dir.path,"prefix" to "../")).isError)
 }
 @Test fun interruptedJournalCanRecoverAlreadyMovedSubset()=runTest{
  val root=temp.newFolder();val dir=File(root,"files").apply{mkdir()};File(dir,"a.txt").writeText("a");File(dir,"b.txt").writeText("b");val fs=SafeFileSystem(root);val rename=BatchRename(fs)
  val plan=rename.definitions.first().executor.execute(args("path" to dir.path,"prefix" to "new-"));val id=plan.content.substringAfter("plan_id=").substringBefore('\n');val record=File(root,".tool-state/rename/$id.json");val p=Json.parseToJsonElement(record.readText()).jsonObject
  java.nio.file.Files.move(File(dir,"a.txt").toPath(),File(dir,"new-a.txt").toPath());record.writeText(JsonObject(p+mapOf("status" to JsonPrimitive("executing"))).toString())
  BatchRename(fs).undo(id);assertEquals("a",File(dir,"a.txt").readText());assertEquals("b",File(dir,"b.txt").readText())
 }
}
