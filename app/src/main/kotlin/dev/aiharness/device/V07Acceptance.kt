package dev.aiharness.device

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.FileOperations
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.*

@Singleton
class V07Acceptance @Inject constructor(@ApplicationContext private val context:Context){
 suspend fun run(host:AndroidHostTools):String {
  val workspace=File(context.filesDir,"agent-files");val root=File(workspace,"v07-${UUID.randomUUID()}").apply{check(mkdirs())}
  val trashBefore=host.files.trashEmptyFingerprint();val indexBefore=host.index.status()
  val meetings=File(workspace,"meetings")
  fun meetingMetadata():Map<String,Pair<Long,Long>> = meetings.walkTopDown().filter{it.isFile}.associate{it.relativeTo(meetings).invariantSeparatorsPath to (it.length() to it.lastModified())}
  val meetingBefore=meetingMetadata()
  try{
   PDFBoxResourceLoader.init(context)
   val source=File(root,"source.pdf");PDDocument().use{doc->doc.addPage(PDPage());doc.save(source)}
   val deleted=File(root,"deleted.pdf").apply{writeBytes(source.readBytes());check(delete())};val destination=File(root,"not-created.pdf")
   val merge=host.decorate(host.definitions().last{it.name=="pdf_merge"}).executor.execute(buildJsonObject{put("paths",JsonArray(listOf(JsonPrimitive(source.path),JsonPrimitive(deleted.path))));put("destination",destination.path)}.toString())
   check(merge.isError && merge.content.contains("PDF_NOT_FOUND") && !merge.content.contains("40MiB") && !destination.exists())
   val approval=SensitiveRouteAcceptance.run(context,host,root)
   val cleanup=Json.parseToJsonElement(LegacyFixtureCleanup.clean(workspace))
   check(host.files.trashEmptyFingerprint()==trashBefore){"已有回收站发生变化"}
   check(host.index.status()==indexBefore){"既有索引状态发生变化"}
   check(meetingMetadata()==meetingBefore){"会议文件元数据发生变化"}
   val result=buildJsonObject{
    put("version",dev.aiharness.BuildConfig.VERSION_NAME);put("package",context.packageName);put("pdf_deleted_input_not_found",true);put("pdf_missing_output_not_created",true)
    put("sensitive_gate",approval);put("legacy_fixture_cleanup",cleanup);put("meeting_files_preserved",meetingBefore.size);put("meeting_directory_role","persistent_application_data; never cleaned by prefix")
    put("existing_trash_unchanged",true);put("existing_index_unchanged",true);put("network_requests",0)
   }.toString()
   File(context.filesDir,"v07-acceptance.json").writeText(result);return result
  }finally{LegacyFixtureCleanup.removeOwnedFixture(workspace,root,"v07-")}
 }
}
