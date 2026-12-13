package dev.aiharness.device

import dev.aiharness.agent.ToolResult
import dev.aiharness.core.engine.OutboundPrivacyDenied
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** Observable route decisions; local failure never initiates cloud work. */
class DocumentParseRunner(
    private val local:suspend(File,Boolean,String?)->String,
    private val sensitive:(File)->Boolean,
    private val preflight:(Long)->Unit,
    private val analyze:suspend(File,String)->String,
    private val cache:File,
    private val approvalMode:String?=null,
    private val ocrRoute: () -> String? = { null },
    private val ocrMetadata: () -> JsonObject? = { null },
){
    suspend fun run(file:File,engine:String,route:String,ocr:Boolean,pages:String?,question:String):ToolResult {
        require(engine in setOf("local","auto","cloud")){"未知解析引擎"}
        val flagged=sensitive(file)
        val wantsCloud=ParsePolicy.usesCloud(engine,route,flagged)
        val decision=when{
            engine=="local"->"EXPLICIT_LOCAL"
            engine=="cloud" && flagged->"EXPLICIT_CLOUD_SENSITIVE"
            engine=="cloud"->"EXPLICIT_CLOUD"
            flagged->"SENSITIVE_AUTO_LOCAL"
            route=="cloud_allowed"->"AUTO_CLOUD_ALLOWED"
            route=="ask_each_time"->"CLOUD_REQUIRES_EXPLICIT_SELECTION"
            else->"LOCAL_ONLY_POLICY"
        }
        fun result(body:String,error:Boolean=false,status:String="not_requested",code:String?=null):ToolResult{
            val meta=buildJsonObject{if (ocr) { ocrRoute()?.let { put("ocr_route", it) }; ocrMetadata()?.forEach { (key, value) -> put(key, value) } };put("requested_engine",engine);put("route_code",decision);put("sensitive_or_unknown",flagged);put("risk_level",if(wantsCloud)if(flagged)3 else 2 else 0);put("gate_order","route_classification -> approval_policy -> quota_preflight -> outbound_privacy -> quota_reservation -> upload");approvalMode?.let{put("approval_mode",it)};put("cloud_status",status);put("effective_engine",if(status=="completed")"cloud" else "local");put("route_is_error",false);if(engine=="auto" && route=="local_only")put("action_hint","auto按全局仅本地成功路由；如需云端可显式engine=cloud，或在设置 > 文件解析与云配额更改默认路由");code?.let{put("error_code",it)}}
            val heading=when(decision){"SENSITIVE_AUTO_LOCAL"->"敏感内容或无法确认的内容：自动保持本地，未上传。";"EXPLICIT_CLOUD_SENSITIVE"->"显式选择云端：敏感内容按 L3 操作审批策略处理。通过外发授权后才预留配额并上传。";"EXPLICIT_LOCAL"->"按本次选择在本地解析，未上传。";"LOCAL_ONLY_POLICY"->"按全局local_only在本地解析，未上传。";"CLOUD_REQUIRES_EXPLICIT_SELECTION"->"本次未显式选择云端，保持本地；未上传。";else->"本次选择云端解析。"}
            return ToolResult("$heading\nmetadata=$meta\n\n$body",error)
        }
        suspend fun localResult(prefix:String="",status:String="not_requested",code:String?=null):ToolResult=try{
            val text=local(file,ocr,pages);require(text.isNotBlank()){"LOCAL_NO_TEXT：未抽取到有效文字"}
            result(prefix+text,status=status,code=code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutboundPrivacyDenied) {
            throw e
        } catch (e: Exception) {
            val localCode=when{e.message.orEmpty().contains("PDF_NO_TEXT_LAYER")->"PDF_NO_TEXT_LAYER";e.message.orEmpty().contains("OCR_NO_TEXT")->"OCR_NO_TEXT";else->"LOCAL_PARSE_FAILED"}
            result(prefix+"本地解析失败 [$localCode]：${e.message}。本地失败不会自动上传。",true,status,code?:localCode)
        }
        if(!wantsCloud)return localResult()
        var attempted=false
        var temp:File?=null
        try{
            val selected=ocr || !pages.isNullOrBlank()
            val extracted = try {
                local(file, ocr, pages).takeIf { it.isNotBlank() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutboundPrivacyDenied) {
                throw e
            } catch (e: Exception) {
                if (selected) return result(
                    "CLOUD_SELECTION_LOCAL_FAILED：选页/本地OCR失败，无法导出选定内容；未上传整个源文件。${e.message}",
                    true, "blocked_before_upload", "CLOUD_SELECTION_LOCAL_FAILED",
                )
                null
            }
            if(selected && extracted==null)return result("CLOUD_SELECTION_NO_TEXT：选定页面未抽取到文字；请本地OCR后重试。未上传。",true,"blocked_before_upload","CLOUD_SELECTION_NO_TEXT")
            val upload=if(extracted==null)file else File.createTempFile("parse-upload-",".txt",cache).also{temp=it;it.writeText(extracted)}
            preflight(upload.length())
            attempted=true
            val answer=analyze(upload,question)
            return result(answer,status="completed")
        }catch(e:CancellationException){throw e}
        catch(e:OutboundPrivacyDenied){throw e}
        catch(e:Exception){
            val code=when(e){is CloudQuotaException->e.code;is CloudProviderUnavailable->"CLOUD_PROVIDER_UNAVAILABLE";else->"CLOUD_SERVICE_FAILED"}
            val status=if(e is CloudQuotaException || e is CloudProviderUnavailable || !attempted)"blocked_before_upload" else "attempted"
            val explanation=if(status=="blocked_before_upload")"云端未执行 [$code]：${e.message}；未上传。\n已改用本地解析：\n" else "云端调用失败 [$code]：${e.message}；可能已产生请求，不能视为未上传或未计费。\n已改用本地解析：\n"
            return localResult(explanation,status,code)
        }finally{temp?.delete()}
    }
}

class CloudQuotaException(val code:String,message:String):IllegalArgumentException(message)
class CloudProviderUnavailable(message:String):IllegalStateException(message)
