package dev.aiharness.agent

import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class CrossVolumeArchiveTest {
    @get:Rule val temp=TemporaryFolder()
    private fun args(vararg values:Pair<String,String>)=buildJsonObject{values.forEach{put(it.first,it.second)}}.toString()
    @Test fun forcedRenameFailureCopiesVerifiesDeletesAndUndoUsesSameFallback()=runTest{
        val root=temp.newFolder();val source=File(root,"src").apply{mkdir()};val file=File(source,"a.txt").apply{writeText("完整数据".repeat(2000))};val hash=FileOperations.hash(file)
        val target=File(root,"organized");val fs=SafeFileSystem(root);val mover=VerifiedFileMove{_,_->false};val archive=DirectoryArchive(fs,mover)
        val plan=archive.definitions.first{it.name=="archive_plan"}.executor.execute(args("path" to source.path,"destination" to target.path));val id=plan.content.substringAfter("plan_id=").substringBefore('\n')
        val applied=archive.definitions.first{it.name=="archive_apply"}.executor.execute(args("plan_id" to id));assertFalse(applied.isError,applied.content);assertFalse(file.exists())
        assertEquals(hash,FileOperations.hash(target.walkTopDown().first{it.isFile}))
        val reverseStage=mover.staging(file,hash);reverseStage.writeText("partial reverse transfer")
        val undo=DirectoryArchive(fs,mover).undo(id);assertFalse(undo.isError,undo.content);assertFalse(reverseStage.exists());assertEquals(hash,FileOperations.hash(file));assertFalse(target.exists())
    }
    @Test fun interruptedCopyAndVerifiedDuplicateStatesAreUndoable(){
        val root=temp.newFolder();val source=File(root,"src").apply{mkdir()};val file=File(source,"a.txt").apply{writeText("original")};val fs=SafeFileSystem(root);val mover=VerifiedFileMove{_,_->false}
        kotlinx.coroutines.runBlocking{
            val archive=DirectoryArchive(fs,mover);val plan=archive.definitions.first{it.name=="archive_plan"}.executor.execute(args("path" to source.path,"destination" to File(root,"dst").path));val id=plan.content.substringAfter("plan_id=").substringBefore('\n')
            val record=File(root,".tool-state/archive/$id.json");val p=Json.parseToJsonElement(record.readText()).jsonObject;val item=p["items"]!!.jsonArray.single().jsonObject;val target=File(item["destination"]!!.jsonPrimitive.content);target.parentFile.mkdirs()
            val stage=mover.staging(target,FileOperations.hash(file));stage.writeText("partial");record.writeText(JsonObject(p+mapOf("status" to JsonPrimitive("executing"))).toString())
            assertFalse(archive.undo(id).isError);assertFalse(stage.exists());assertEquals("original",file.readText())
            val second=archive.definitions.first{it.name=="archive_plan"}.executor.execute(args("path" to source.path,"destination" to File(root,"dst2").path));val id2=second.content.substringAfter("plan_id=").substringBefore('\n');val record2=File(root,".tool-state/archive/$id2.json");val p2=Json.parseToJsonElement(record2.readText()).jsonObject;val target2=File(p2["items"]!!.jsonArray.single().jsonObject["destination"]!!.jsonPrimitive.content);target2.parentFile.mkdirs();file.copyTo(target2);record2.writeText(JsonObject(p2+mapOf("status" to JsonPrimitive("executing"))).toString())
            assertFalse(archive.undo(id2).isError);assertFalse(target2.exists());assertEquals("original",file.readText())
        }
    }
    @Test fun destinationConflictNeverOverwritesUserFile(){
        val root=temp.newFolder();val source=File(root,"a").apply{writeText("source")};val target=File(root,"b").apply{writeText("user data")}
        assertFailsWith<IllegalArgumentException>{VerifiedFileMove{_,_->false}.move(source,target,FileOperations.hash(source),source.lastModified())}
        assertEquals("user data",target.readText());assertEquals("source",source.readText())
    }
}
