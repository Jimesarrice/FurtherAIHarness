package dev.aiharness.agent

import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*
import kotlinx.serialization.json.*

class DirectoryArchiveTest {
    @get:Rule val temp=TemporaryFolder()
    private fun args(vararg args:Pair<String,String>)=buildJsonObject{args.forEach{put(it.first,it.second)}}.toString()
    @Test fun planApplyRestartUndoPreservesAllBytesAndIgnoresUnrelatedFiles()=runTest {
        val root=temp.newFolder();val src=File(root,"inbox").apply{mkdirs()};val dst=File(root,"organized")
        File(src,"report.txt").writeText("real fixture body");File(src,"nested").mkdir();File(src,"nested/photo.jpg").writeBytes(ByteArray(1024){it.toByte()})
        val hashes=src.walkTopDown().filter{it.isFile}.associate{it.relativeTo(src).path to FileOperations.hash(it)}
        val archive=DirectoryArchive(SafeFileSystem(root))
        val plan=archive.definitions.first{it.name=="archive_plan"}.executor.execute(args("path" to src.path,"destination" to dst.path));assertFalse(plan.isError,plan.content)
        val id=plan.content.substringAfter("plan_id=").substringBefore('\n')
        val applied=archive.definitions.first{it.name=="archive_apply"}.executor.execute(args("plan_id" to id));assertFalse(applied.isError,applied.content)
        assertEquals(0,src.walkTopDown().count{it.isFile});assertEquals(2,dst.walkTopDown().count{it.isFile})
        File(dst,"unrelated.txt").writeText("keep")
        val result=DirectoryArchive(SafeFileSystem(root)).undo(id);assertFalse(result.isError,result.content)
        assertEquals(hashes,src.walkTopDown().filter{it.isFile}.associate{it.relativeTo(src).path to FileOperations.hash(it)})
        assertEquals("keep",File(dst,"unrelated.txt").readText())
    }
    @Test fun interruptedApplyCanBeRecoveredFromPersistedPlan()=runTest {
        val root=temp.newFolder();val src=File(root,"src").apply{mkdir()};File(src,"a.txt").writeText("a");File(src,"b.csv").writeText("b")
        val fs=SafeFileSystem(root);val archive=DirectoryArchive(fs)
        val plan=archive.definitions.first{it.name=="archive_plan"}.executor.execute(args("path" to src.path,"destination" to File(root,"dst").path));val id=plan.content.substringAfter("plan_id=").substringBefore('\n')
        val record=File(root,".tool-state/archive/$id.json");val data=Json.parseToJsonElement(record.readText()).jsonObject
        val first=data["items"]!!.jsonArray.first().jsonObject;val target=File(first["destination"]!!.jsonPrimitive.content);target.parentFile.mkdirs();java.nio.file.Files.move(File(first["source"]!!.jsonPrimitive.content).toPath(),target.toPath())
        record.writeText(JsonObject(data+mapOf("status" to JsonPrimitive("executing"))).toString())
        DirectoryArchive(fs).undo(id);assertEquals("a",File(src,"a.txt").readText());assertEquals("b",File(src,"b.csv").readText());assertFalse(File(root,"dst").exists())
    }
    @Test fun changedSourceBlocksApplyAndUndoPreflightPreventsPartialChanges()=runTest {
        val root=temp.newFolder();val src=File(root,"src").apply{mkdir()};File(src,"a.txt").writeText("a");File(src,"b.txt").writeText("b")
        val archive=DirectoryArchive(SafeFileSystem(root));val dst=File(root,"dst")
        suspend fun call(name:String,raw:String)=archive.definitions.first{it.name==name}.executor.execute(raw)
        val plan=call("archive_plan",args("path" to src.path,"destination" to dst.path));val id=plan.content.substringAfter("plan_id=").substringBefore('\n')
        File(src,"a.txt").writeText("changed");assertTrue(call("archive_apply",args("plan_id" to id)).isError);assertFalse(dst.exists())
        File(src,"a.txt").writeText("a");val plan2=call("archive_plan",args("path" to src.path,"destination" to dst.path));val id2=plan2.content.substringAfter("plan_id=").substringBefore('\n')
        assertFalse(call("archive_apply",args("plan_id" to id2)).isError)
        File(src,"b.txt").writeText("new user data")
        assertTrue(call("archive_undo",args("undo_token" to id2)).isError)
        assertFalse(File(src,"a.txt").exists());assertEquals(2,dst.walkTopDown().count{it.isFile})
    }
}
