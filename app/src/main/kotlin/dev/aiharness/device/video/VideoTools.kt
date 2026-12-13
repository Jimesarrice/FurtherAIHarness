package dev.aiharness.device.video

import dev.aiharness.agent.ToolDefinition
import dev.aiharness.agent.ToolExecutor
import dev.aiharness.agent.ToolResult
import dev.aiharness.agent.ToolExecutionContext
import dev.aiharness.agent.ToolInvoker
import kotlinx.coroutines.flow.first
import dev.aiharness.core.engine.ToolSchema
import dev.aiharness.device.AppSpeechSynthesisService
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Singleton
class VideoTools @Inject constructor(private val store:VideoProjectStore,private val studio:VideoStudio,private val graphics:VideoGraphics,private val inspector:VideoInspector,
    private val consent:VideoChatConsent,private val interaction:VideoChatInteraction,private val settings:dev.aiharness.core.data.settings.SettingsStore,
    private val providers: dev.aiharness.core.data.repo.ProviderRepository,
    private val speech: AppSpeechSynthesisService,
) {
    private fun define(name:String,description:String,parameters:String,read:Boolean=false,level:Int=2,action:suspend(JsonObject)->JsonElement)=
        contextual(name,description,parameters,read,level){args,_->action(args)}
    private fun contextual(name:String,description:String,parameters:String,read:Boolean=false,level:Int=0,action:suspend(JsonObject,ToolExecutionContext)->JsonElement)=ToolDefinition(
        schema=ToolSchema(name,description,parameters),isReadOnly=read,isConcurrencySafe=false,
        executor=object:ToolExecutor{
            private suspend fun run(raw:String,context:ToolExecutionContext)=withContext(Dispatchers.IO){
                val args = dev.aiharness.core.engine.ToolArguments.parseObject(raw)
                val result=consent.observe(name,args,action(args,context),context)
                ToolResult(result.toString(),media=previewMedia(name,result))
            }
            override suspend fun execute(argumentsJson:String)=run(argumentsJson,ToolExecutionContext())
            override suspend fun executeWithContext(argumentsJson:String,invoker:ToolInvoker,context:ToolExecutionContext)=run(argumentsJson,context)
        },approvalLevel={level},approvalSummary={"$description\n$it"},
    )
    val definitions=listOf(
        contextual("video_project_create","在用户配置的Project目录创建独立端侧视频工程。title为用户指定名或概括上下文主题的简洁标题，无法判定可省略，由宿主按需求命名或沿用分配的工程ID。默认1920×1080、60fps。", """{"type":"object","properties":{"title":{"type":"string","maxLength":160},"request":{"type":"string"},"width":{"type":"integer"},"height":{"type":"integer"},"fps":{"type":"integer"}},"required":["request"],"additionalProperties":false}""",level=2){args,context->
            snapshot(store.create(args.text("title"),args.text("request"),VideoFormat(args.number("width",1920).toInt(),args.number("height",1080).toInt(),args.number("fps",60).toInt()),context.sessionTitle,context.userText))
        },
        define("video_project","列出或读取视频工程及真实时间线；include_code返回当前scene.js和渲染接口说明。返回scriptDigest与revision；用户可在本对话确认文案，由video_script_confirm核验真实用户回复；无需切换页面。", """{"type":"object","properties":{"project":{"type":"string"},"include_code":{"type":"boolean"}},"additionalProperties":false}""",true,0){a->
            if(a.text("project").isBlank())JsonArray(store.list().map(::snapshot))else store.use(a.text("project")){
                buildJsonObject{snapshot(project()).forEach{(k,v)->put(k,v)};put("timeline",load());if(a.flag("include_code")){put("code",file("code/scene.js").readText().take(150000));put("render_api",API)};studio.job.value?.takeIf{it.project==id}?.let{put("job",it.json())}}
            }
        },
        define("video_script_write","保存AI辅助编写的逐句文案，等待用户确认；不会合成音频。传入完整句子数组，修改文案会使旧确认与音轨时间线失效，已有文件保留。", """{"type":"object","properties":{"project":{"type":"string"},"sentences":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":300}},"required":["project","sentences"],"additionalProperties":false}"""){a->snapshot(store.script(a.text("project"),a.getValue("sentences").jsonArray.map{it.jsonPrimitive.content}))},
        define("video_code_write","将Canvas 2D/WebGL画面代码保存为工程code/scene.js。必须声明async function renderFrame(stage)，按stage.frame/time和句子startUs/endUs逐帧绘制。先合并音轨并读取video_project(include_code=true)，再按真实时长编写。可用WebGL子画布并drawImage合成到stage.ctx；禁用外网依赖。", """{"type":"object","properties":{"project":{"type":"string"},"source":{"type":"string"}},"required":["project","source"],"additionalProperties":false}"""){a->snapshot(store.saveCode(a.text("project"),a.text("source")))},
        define("video_narrate","用户确认文案后，按设置中本地或云端TTS逐句生成配音。空sentence合成缺少音频的所有句子；返回后台任务，用video_task查询。可用video_audio_record在本对话录音，或video_audio_import导入代替TTS；上次请求未知时使用video_narrate_retry并取得真实用户授权，不盲目重提云端调用。", """{"type":"object","properties":{"project":{"type":"string"},"sentence":{"type":"string"}},"required":["project"],"additionalProperties":false}""",false,3){a->studio.narrate(a.text("project"),a.text("sentence").ifBlank{null}).json()},
        define("video_sfx_write","保存可选的代码合成音效配方（audio/sfx/sfx.json）；不联网、不计费、不改变句子时长。sentence 使用工程句子 ID（如 s1），offset_ms 可正可负；或用 at_ms 指定绝对时间。保存后必须重新运行 video_audio_merge；传空 sounds 和 triggers 清除音效。",SFX_WRITE){a->
            studio.whileIdle { store.saveSfx(a.text("project"),a.getValue("recipe").jsonObject) }
        },
        define("video_audio_merge","将每句现有配音标准化并合成完整48kHz音轨，有音效配方时一并混音。建立精确句子时间线，编码AAC并测量编码预延迟。需先确保各句配音齐备。返回后台任务，成功后用video_project读取durationUs和startUs/endUs再制作画面。",PROJECT){a->studio.merge(a.text("project")).json()},
        define("video_frames","使用与导出相同的Canvas/WebGL代码渲染指定帧为PNG；默认开头、中间、末帧。frames为从0开始的帧号，最多24张。完成后必须用view_image实际查看结果、检查字幕和构图，修改代码可重渲染。", """{"type":"object","properties":{"project":{"type":"string"},"frames":{"type":"array","items":{"type":"integer","minimum":0},"maxItems":24}},"required":["project"],"additionalProperties":false}"""){a->studio.frames(a.text("project"),a["frames"]?.jsonArray?.map{it.jsonPrimitive.int}).json()},
        define("video_render","根据已合并的音轨时间线，以工程尺寸和帧率逐帧编码并封装H264/AAC MP4。返回后台任务，video_task完成后才能报告成功。默认1080p60，不静默降规格。成片完成后必须询问用户是否删除中间产物；未选择时保留所有文件。",PROJECT){a->studio.export(a.text("project")).json()},
        define("video_task","查询或最多等待20秒的视频/配音后台任务；cancel只取消指定当前任务，已有工程和音频保留。SUCCEEDED的files为真实路径；渲染成功后仍需video_review抽帧核查并询问用户清理意见。", """{"type":"object","properties":{"id":{"type":"string"},"wait_seconds":{"type":"integer","minimum":0,"maximum":20},"cancel":{"type":"boolean"}},"additionalProperties":false}""",false,0){a->
            val id=a.text("id");if(a.flag("cancel")){require(id.isNotBlank() && studio.job.value?.id==id);studio.cancel()}
            repeat(a.number("wait_seconds").coerceIn(0,20).toInt()){if(studio.status(id)?.status=="RUNNING")delay(1000)}
            studio.status(id)?.json()?:buildJsonObject{put("status","UNKNOWN_OR_INTERRUPTED");put("message","任务不在当前进程中；读取video_project检查已保存文件，不自动重提合成")}
        },
        define("video_review","检查真实成片的音视频轨道、尺寸、帧数与逐帧时钟，并在给定毫秒时间点从MP4解码抽帧为PNG，默认3帧。用view_image查看返回路径，确认画面内容；不能只凭渲染成功声称内容验收通过。", """{"type":"object","properties":{"project":{"type":"string"},"times_ms":{"type":"array","items":{"type":"integer","minimum":0},"maxItems":12}},"required":["project"],"additionalProperties":false}"""){a->inspector.inspect(a.text("project"),a["times_ms"]?.jsonArray?.map{it.jsonPrimitive.long})},
        define("svg_render","在指定视频工程graphics目录保存SVG源码并渲染为PNG或GIF。svg为单张SVG；svg_frames为动画的静态SVG逐帧列表，配delay_ms生成循环GIF。不会静默忽略SMIL动画，需将动画采样为静态帧。返回真实图片路径，可用view_image检查。", """{"type":"object","properties":{"project":{"type":"string"},"svg":{"type":"string"},"svg_frames":{"type":"array","items":{"type":"string"},"maxItems":120},"format":{"type":"string","enum":["png","gif"]},"width":{"type":"integer"},"height":{"type":"integer"},"delay_ms":{"type":"integer"}},"required":["project"],"additionalProperties":false}"""){a->
            val frames=a["svg_frames"]?.jsonArray?.map{it.jsonPrimitive.content}?:listOf(a.text("svg"))
            val files=graphics.render(a.text("project"),frames,a.text("format","png"),a.number("width",1024).toInt(),a.number("height",1024).toInt(),a.number("delay_ms",100).toInt())
            buildJsonObject{put("files",JsonArray(files.map{JsonPrimitive(it.path)}));put("frames",frames.size)}
        },
        define("video_cleanup_preview","列出成片完成后可删除的中间产物，返回cleanup_digest；在本对话询问是否清理，用户选择后调用video_cleanup，无需切换视频页面。源码、文案、原始配音、完整音轨和成片保留。",PROJECT,true,0){a->store.use(a.text("project")){buildJsonObject{put("question","成片已完成，是否删除生成的中间产物？未选择时全部保留。");put("cleanupPending",project().cleanupPending);put("cleanup_digest",cleanupDigest());put("files",JsonArray(intermediates().map{JsonPrimitive(it.path)}));put("bytes",intermediates().sumOf{it.length()})}}},
        define("video_script_review","读取并在本对话展示当前完整逐句文案，返回版本与摘要，等待用户回复确认；日常video_project或video_script_write也会提供确认凭据。",PROJECT,true,0){a->snapshot(store.get(a.text("project")))},
        contextual("video_script_confirm","用户在本对话确认文案后调用。必须传读取所得revision与script_digest。执行层核验真实用户回复及本会话上轮展示的具体版本；无法自然语言核验时弹出对话内原生确认卡片。模型不能自行填user_confirmed替代用户。",SCRIPT_CONFIRM){a,c->snapshot(consent.confirmScript(a,c))},
        contextual("video_cleanup","成片完成后，在本对话依据真实用户选择保留或删除中间产物。先video_cleanup_preview读取cleanup_digest；变更清单需重新确认。delete只删除生成中间产物，keep保留全部；不删除源码、原始音频、完整音轨或成片。", """{"type":"object","properties":{"project":{"type":"string"},"decision":{"type":"string","enum":["keep","delete"]},"cleanup_digest":{"type":"string"},"allow_dialog":{"type":"boolean"}},"required":["project","decision","cleanup_digest"],"additionalProperties":false}"""){a,c->snapshot(consent.cleanup(a,c))},
        contextual("video_narrate_retry","用户明确要求重试未知回执或重新生成某句配音时调用，可能再次计费。传当前revision、script_digest与sentence。执行层核验用户对话或在本对话显示确认卡片；原音频保留。返回后台任务，用video_task等候。", """{"type":"object","properties":{"project":{"type":"string"},"sentence":{"type":"string"},"revision":{"type":"integer"},"script_digest":{"type":"string"},"allow_dialog":{"type":"boolean"}},"required":["project","sentence","revision","script_digest"],"additionalProperties":false}"""){a,c->consent.retry(a,c,studio).json()},
        contextual("video_audio_record","在本对话显示指定句子的原生录音控件，用户点击开始才请求麦克风并录音，停止后保存到工程并导入该句；不跳转视频页面。取消不触发配音，返回导入任务后用video_task查询。",SENTENCE){a,c->val p=store.get(a.text("project"));check(p.confirmed){"SCRIPT_CONFIRMATION_REQUIRED"};interaction.media(c,"record",p,a.text("sentence"))},
        contextual("video_audio_import","为指定句导入音频。path为视频工程内相对路径；不传path则在当前对话打开系统文件选择器，由用户选音频，原文件保留。返回后台任务，用video_task查询。", """{"type":"object","properties":{"project":{"type":"string"},"sentence":{"type":"string"},"path":{"type":"string"}},"required":["project","sentence"],"additionalProperties":false}"""){a,c->val p=store.get(a.text("project"));check(p.confirmed){"SCRIPT_CONFIRMATION_REQUIRED"};if(a.text("path").isBlank())interaction.media(c,"import",p,a.text("sentence"))else studio.importProjectAudio(p.id,a.text("sentence"),a.text("path"),p.revision,p.scriptDigest).json()},
        define(
            "video_voice_settings",
            "只读查询配音引擎、已配置的供应商和音色。不需要参数，也可传 op=get。修改请使用 video_voice_configure。",
            """{"type":"object","properties":{"op":{"type":"string","enum":["get"]}},"additionalProperties":false}""",
            read = true,
            level = 0,
        ) { args ->
            require(args.isEmpty() || args == buildJsonObject { put("op", "get") }) {
                "video_voice_settings 只接受空对象或 op=get。修改设置请使用 video_voice_configure。"
            }
            voiceSettings()
        },
        define(
            "video_voice_configure",
            "原子修改配音设置，至少提供一项。backend 选择 online 或 qwen3-local，local_voice 为本地音色 ID，cloud_model 和 cloud_voice 为已有云端服务选项，provider_id 为已有供应商 ID，空字符串选择自动模式。需要审批。",
            VOICE_CONFIGURE,
            level = 2,
        ) { args ->
            val fields = voiceChanges(args)
            val all = providers.observeProviders().first()
            val providerId = fields["provider_id"]
            require(providerId.isNullOrEmpty() || all.any { it.id == providerId }) {
                "供应商不存在，请先在设置中配置供应商。"
            }
            studio.whileIdle {
                settings.configureTts(
                    backend = fields["backend"],
                    localVoice = fields["local_voice"],
                    cloudVoice = fields["cloud_voice"],
                    cloudModel = fields["cloud_model"],
                    providerId = providerId,
                )
            }
            voiceSettings()
        },
    )
    suspend fun voiceSettings(): JsonObject = withContext(Dispatchers.IO) {
        val selected = settings.settings.first()
        val all = providers.observeProviders().first()
        val local = selected.ttsBackend == "qwen3-local"
        val route = speech.route(selected, providers = all)
        val state = when {
            route != null -> "configured"
            local || !selected.ttsBackendExplicit -> "local_model_required"
            selected.audioProviderId.isBlank() -> "online_provider_required"
            else -> "selected_provider_unavailable"
        }
        buildJsonObject {
            put("backend", selected.ttsBackend)
            put("backend_explicit", selected.ttsBackendExplicit)
            put("local_voice", selected.qwenTtsVoice)
            put("cloud_voice", selected.ttsVoice)
            put("cloud_model", selected.ttsModel)
            put("provider_id", selected.audioProviderId)
            put("provider_selection", if (local) "local" else if (selected.audioProviderId.isBlank()) "automatic" else "manual")
            when (route) {
                is AppSpeechSynthesisService.Route.Local -> {
                    put("effective_backend", "qwen3-local")
                    put("selection_source", if (route.fallback) "local_fallback" else "local")
                }
                is AppSpeechSynthesisService.Route.Online -> {
                    put("effective_backend", "online")
                    put("effective_provider_id", route.target.provider.id)
                    put("selection_source", route.target.source)
                }
                null -> Unit
            }
            put("available", route != null)
            put("configuration_state", state)
            when (state) {
                "local_model_required" -> put("setup_hint", "在语音与播报中下载所选音色的 Qwen3-TTS 模型。")
                "online_provider_required", "selected_provider_unavailable" ->
                    put("setup_hint", "在语音与播报中选择已配置且支持语音的供应商，也可以选择端侧 Qwen3-TTS。")
            }
            put("local_voices", buildJsonArray {
                dev.aiharness.core.engine.Qwen3TtsVoices.all.forEach { voice ->
                    add(buildJsonObject { put("id", voice.id); put("label", voice.label); put("description", voice.description) })
                }
            })
            put("providers", buildJsonArray {
                all.forEach { provider -> add(buildJsonObject { put("id", provider.id); put("name", provider.name) }) }
            })
        }
    }

    private fun voiceChanges(args: JsonObject): Map<String, String> {
        require(args.isNotEmpty() && args.keys.all { it in VOICE_FIELDS }) { "请提供至少一项有效的配音设置。" }
        return args.mapValues { (name, value) ->
            require(value is JsonPrimitive && value.isString) { "配音设置 $name 必须是字符串。" }
            value.content.trim()
        }
    }

    private fun previewMedia(name:String,result:JsonElement):List<dev.aiharness.core.engine.ChatMedia>{
        val record=result as? JsonObject ?: return emptyList()
        val paths=when(name){
            "video_task" -> if(record.text("status")=="SUCCEEDED" && record.text("operation") in setOf("RENDERING_VIDEO","RENDERING_FRAMES"))
                record["files"]?.jsonArray.orEmpty().map{it.jsonPrimitive.content} else emptyList()
            "video_review" -> listOf(record.text("path"))
            "svg_render" -> record["files"]?.jsonArray.orEmpty().map{it.jsonPrimitive.content}.filterNot{it.endsWith(".svg",true)}
            else -> emptyList()
        }
        return paths.take(24).mapNotNull{path->
            val file=java.io.File(path)
            val mime=dev.aiharness.core.engine.ChatMedia.mimeForName(file.name)
            if(mime!=null && file.isAbsolute && file.isFile && file.length()>0 && file.absoluteFile==file.canonicalFile)
                dev.aiharness.core.engine.ChatMedia(file.path,mime) else null
        }
    }
    private fun snapshot(p:VideoProject)=buildJsonObject{put("id",p.id);put("title",p.title);put("request",p.request);put("path",p.path);put("format",p.format.json());put("revision",p.revision);put("scriptDigest",p.scriptDigest);put("scriptConfirmed",p.confirmed);put("phase",p.phase);put("durationUs",p.durationUs);put("sentences",JsonArray(p.sentences.map{it.json()}));put("output",p.output);put("cleanupPending",p.cleanupPending)}
    companion object {
        private val SFX_WRITE = """{
            "type":"object","required":["project","recipe"],"additionalProperties":false,"properties":{
                "project":{"type":"string"},"recipe":{
                    "type":"object","required":["sounds","triggers"],"additionalProperties":false,"properties":{
                        "gain_db":{"type":"number","minimum":-48,"maximum":12,"default":-6},"seed":{"type":"integer"},
                        "sounds":{"type":"array","maxItems":32,"items":{
                            "type":"object","required":["id","layers"],"additionalProperties":false,"properties":{
                                "id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,48}$"},"layers":{"type":"array","minItems":1,"maxItems":4,"items":{
                                    "type":"object","required":["waveform"],"additionalProperties":false,"properties":{
                                        "waveform":{"type":"string","enum":["sine","square","saw","triangle","white_noise","pink_noise"]},
                                        "duration_ms":{"type":"integer","minimum":1,"maximum":8000,"default":250},
                                        "frequency_hz":{"type":"number","minimum":1,"maximum":20000,"default":440},
                                        "end_frequency_hz":{"type":"number","minimum":1,"maximum":20000,"description":"指数扫频的终点频率；省略时频率固定"},
                                        "attack_ms":{"type":"integer","minimum":0},"decay_ms":{"type":"integer","minimum":0},"sustain":{"type":"number","minimum":0,"maximum":1},"release_ms":{"type":"integer","minimum":0},
                                        "gain_db":{"type":"number","minimum":-48,"maximum":12,"default":-6},"seed":{"type":"integer"},
                                        "low_pass_hz":{"type":"number","minimum":1,"maximum":20000},"high_pass_hz":{"type":"number","minimum":1,"maximum":20000}
                                    }
                                }}
                            }
                        }},
                        "triggers":{"type":"array","maxItems":400,"items":{
                            "type":"object","required":["sound"],"additionalProperties":false,"properties":{
                                "sound":{"type":"string"},"sentence":{"type":"string"},"offset_ms":{"type":"integer"},"at_ms":{"type":"integer","minimum":0}
                            }
                        }}
                    }
                }
            }
        }""".trimIndent()
        private val VOICE_FIELDS = setOf("backend", "local_voice", "cloud_voice", "cloud_model", "provider_id")
        private const val VOICE_CONFIGURE = """{"type":"object","properties":{"backend":{"type":"string","enum":["online","qwen3-local"]},"local_voice":{"type":"string"},"cloud_voice":{"type":"string"},"cloud_model":{"type":"string"},"provider_id":{"type":"string"}},"minProperties":1,"additionalProperties":false}"""
        const val SENTENCE="""{"type":"object","properties":{"project":{"type":"string"},"sentence":{"type":"string"}},"required":["project","sentence"],"additionalProperties":false}"""
        const val SCRIPT_CONFIRM="""{"type":"object","properties":{"project":{"type":"string"},"revision":{"type":"integer"},"script_digest":{"type":"string"},"allow_dialog":{"type":"boolean"}},"required":["project","revision","script_digest"],"additionalProperties":false}"""
        const val PROJECT="""{"type":"object","properties":{"project":{"type":"string"}},"required":["project"],"additionalProperties":false}"""
        const val API="renderFrame(stage)异步按帧完整绘制。stage含canvas、ctx(2D)、glCanvas(WebGL子画布)、width/height、fps、frame、time秒、duration秒、segments[{id,text,startUs,endUs}]、loadImage(工程相对路径)。使用ctx.drawImage(glCanvas,0,0)把WebGL合成到输出；WebGL使用preserveDrawingBuffer:true。所有动画依赖time/frame，不能依赖墙钟或requestAnimationFrame。图片位于工程内部，外部网络请求被阻止。"
    }
}
