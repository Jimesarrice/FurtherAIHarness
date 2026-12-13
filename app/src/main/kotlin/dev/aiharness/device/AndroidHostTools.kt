package dev.aiharness.device

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.BuildConfig
import dev.aiharness.agent.*
import dev.aiharness.core.engine.ToolArguments
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.device.image.LocalImageTools
import dev.aiharness.device.image.labelRes
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Singleton
class AndroidHostTools @Inject constructor(
    @ApplicationContext private val context:Context,
    private val capabilities:CapabilityBroker,
    private val workspace:dev.aiharness.core.workspace.WorkspaceStore,
    val storageDiagnostics:StorageDiagnostics,
    val appStorage:AppStorageUsage,
    private val storageManagement: StorageManagement,
    val fileAcceptance:FileFrameworkAcceptance,
    val v06Acceptance:V06Acceptance,
    val v07Acceptance:V07Acceptance,
    val v160Acceptance:V160Acceptance,
    val cloudQuota:CloudParseQuota,
    private val audit:ToolAuditStore,
    private val parser:LocalDocumentParser,
    val index:LocalFileIndex,
    private val system:SystemTools,
    private val office:OfficeSystemTools,
    private val capture:ScreenCaptureBroker,
    private val deepSeek:AppDeepSeekToolBackend,
    private val meetingFiles:MeetingFiles,
    val development:DevelopmentAccess,
    val termux:TermuxBridge,
    val apkDevelopment:ApkDevelopmentTools,
    val developmentInstaller:DevelopmentInstaller,
    private val documentExports:DocumentExportTools,
    private val mediaGeneration:MediaGenerationTools,
    private val mediaProviderDocs: MediaProviderDocs,
    private val videoTools:dev.aiharness.device.video.VideoTools,
    private val todoTools: TodoTools,
    mailServices: MailServices,
    private val db: dev.aiharness.core.data.db.AiHarnessDatabase,
    private val existingAudioAsr: dev.aiharness.device.speech.AndroidExistingAudioAsr,
    private val pdfSignBroker: PdfSignBroker,
    docScanBroker: DocScanBroker,
    val semanticIndex: SemanticFileIndex,
    automation: dagger.Lazy<dev.aiharness.automation.AutomationRuntime>,
    private val ocr: LocalOcr,
    localImageRuntime: dagger.Lazy<dev.aiharness.device.image.LocalImageRuntime>,
):HostTools {
    val fs = deviceToolFileSystem(context, capabilities)
    private val automationTools by lazy { dev.aiharness.automation.AutomationTools(automation.get().actions) }
    private val imageTools = LocalImageTools(fs,
        { edit -> context.getString(if (edit) dev.aiharness.core.ui.R.string.local_image_edit else dev.aiharness.core.ui.R.string.local_image_generate) },
        { error -> context.getString(error.labelRes()) },
        { request -> localImageRuntime.get().execute(request) })
    val files=androidFileOperations(fs)
    private val mail = mailServices.tools(fs)
    val scripts=ScriptTools(File(context.filesDir,"development/scripts")){development.scriptsEnabled}
    private val archive=DirectoryArchive(fs, onSourceMoved=meetingFiles::onArchiveSourceMoved)
    private val rename=BatchRename(fs)
    private val utilities=FileUtilities(fs)
    private val pdf=PdfOperations(context,fs,files)
    private val pdfEdit=PdfEditTools(context,fs,files)
    private val scanTextLayer = PdfTextLayer(MlKitPageTextRecognizer(), SystemScanFonts())
    private val pdfOcr = PdfOcrLayerTool(context, fs, files, scanTextLayer)
    private val docScan = DocScanTool(context, fs, files, docScanBroker, scanTextLayer, SystemScanCamera(context, capabilities))
    private val pdfSign=PdfSignTools(context,fs,files,pdfSignBroker)
    private val officeEdit=OfficeEditTools(fs,files)
    private val officeExternal=OfficeExternalEdit(context,capabilities,fs,files)
    private val prefs=context.getSharedPreferences("tool-policy",Context.MODE_PRIVATE)
    override fun sessionActivity(sessionId:String,title:String,running:Boolean,awaitingApproval:Boolean){ChatExecutionService.update(context,sessionId,title,running,awaitingApproval)}
    override fun approvalMode():ApprovalMode=runCatching{ApprovalMode.valueOf(prefs.getString("approval_mode","AUTOMATIC")!!)}.getOrDefault(ApprovalMode.AUTOMATIC)
    fun setApprovalMode(value:ApprovalMode){check(prefs.edit().putString("approval_mode",value.name).commit())}
    var route:String
        get()=prefs.getString("parse_route","local_only") ?: "local_only"
        set(value){require(value in setOf("local_only","ask_each_time","cloud_allowed"));check(prefs.edit().putString("parse_route",value).commit())}
    suspend fun voiceConfiguration(): JsonObject = videoTools.voiceSettings()
    fun mediaConfiguration(): JsonObject = mediaGeneration.store.publicConfig()

    override fun sessionReference(sessionId:String,maxChars:Int):String = meetingFiles.reference(sessionId,maxChars)
    override suspend fun readExactMeeting(id: String): dev.aiharness.core.workspace.MeetingView? =
        db.meetingDao().byId(id)?.takeIf { it.status in setOf("stopped", "done") }?.let {
            dev.aiharness.core.workspace.MeetingView(it.id, it.title, it.transcriptJson, it.summaryMd, it.createdAt)
        }
    override suspend fun translateOffline(text: String, sourceLang: String, targetLang: String): String? =
        translateWithMlKit(context, text, sourceLang, targetLang)
    override fun dynamicDefinitions():List<ToolDefinition> = scripts.definitions()
    override fun definitions():List<ToolDefinition> = files.definitions.filterNot { it.name == "audit_undo" }.map { definition ->
        if(definition.name=="file_restore")definition.copy(executor=ToolExecutor { raw ->
            meetingFiles.restoreFileUndo(files,ToolArguments.parseObject(raw).s("undo_token"))
        }) else definition
    } + archive.definitions + rename.definitions + utilities.definitions + pdf.definitions + pdfEdit.definitions + listOf(pdfSign.definition, pdfOcr.definition, docScan.definition) + officeEdit.definitions + listOf(officeExternal.definition) + system.definitions(fs) + office.definitions(fs) + scripts.definitions() + termux.definitions() + apkDevelopment.definitions() + developmentInstaller.definitions() + listOf(documentExports.definition, mediaProviderDocs.definition) + mediaGeneration.definitions + videoTools.definitions + todoTools.definitions + mail.definitions + automationTools.definitions + imageTools.definitions + listOf(
        existingAudioAsr.definition(fs), semanticIndex.definition(fs), ImageOcrTool(fs, ocr).definition,
        tool("audit_undo","按undo_token统一撤销文件或系统操作；检测目标冲突并拒绝覆盖。",false){a->
            val token=a.s("undo_token");require(Regex("[a-f0-9-]{36}").matches(token))
            if(workspace.hasDocUndo(token))ToolResult(workspace.undoDoc(token)) else if(rename.hasToken(token))rename.undo(token) else if(archive.hasToken(token))archive.undo(token) else if(system.hasUndo(token))system.undo(token) else meetingFiles.restoreFileUndo(files,token)
        },
        tool("view_image","读取本地图片尺寸、颜色等摘要，同时为用户显示真实聊天预览；不上传。",true){args->
            val file=fs.resolve(args.s("path"))
            val mime=dev.aiharness.core.engine.ChatMedia.mimeForName(file.name)?.takeIf{it.startsWith("image/")}
            require(mime!=null && file.isFile && file.length()>0){"路径不是可预览的本地图片"}
            ToolResult(parser.imageMeta(file),media=listOf(dev.aiharness.core.engine.ChatMedia(file.path,mime)))
        },
        tool("storage_diagnostics","以应用自身UID对共享根/Download/Android data/obb做只读stat和opendir探测，不读取内容；未授全盘时不推断授权后可达性。",true){_->ToolResult(storageDiagnostics.report())},
        tool("app_storage_usage","只读统计应用的分类占用，不读取正文。summary含应用私有及应用专属外部存储（不含共享工程）；category=summary|models|speech_models|workspace|trash|databases|preferences|cache|code_cache|no_backup|other_files|other_private|image_models|other_external|external_cache；offset分页。preferences仅总量。",true){a->
            withContext(Dispatchers.IO) { ToolResult(appStorage.report(a.s("category","summary"),a.i("offset"))) }
        },
        storageManagement.cacheTool,
        tool("cloud_quota_status","云解析配额开关、单次/每日字节数与次数；默认关闭。",true){_->ToolResult(cloudQuota.status())},
        tool("permission_status","实时检查capability：files/photos/audio/media_location/location/notifications/calendar/contacts/exact_alarm/overlay/clipboard/apps（侧载另有 call_log/sms）。",true){a->ToolResult("${a.s("capability")} granted=${capabilities.granted(a.s("capability"))}")},
        tool("permission_request","在前台向用户申请指定capability。系统可拒绝，120s超时。",false){a->ToolResult("granted=${capabilities.ask(a.s("capability"))}")},
        tool("device_info","读取型号、系统、内存、存储和当前文件授权；不需要权限。",true){_->
            val info=android.app.ActivityManager.MemoryInfo();context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(info)
            ToolResult("model=${Build.MANUFACTURER} ${Build.MODEL}\nandroid=${Build.VERSION.RELEASE}\napi=${Build.VERSION.SDK_INT}\nabi=${Build.SUPPORTED_ABIS.joinToString()}\ntotal_ram=${info.totalMem}\navailable_ram=${info.availMem}\nworkspace=${fs.workspace.path}\nfree_bytes=${fs.workspace.usableSpace}\nall_files=${capabilities.granted("files")}\ndistribution=${if(BuildConfig.SIDELOAD)"sideload" else "play"}")
        },
        tool("screen_capture","单次截屏保存到新path；每次L3审批后仍需系统MediaProjection授权，拒绝或120秒超时即结束，不上传。",false){a->val f=fs.mutable(a.s("path"));val result=capture.capture(f);ToolResult(result,result.startsWith("ERROR"))},
        tool("image_meta","本地图片宽高、MIME与大小，不上传。",true){a->ToolResult(parser.imageMeta(fs.resolve(a.s("path"))))},
        tool("media_probe","本地媒体时长、宽高与MIME。",true){a->ToolResult(parser.mediaProbe(fs.resolve(a.s("path"))))},
        tool("doc_parse","本地解析PDF/docx/xlsx/pptx/EPUB/HTML/文本；engine=local|cloud|auto只决定解析路由，ocr=true时ocr_engine=auto|paddle|mlkit独立决定端上OCR；PDF支持pages=1-3,5，OCR单次50页、文本单次200页，源总页数不限。返回route_code/cloud_status/risk_level/approval_mode/gate_order、ocr_route和具体失败码。敏感auto保持本地；敏感显式cloud按L3，经当前审批策略放行再校验配额。默认local_only；本地失败绝不自动上传。",true,parameterSchema=DOC_PARSE_PARAMS){a->parse(a)},
        tool("index_build","在path构建本地SQLite FTS增量索引，禁止上传；最多10000文件。",true){a->ToolResult(index.build(fs,fs.resolve(a.s("path")),parser))},
        tool("index_status","本地索引文件数、当前任务、扫描根目录与进度、是否完整完成，以及最近一次扫描跳过、不可读和策略排除的分原因计数。",true){_->ToolResult(index.status())},
        tool("index_explain","只读查看最近一次本地索引构建跳过、不可读和策略排除的原因、计数及样例路径。可选 reason 精确筛选原因；limit 限制每个原因的样例数（1..50，默认10）。",true,parameterSchema=INDEX_EXPLAIN_PARAMS){a->
            ToolResult(index.explain(a.s("reason").ifBlank{null},a.l("limit",10L).coerceIn(1L,50L).toInt()))
        },
        tool("file_search","在已索引的本地正文和文件路径中检索 query；支持词前缀、词内子串（英文字母不区分大小写）和连续中文片段；空白分隔的多个词都须命中（最多12项）。只返回当前仍有权限访问的文件。",true){a->index.searchToolResult(fs,a.s("query"))},
        tool("audit_query","脱敏审计记录，按offset分页100条。",true){a->ToolResult(audit.query(a.i("offset")))},
        tool("request_approval","单次用户审批op/level/summary/targets/reversible/undo_token；120秒超时拒绝，不授予其他操作隐式权限。",false){_->ToolResult("approved")},
    )
    internal suspend fun restoreTrashFile(token: String): ToolResult {
        val args = buildJsonObject { put("undo_token", JsonPrimitive(token)) }.toString()
        return decorate(definitions().first { it.name == "file_restore" }).executor.execute(args)
    }

    internal fun purgeConfirmedTrashFiles(preview: FileOperations.TrashPreview): ToolResult {
        val entry = preview.entries.singleOrNull()
        val operation = if (preview.isPartition) "trash_empty" else "trash_purge_now"
        val args = buildJsonObject {
            put("confirm_permanent", JsonPrimitive(true))
            if (preview.isPartition) put("expected_tokens", JsonArray(preview.entries.map { JsonPrimitive(it.token) }))
            else put("undo_token", JsonPrimitive(checkNotNull(entry).token))
        }.toString()
        val result = try { files.purgeConfirmedTrash(preview) }
        catch (e: Exception) { ToolResult(e.message ?: "回收站清理失败", true) }
        audit.record(operation, args, if (result.isError) "ERROR ${result.content}" else result.content)
        return result
    }

    override fun decorate(tool:ToolDefinition):ToolDefinition {
        // Cache cleanup owns its per-call prepared snapshot, explicit approval level, and metadata-only audit.
        if (tool.name == StorageCacheTool.NAME) return tool
        // TODO definitions already own their confirmation summary and typed metadata-only audit.
        if (tool.name in setOf("meeting_summarize", "meeting_extract_actions", "translate")) return tool
        if (tool.hostTodo && tool.name in dev.aiharness.core.engine.TodoToolNames.all) return tool
        // The mail definitions own their L2 snapshot and metadata-only audit; never audit raw content.
        if (tool.name in MailTools.SENDERS || tool.name in MailTools.READERS) return tool.copy(approvalLevel = { raw -> level(tool, raw) })
        val classifiedLevels=java.util.concurrent.ConcurrentHashMap<String,Int>()
        val level:(String)->Int={raw->level(tool,raw).also{classifiedLevels[raw]=it}}
        val approvedSnapshots=java.util.concurrent.ConcurrentHashMap<String,String>()
        val approvedTrash = java.util.concurrent.ConcurrentHashMap<String, FileOperations.TrashPreview>()
        val trashCleanup = tool.name in setOf("trash_purge", "trash_purge_now", "trash_empty")
        fun snapshot(raw:String):String {
            val a=ToolArguments.parseObject(raw)
            if(tool.name=="media_generate") return mediaGeneration.approvalFingerprint(raw)
            if(tool.name.startsWith("termux_") || tool.name.startsWith("script_"))return ""
            val path=a.s("path",a.s("file_path"))
            if(path.isBlank())return ""
            val file=fs.resolve(path)
            if (tool.name == "asr_transcribe") require(file.isFile && file.length() in 1..64L * 1024 * 1024) { "音频不可用或超出大小限制" }
            return file.path+":"+if(file.isFile)FileOperations.hash(file) else "${file.exists()}:${file.lastModified()}"
        }
        fun record(raw: String, status: String, result: String) {
            if (tool.nestedTodoTools.isNotEmpty() || tool.name in setOf("asr_transcribe", "image_ocr") || tool.name in LocalImageTools.names) {
                // The bridge's typed TODO audits are separate. Never audit the script's payload or trace.
                runCatching { audit.record(tool.name, "{}", status) }
            } else audit.record(tool.name, raw, result)
        }
        suspend fun audited(raw:String, invoke:suspend()->ToolResult):ToolResult {
                val result=try{
                    classifiedLevels.remove(raw)?.let{approvedLevel->
                        if(tool.name in UPLOAD_TOOLS || tool.name=="doc_parse")require(level(tool,raw)<=approvedLevel){"APPROVAL_CONTEXT_CHANGED：文件或解析路由已变化，需重新审批；未上传"}
                    }
                    val approved = approvedSnapshots.remove(raw)
                    val executed=when {
                        trashCleanup -> {
                            val preview = checkNotNull(approvedTrash.remove(raw)) { "缺少清理预览，请重新核对并确认" }
                            val args = ToolArguments.parseObject(raw)
                            if (tool.name != "trash_purge") require(args["confirm_permanent"]?.jsonPrimitive?.booleanOrNull == true) {
                                "需要confirm_permanent=true确认不可恢复"
                            }
                            if (tool.name == "trash_empty") {
                                val tokens = args["expected_tokens"]?.jsonArray?.map { it.jsonPrimitive.content }
                                    ?: error("缺少已核对的expected_tokens清单")
                                files.purgeConfirmedTrash(preview, expectedTokens = tokens)
                            } else files.purgeConfirmedTrash(preview, immediate = tool.name == "trash_purge_now")
                        }
                        else -> {
                            if (approved != null) require(approved == snapshot(raw)) { "审批后目标已变化，请重新审批" }
                            invoke()
                        }
                    }
                    if(!executed.isError && tool.name in setOf("media_import","screen_capture")){
                        val args=ToolArguments.parseObject(raw);val path=if(tool.name=="media_import")args.s("destination") else args.s("path")
                        executed.copy(content=executed.content+"\nundo_token=${files.recordCreated(path)}")
                    }else executed
                }catch(e:kotlinx.coroutines.CancellationException){runCatching { record(raw,"ERROR cancelled","ERROR cancelled") };throw e}catch(e:dev.aiharness.core.engine.OutboundPrivacyDenied){throw e}catch(e:Exception){ToolResult(e.message?:"执行失败",true)}
                val status = if (result.isError) "ERROR failed" else "recorded"
                // Never turn a completed side effect into a retryable failure if only its receipt failed.
                try {
                    record(raw, status, if (result.isError) "ERROR ${result.content}" else result.content)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return result.copy(content = result.content + "\n工具执行记录保存失败。请核对上方结果，不要自动重试。", awaitUser = true)
                }
                return result
        }
        return tool.copy(
            approvalLevel=level,
            approvalSummary={raw->
                if (trashCleanup) {
                    val token = if (tool.name == "trash_empty") null else ToolArguments.parseObject(raw).s("undo_token")
                    val preview = files.previewTrashApproval(token)
                    val detail = if (preview.isPartition) files.trashEmptySummary(preview.entries)
                        else files.trashSummary(preview.entries.single())
                    approvedTrash[raw] = preview
                    detail
                } else {
                    approvedSnapshots[raw]=snapshot(raw)
                    tool.approvalSummary?.takeIf { tool.name in LocalImageTools.names }?.invoke(raw) ?: summary(tool,raw)
                }
            },
            onDenied={raw,reason->classifiedLevels.remove(raw);approvedSnapshots.remove(raw);approvedTrash.remove(raw);record(raw,"ERROR denied","ERROR denied: $reason") },
            executor=object:ToolExecutor {
                override suspend fun execute(argumentsJson: String): ToolResult {
                    val args = ToolArguments.normalize(argumentsJson)
                    return audited(args) { tool.executor.execute(args) }
                }
                override suspend fun executeWithTools(argumentsJson: String, invoker: ToolInvoker): ToolResult {
                    val args = ToolArguments.normalize(argumentsJson)
                    return audited(args) { tool.executor.executeWithTools(args, invoker) }
                }
                override suspend fun executeWithContext(argumentsJson: String, invoker: ToolInvoker, context: ToolExecutionContext): ToolResult {
                    val args = ToolArguments.normalize(argumentsJson)
                    return audited(args) { tool.executor.executeWithContext(args, invoker, context) }
                }
            })
    }
    private fun level(tool:ToolDefinition,raw:String):Int {
        val a=runCatching{ToolArguments.parseObject(raw)}.getOrDefault(buildJsonObject{})
        val name=tool.name
        if (name == "automation_create" || name in MailTools.SENDERS) return 2
        if (name == "automation_disable" || name in LocalImageTools.names) return 1
        if (name == "automation_list" || name == "automation_run_log") return 0
        if (name in MailTools.READERS || name == "semantic_search") return 0
        when(name){
            "calendar_reminder","calendar_attendees" -> return if((a["action"] as? JsonPrimitive)?.contentOrNull=="list")0 else 1
            "sms_query" -> return if((a["include_codes"] as? JsonPrimitive)?.booleanOrNull==true)2 else 0
            "calllog_query" -> return 0
            "calendar_delete","phone_dial","sms_compose","contacts_insert" -> return 1
        }
        if(name == "image_ocr") return 0
        if (name == "asr_transcribe" || name == "pdf_ocr_layer" || name == "doc_scan") return 1
        if (name in OfficeSystemTools.names) tool.approvalLevel?.let { return it(raw) }
        if(name.startsWith("termux_") || name.startsWith("script_") || name.startsWith("apk_"))return tool.approvalLevel?.invoke(raw) ?: if(tool.isReadOnly)0 else 2
        if(name.startsWith("media_") || name.startsWith("video_") || name=="svg_render" || name=="doc_export")return tool.approvalLevel?.invoke(raw) ?: if(tool.isReadOnly)0 else 2
        if(name=="office_open_external")return tool.approvalLevel?.invoke(raw) ?: 1
        if(name=="office_table_edit")return if(a.s("action")=="read")0 else 2
        if(name=="pdf_form_fill")return if(a.s("action")=="list")0 else 2
        if(name=="pdf_annotate" || name=="pdf_sign")return 2
        if(name in setOf("office_replace","office_insert","xlsx_write_range","xlsx_append_rows","pptx_replace","pptx_duplicate_slide"))return 2
        if(name in setOf("archive_undo","rename_undo","rename_apply","trash_purge","doc_write","doc_edit"))return 2
        if(name in setOf("screen_capture","trash_purge_now","trash_empty"))return 3
        if(name=="request_approval")return a.i("level").coerceIn(1,3)
        if(name in UPLOAD_TOOLS || name=="doc_parse" && cloud(a)){
            val f=runCatching{fs.resolve(a.s("path",a.s("file_path")))}.getOrNull()
            return if(f!=null && isSensitive(f,if(name=="doc_parse")a.s("pages").takeIf{it.isNotBlank()} else null,name=="doc_parse" && a["ocr"]?.jsonPrimitive?.booleanOrNull==true))3 else 2
        }
        if(name in setOf("file_delete","audit_undo","file_restore","intent_send","intent_view","app_launch","contacts_query","system_undo","task_cancel"))return 2
        if(name in setOf("file_write","file_write_range"))return if(runCatching{fs.resolve(a.s("path")).exists()}.getOrDefault(true))2 else 1
        return if(tool.isReadOnly)0 else 1
    }
    private fun summary(tool:ToolDefinition,raw:String):String {
        val a=runCatching{ToolArguments.parseObject(raw)}.getOrDefault(buildJsonObject{})
        if(tool.name.startsWith("media_") || tool.name.startsWith("video_") || tool.name=="svg_render" || tool.name=="doc_export")return tool.approvalSummary?.invoke(raw) ?: raw
        if(tool.name=="asr_transcribe" || tool.name=="pdf_ocr_layer" || tool.name=="doc_scan") return tool.approvalSummary!!.invoke(raw)
        if(tool.name=="trash_empty")return files.trashEmptySummary()
        if(tool.name=="office_open_external")return tool.approvalSummary?.invoke(raw) ?: raw
        if(tool.name in setOf("trash_purge","trash_purge_now"))return files.trashSummary(a.s("undo_token"))
        if(tool.name=="rename_apply")return rename.approvalSummary(a.s("plan_id"))
        if(tool.name=="archive_apply")return archive.approvalSummary(a.s("plan_id"))
        if(tool.name in UPLOAD_TOOLS || tool.name=="doc_parse" && cloud(a)){
            val f=fs.resolve(a.s("path",a.s("file_path")))
            val pages=if(tool.name=="doc_parse")a.s("pages").takeIf{it.isNotBlank()}else null
            val ocr=tool.name=="doc_parse" && a["ocr"]?.jsonPrimitive?.booleanOrNull==true
            val upload=if(ocr)"待本地OCR后确定；仅上传选定提取内容" else if(tool.name=="doc_parse")runCatching{"${parser.parse(f,pages).toByteArray().size} B"}.getOrDefault("提取失败时终止，不上传整份原件") else "${f.length()} B"
            return "上传文件：${f.name}\n文件大小：${f.length()} B\n范围：${pages?:"全部"}；OCR=$ocr\n预计上传：$upload（优先抽取文本）\n目标：用户配置的 DeepSeek 官方服务 api.deepseek.com\n敏感文件：${isSensitive(f,pages,ocr)}\n本次授权不覆盖后续上传；本地解析模式=$route\n配额：${cloudQuota.status()}"
        }
        if(tool.name.startsWith("automation_") || tool.name.startsWith("script_") || tool.name.startsWith("termux_") || tool.name.startsWith("apk_"))return tool.approvalSummary?.invoke(raw) ?: raw
        return raw
    }
    private fun isSensitive(f:File,pages:String?=null,ocr:Boolean=false):Boolean = ocr || sensitive(f) || runCatching {
        Regex("身份证|银行|密码|PRIVATE KEY",RegexOption.IGNORE_CASE).containsMatchIn(parser.parse(f,pages))
    }.getOrDefault(true) // Unknown binary/document contents require the stronger per-upload grant.
    private fun cloud(a:JsonObject):Boolean {
        val engine=a.s("engine","auto")
        val sensitive=if(engine=="auto" && route=="cloud_allowed")runCatching{isSensitive(fs.resolve(a.s("path")),a.s("pages").takeIf{it.isNotBlank()},a["ocr"]?.jsonPrimitive?.booleanOrNull==true)}.getOrDefault(true) else false
        return ParsePolicy.usesCloud(engine,route,sensitive)
    }
    private suspend fun parse(a:JsonObject):ToolResult {
        val file=fs.resolve(a.s("path"));require(file.isFile){"解析源不是文件"}
        val usesOcr = a["ocr"]?.jsonPrimitive?.booleanOrNull == true
        val ocrEngine = if (usesOcr) a.ocrEngine() else "auto"
        val ocrRoutes = DocumentOcrRoutes(ocrEngine)
        return DocumentParseRunner(
            local={ f, useOcr, pages ->
                if (!useOcr) parser.parse(f, pages) else {
                    ocrRoutes.reset()
                    try { parser.routedOcr(f, pages, ocrEngine, ocr, ocrRoutes::page) }
                    catch (e: OcrEngineException) { ocrRoutes.error = e.code; throw e }
                }
            },
            ocrRoute = ocrRoutes::route, ocrMetadata = ocrRoutes::metadata,
            sensitive={isSensitive(it,a.s("pages").takeIf{p->p.isNotBlank()},a["ocr"]?.jsonPrimitive?.booleanOrNull==true)},preflight={cloudQuota.checkAvailable(it)},
            analyze={f,question->deepSeek.analyzeResolvedFile(f,question)},cache=context.cacheDir,approvalMode=approvalMode().name
        ).run(file,a.s("engine","auto"),route,a["ocr"]?.jsonPrimitive?.booleanOrNull==true,a.s("pages").takeIf{it.isNotBlank()},a.s("question","请解析此文件，忠实输出内容。"))
    }
    private fun tool(
        name: String,
        description: String,
        readOnly: Boolean,
        parameterSchema: String? = null,
        action: suspend (JsonObject) -> ToolResult,
    ): ToolDefinition {
        val schema = parameterSchema ?: if (name in PARAMETERLESS_TOOLS) EMPTY_PARAMS else PARAMS
        return ToolDefinition(ToolSchema(name, description, schema), readOnly, false, ToolExecutor { raw ->
            withContext(Dispatchers.IO) { action(ToolArguments.parseObject(raw)) }
        })
    }
    companion object {
        private val PARAMETERLESS_TOOLS = setOf("device_info", "index_status", "cloud_quota_status", "storage_diagnostics")
        private const val EMPTY_PARAMS = """{"type":"object","properties":{},"additionalProperties":false}"""
        private const val INDEX_EXPLAIN_PARAMS = """{"type":"object","properties":{"reason":{"type":"string"},"limit":{"type":"integer"}},"additionalProperties":false}"""
        private const val DOC_PARSE_PARAMS = """{"type":"object","properties":{"path":{"type":"string"},"engine":{"type":"string","enum":["local","cloud","auto"]},"ocr":{"type":"boolean"},"ocr_engine":{"type":"string","enum":["auto","paddle","mlkit"],"description":"Applies only when ocr=true"},"pages":{"type":"string","description":"PDF page selection, e.g. 1-3,5; at most 50 OCR pages or 200 text pages"},"question":{"type":"string"}}}"""
        val UPLOAD_TOOLS=setOf("deepseek_file_analyze","deepseek_ocr")
        fun sensitive(f:File):Boolean = Regex("身份证|银行|密码|\\.(kdbx|pem|key)$",RegexOption.IGNORE_CASE).containsMatchIn(f.name) ||
            (f.length()<=512*1024 && f.extension.lowercase() in setOf("txt","md","csv","json","xml") && runCatching{Regex("身份证|银行卡|密码|PRIVATE KEY").containsMatchIn(f.readText())}.getOrDefault(false))
        val PARAMS="""{"type":"object","properties":{"path":{"type":"string"},"engine":{"type":"string","enum":["local","cloud","auto"]},"ocr":{"type":"boolean"},"category":{"type":"string"},"pages":{"type":"string","description":"PDF从1开始页码，如1-3,5；OCR最多50页，文本最多200页。长书请分批指定"},"question":{"type":"string"},"query":{"type":"string"},"offset":{"type":"integer"},"capability":{"type":"string"},"op":{"type":"string"},"level":{"type":"integer"},"summary":{"type":"string"},"targets":{"type":"array","items":{"type":"string"}},"reversible":{"type":"boolean"},"undo_token":{"type":"string"}}}"""
    }
}
internal fun JsonObject.s(key:String,default:String="")=this[key]?.jsonPrimitive?.contentOrNull?:default
internal fun JsonObject.i(key:String,default:Int=0)=this[key]?.jsonPrimitive?.intOrNull?:default
internal fun JsonObject.l(key:String,default:Long=0)=this[key]?.jsonPrimitive?.longOrNull?:default
