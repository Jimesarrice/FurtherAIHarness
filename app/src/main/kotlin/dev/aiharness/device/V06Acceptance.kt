package dev.aiharness.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.ToolResult
import dev.aiharness.agent.FileOperations
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.*

@Singleton
class V06Acceptance @Inject constructor(@ApplicationContext private val context:Context){
    suspend fun run(host:AndroidHostTools):String {
        val workspace=File(context.filesDir,"agent-files");val root=File(workspace,"v06-${UUID.randomUUID()}").apply{check(mkdirs())}
        val oldRoute=host.route;val trashBefore=host.files.trashEmptyFingerprint()
        val undo=mutableListOf<String>()
        suspend fun call(name:String,vararg values:Pair<String,JsonElement>):ToolResult {
            val args=buildJsonObject{values.forEach{put(it.first,it.second)}}
            return host.decorate(host.definitions().last{it.name==name}).executor.execute(args.toString())
        }
        suspend fun split(source:File):Boolean {
            val dest=File(root,"split-${UUID.randomUUID()}.pdf")
            val result=call("pdf_split","path" to JsonPrimitive(source.path),"pages" to JsonPrimitive("1-2"),"destination" to JsonPrimitive(dest.path))
            check(!result.isError){"选页拆分失败：${result.content}"};undo+=result.content.substringAfter("undo_token=").trim()
            return PDDocument.load(dest).use{it.numberOfPages==2}
        }
        try{
            val sensitive=File(root,"银行-测试.txt").apply{writeText("银行 密码 仅本地")}
            val plain=File(root,"普通.txt").apply{writeText("ordinary fixture")}
            host.route="cloud_allowed"
            val local=call("doc_parse","path" to JsonPrimitive(sensitive.path),"engine" to JsonPrimitive("auto"))
            check(!local.isError && local.content.contains("SENSITIVE_AUTO_LOCAL") && local.content.contains("not_requested"))
            val actualQuotaDisabled=!host.cloudQuota.enabled
            val quotaResult=if(actualQuotaDisabled){
                val result=call("doc_parse","path" to JsonPrimitive(plain.path),"engine" to JsonPrimitive("cloud"))
                check(!result.isError && result.content.contains("CLOUD_QUOTA_DISABLED") && result.content.contains("blocked_before_upload"));true
            }else false
            PDFBoxResourceLoader.init(context)
            val source=File(root,"long-scan.pdf")
            val bitmap=Bitmap.createBitmap(800,300,Bitmap.Config.ARGB_8888)
            try{
                bitmap.eraseColor(Color.WHITE);Canvas(bitmap).drawText("LOCAL OCR ACCEPTANCE 2026",20f,140f,Paint().apply{color=Color.BLACK;textSize=42f;isAntiAlias=true})
                val bytes=ByteArrayOutputStream().also{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}.toByteArray()
                PDDocument().use{doc->repeat(501){i->val page=PDPage();doc.addPage(page);if(i==0)PDPageContentStream(doc,page).use{it.drawImage(PDImageXObject.createFromByteArray(doc,bytes,"ocr-fixture"),20f,350f,550f,210f)}};doc.save(source)}
            }finally{bitmap.recycle()}
            val before=FileOperations.hash(source)
            val blank=call("doc_parse","path" to JsonPrimitive(source.path),"engine" to JsonPrimitive("local"),"pages" to JsonPrimitive("1-2"))
            check(blank.isError && blank.content.contains("PDF_NO_TEXT_LAYER"))
            check(split(source))
            val ocr=call("doc_parse","path" to JsonPrimitive(source.path),"engine" to JsonPrimitive("local"),"ocr" to JsonPrimitive(true),"pages" to JsonPrimitive("1"))
            check(!ocr.isError && ocr.content.contains("2026") && ocr.content.contains("总页数=501")){"501页扫描PDF选页OCR未通过"}
            check(FileOperations.hash(source)==before)
            val real=android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).listFiles().orEmpty().singleOrNull{it.extension.equals("pdf",true) && it.length()==12060101L}
            val realEvidence=buildJsonObject{
                put("matched_existing_pdf",real!=null)
                if(real!=null){
                    val hash=FileOperations.hash(real);val pages=PDDocument.load(real).use{it.numberOfPages};check(pages>200)
                    check(split(real))
                    val parsed=call("doc_parse","path" to JsonPrimitive(real.path),"engine" to JsonPrimitive("local"),"pages" to JsonPrimitive("1-2"))
                    val realOcr=call("doc_parse","path" to JsonPrimitive(real.path),"engine" to JsonPrimitive("local"),"ocr" to JsonPrimitive(true),"pages" to JsonPrimitive("1-2"))
                    check(!realOcr.isError){"真实PDF选页OCR未通过"}
                    check(FileOperations.hash(real)==hash)
                    put("bytes",real.length());put("source_pages",pages);put("selected_split_pages",2);put("selected_ocr_success",true);put("blank_text_reported",parsed.isError && parsed.content.contains("PDF_NO_TEXT_LAYER"));put("source_hash_unchanged",true)
                }
            }
            undo.forEach{token->val result=call("audit_undo","undo_token" to JsonPrimitive(token));check(!result.isError)};undo.clear()
            val cleanup=Json.parseToJsonElement(LegacyFixtureCleanup.clean(workspace))
            check(host.files.trashEmptyFingerprint()==trashBefore){"已有回收站备份发生变化"}
            val storage=call("app_storage_usage","category" to JsonPrimitive("summary"));check(!storage.isError)
            val modelDetails=call("app_storage_usage","category" to JsonPrimitive("models"));check(!modelDetails.isError)
            val speechDetails=call("app_storage_usage","category" to JsonPrimitive("speech_models"));check(!speechDetails.isError)
            File(context.filesDir,"v06-storage-models.json").writeText(modelDetails.content)
            File(context.filesDir,"v06-storage-speech.json").writeText(speechDetails.content)
            val result=buildJsonObject{
                put("package",context.packageName);put("version",dev.aiharness.BuildConfig.VERSION_NAME);put("sensitive_auto_reason_visible",true);put("live_quota_disabled_tested",quotaResult)
                put("long_scan_source_pages",501);put("long_scan_split",true);put("long_scan_selected_ocr",true);put("blank_text_explicit_error",true);put("real_pdf",realEvidence)
                put("legacy_fixture_cleanup",cleanup);put("own_storage",Json.parseToJsonElement(storage.content));put("models",Json.parseToJsonElement(modelDetails.content));put("speech_models",Json.parseToJsonElement(speechDetails.content));put("existing_trash_unchanged",true);put("no_cloud_upload",true)
            }.toString()
            File(context.filesDir,"v06-acceptance.json").writeText(result);return result
        }finally{
            host.route=oldRoute
            undo.forEach{runCatching{call("audit_undo","undo_token" to JsonPrimitive(it))}}
            LegacyFixtureCleanup.removeOwnedFixture(workspace,root,"v06-")
        }
    }
}
