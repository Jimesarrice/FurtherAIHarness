package dev.aiharness.ui.settings

import dev.aiharness.BuildConfig
import dev.aiharness.R as AppR
import dev.aiharness.core.ui.R
import dev.aiharness.navigation.CONTEXT_PROBE_CHOICE
import dev.aiharness.navigation.DIAGNOSTICS_CATEGORY
import dev.aiharness.core.ui.components.SettingsIcon
import dev.aiharness.device.SpeechAssets.ModelPack
import dev.aiharness.device.image.LocalImagePack

internal enum class SettingsVisibility {
    ALL, SIDELOAD, DEEPSEEK, DEBUG, DEBUG_SIDELOAD;

    fun allows(sideload: Boolean, deepSeekConfigured: Boolean, debug: Boolean = BuildConfig.DEBUG): Boolean = when (this) {
        ALL -> true
        SIDELOAD -> sideload
        DEEPSEEK -> deepSeekConfigured
        DEBUG -> debug
        DEBUG_SIDELOAD -> debug && sideload
    }
}

internal data class SettingsCategory(
    val id: String,
    val title: Int,
    val icon: SettingsIcon,
    val route: String = "settings/$id",
    val visibility: SettingsVisibility = SettingsVisibility.ALL,
)

internal data class SettingsGroup(val id: String, val title: Int, val categories: List<SettingsCategory>)

internal data class SettingsItem(
    val id: String,
    val categoryId: String,
    val title: String,
    val titleRes: Int?,
    val keywords: List<String>,
    val visibility: SettingsVisibility,
    val locationNoteRes: Int? = null,
    val downloadTarget: String? = null,
)

/** User-facing inventory; resource lookup is supplied by the caller, not an Android dependency. */
internal object SettingsIndex {
    val setup = SettingsCategory("setup", R.string.settings_p1_setup, SettingsIcon.Setup)
    private val providers = SettingsCategory("providers", R.string.settings_p1_providers, SettingsIcon.Cloud, "providers")
    private val assistants = SettingsCategory("assistants", R.string.nav_assistants, SettingsIcon.Assistant, "assistants")
    val groups = listOf(
        SettingsGroup("models", R.string.settings_group_ai_services, listOf(
            providers,
            SettingsCategory("local-models", R.string.s7_model_downloads, SettingsIcon.Download, MODEL_DOWNLOADS_ROUTE),
            assistants,
            SettingsCategory("deepseek", R.string.settings_group_deepseek_tools, SettingsIcon.Network, visibility = SettingsVisibility.DEEPSEEK),
        )),
        SettingsGroup("conversation", R.string.settings_group_chat_media, listOf(
            SettingsCategory("chat", R.string.settings_p1_chat, SettingsIcon.Chat),
            SettingsCategory("voice", R.string.settings_p1_voice, SettingsIcon.Mic),
            SettingsCategory("media", R.string.settings_p1_media, SettingsIcon.Media),
            SettingsCategory("local-image", R.string.local_image_title, SettingsIcon.Image),
            SettingsCategory("advanced", R.string.settings_modes_and_tools, SettingsIcon.Prompt),
        )),
        SettingsGroup("general", R.string.settings_group_display_language, listOf(
            SettingsCategory("appearance", R.string.settings_p1_appearance, SettingsIcon.Appearance),
        )),
        SettingsGroup("office", R.string.settings_group_productivity, listOf(
            SettingsCategory("interpret", R.string.interpret_title, SettingsIcon.Interpret),
            SettingsCategory("automation", R.string.automation_settings, SettingsIcon.Clock, "automation"),
            SettingsCategory("ocr", R.string.settings_ocr_title, SettingsIcon.Scan),
        )),
        SettingsGroup("privacy", R.string.settings_p1_group_privacy, listOf(
            SettingsCategory("privacy", R.string.s7_privacy_title, SettingsIcon.Shield),
            SettingsCategory("permissions", R.string.settings_p1_permissions, SettingsIcon.Key),
            SettingsCategory("tools", R.string.settings_p1_tools, SettingsIcon.Tools),
        )),
        SettingsGroup("files", R.string.settings_group_files_storage, listOf(
            SettingsCategory("storage", R.string.settings_p1_storage, SettingsIcon.Folder),
            SettingsCategory("storage-space", R.string.s7_storage_space_title, SettingsIcon.Storage, STORAGE_SPACE_ROUTE),
            SettingsCategory("trash", R.string.s7_trash_title, SettingsIcon.Trash, UNIFIED_TRASH_ROUTE),
        )),
        SettingsGroup("advanced", R.string.settings_group_developer, listOf(
            SettingsCategory("development", R.string.settings_p1_development, SettingsIcon.Code),
            SettingsCategory(DIAGNOSTICS_CATEGORY, R.string.settings_p1_diagnostics, SettingsIcon.Diagnostics, visibility = SettingsVisibility.DEBUG),
        )),
        SettingsGroup("about", R.string.settings_about_group, listOf(
            SettingsCategory("about", R.string.settings_p1_about, SettingsIcon.Info),
        )),
    )
    private val localChat = SettingsCategory("local-chat", R.string.s7_local_chat_settings, SettingsIcon.Storage, "settings/local-models")
    private val categories = (listOf(setup, localChat) + groups.flatMap { it.categories }).associateBy { it.id }
    val aliases = mapOf("models" to "local-models", "model-downloads" to "local-models", "cloud" to "privacy", "search" to "privacy")

    fun category(id: String?): SettingsCategory? = id?.let { categories[aliases[it] ?: it] }

    fun iconFor(item: SettingsItem): SettingsIcon = when (item.id) {
        "provider-parameters", "approval-mode", "online-thinking" -> SettingsIcon.Sliders
        "theme" -> SettingsIcon.Appearance
        "dynamic-color" -> SettingsIcon.Palette
        "liquid-glass" -> SettingsIcon.Glass
        "language" -> SettingsIcon.Interpret
        "reduce-motion" -> SettingsIcon.Motion
        "run-glow", "glow-intensity", "home-glow" -> SettingsIcon.Spark
        "chat-pet", "default-assistant" -> SettingsIcon.Assistant
        "standard-tools", "minimal-tools", "geek-tools", "mcp-disabled" -> SettingsIcon.Tools
        "geek-skills", "custom-skills" -> SettingsIcon.Setup
        "mcp-config", "search-endpoint" -> SettingsIcon.Link
        "mcp-test", "probe-run", "probe-model" -> SettingsIcon.Diagnostics
        "search-mode", "search-provider", "semantic-index" -> SettingsIcon.Search
        "search-key", "media-key" -> SettingsIcon.Key
        "notifications", "notification-access", "notification-allowlist" -> SettingsIcon.Bell
        "calendar" -> SettingsIcon.Calendar
        "location", "media_location" -> SettingsIcon.Location
        "contacts", "author" -> SettingsIcon.Person
        "agreement", "files", "project", "project-license" -> SettingsIcon.File
        "delete-chat", "trash-auto" -> SettingsIcon.Trash
        "local-content" -> SettingsIcon.Shield
        "tts-backend", "cloud-dictation", "meeting-asr" -> SettingsIcon.Mic
        "interpret-route" -> SettingsIcon.Interpret
        "media-enabled" -> SettingsIcon.Media
        else -> categories.getValue(item.categoryId).icon
    }

    fun routeFor(item: SettingsItem): String =
        item.downloadTarget?.let(::modelDownloadsRoute) ?: categories.getValue(item.categoryId).route

    val items = buildList {
        fun item(
            category: String,
            id: String,
            title: String,
            terms: String = "",
            titleRes: Int? = null,
            visibility: SettingsVisibility = SettingsVisibility.ALL,
            locationNoteRes: Int? = null,
            downloadTarget: String? = null,
        ) = add(SettingsItem(id, category, title, titleRes, terms.split('|').filter(String::isNotBlank), visibility, locationNoteRes, downloadTarget))

        item("setup", "setup-checklist", "开始使用", "setup|checklist", R.string.settings_p1_setup)
        item("providers", "provider-config", "在线供应商", "provider|API|endpoint|key|在线模型|供应商密钥|新增供应商", R.string.settings_p1_providers)
        item("providers", "provider-parameters", "供应商生成参数",
            "provider settings|generation parameters|generation options|供应商参数|模型参数|采样|温度|temperature|top_p|top p|top_k|top k|输出上限|max output|max tokens|max_tokens|presence penalty|frequency penalty|存在惩罚|频率惩罚|随机种子|seed",
            R.string.settings_provider_parameters, locationNoteRes = R.string.settings_provider_parameters_location)
        item("assistants", "assistant-list", "助手管理", "assistant|新增|导入|导出|删除", R.string.nav_assistants)
        item("assistants", "default-assistant", "默认助手", "default assistant", R.string.settings_default_assistant)
        item("local-models", "download-chat", "下载本地聊天模型", "local|GGUF|Qwen3.5|2B|4B|download|续传|取消下载", R.string.device_group_download)
        item("local-models", "download-qwen4", "下载 Qwen4-35B MobiInfer",
            "Qwen4|MobiInfer|35B|下载|download|续传|魔塔|ModelScope|HTTPS|镜像|custom source",
            AppR.string.qwen4_download_title, downloadTarget = QWEN4_DOWNLOAD_TARGET)
        item("local-models", "download-partials", "下载缓存与清理", "partial|resume|断点", R.string.device_group_partials, locationNoteRes = R.string.settings_note_download_partials)
        item("local-chat", "import-chat", "导入 GGUF", "local|import|本地文件", R.string.device_import_model)
        item("local-chat", "import-qwen4", "离线导入 Qwen4-35B 模型目录", "MobiInfer|Qwen4|offline|import|模型目录",
            AppR.string.qwen4_import_folder)
        item("local-chat", "select-chat", "选择本地模型", "local|select|GGUF", R.string.device_group_models)
        item("local-models", "delete-chat", "删除本地模型", "local|delete|GGUF", R.string.settings_p1_delete_local, locationNoteRes = R.string.settings_note_delete_chat)
        item("local-chat", "inference-route", "通用 GGUF 后端", "GPU|CPU|NPU|Hexagon|backend|推理路由|inference route",
            AppR.string.local_backend_gguf)
        item("local-chat", "qwen4-runtime", "Qwen4 MobiInfer 后端", "NPU|Hexagon|硬件要求|兼容性|backend|runtime|compatibility",
            AppR.string.qwen4_runtime_title)
        item("privacy", "deepseek-enabled", "DeepSeek 工具", "DeepSeek", R.string.settings_deepseek_tools, SettingsVisibility.DEEPSEEK)
        item("privacy", "deepseek-other", "其他模型使用 DeepSeek 工具", "DeepSeek", R.string.settings_deepseek_tools_other, SettingsVisibility.DEEPSEEK)
        item("deepseek", "deepseek-service", "DeepSeek服务工具", "余额|模型|文件|OCR|balance|files", R.string.nav_deepseek_tools, SettingsVisibility.DEEPSEEK)

        item("chat", "deepseek-context", "DeepSeek 上下文上限", "context|tokens", R.string.settings_deepseek_context)
        item("chat", "online-context", "在线上下文上限", "context|tokens", R.string.settings_online_context)
        item("chat", "local-context", "本地上下文上限", "context|tokens", R.string.settings_local_context)
        item("chat", CONTEXT_PROBE_CHOICE, "探测使用的模型", "probe|上下文", R.string.settings_probe_model, SettingsVisibility.DEBUG)
        item("chat", "probe-run", "运行上下文探测", "probe|应用探测结果", R.string.settings_probe_run, SettingsVisibility.DEBUG)
        item("chat", "online-thinking", "在线思考等级", "thinking|reasoning", R.string.settings_online_thinking)
        item("privacy", "search-mode", "联网搜索模式", "local proxy", R.string.settings_web_search_mode)
        item("privacy", "search-provider", "搜索服务商", "Tavily|Brave|博查|SearXNG|DeepSeek", R.string.settings_web_search_provider)
        item("privacy", "search-endpoint", "搜索服务地址", "endpoint|URL", R.string.settings_web_search_endpoint, locationNoteRes = R.string.settings_note_search_endpoint)
        item("privacy", "search-key", "搜索 API Key", "密钥|key", R.string.settings_web_search_key, locationNoteRes = R.string.settings_note_search_key)

        item("privacy", "tts-backend", "首选朗读引擎", "TTS|backend|语音合成", R.string.s7_privacy_tts)
        item("voice", "qwen-voice", "合成音色", "Qwen3-TTS|voice|speaker|朗读", R.string.settings_qwen_voice)
        item("voice", "audio-provider", "语音供应商", "audio provider", R.string.settings_audio_provider)
        item("voice", "asr-model", "在线 ASR 模型", "speech recognition|转写", R.string.settings_asr_model)
        item("voice", "tts-model", "在线 TTS 模型", "speech synthesis|朗读", R.string.settings_tts_model)
        item("voice", "tts-voice", "在线语音音色", "voice|stella|tide", R.string.settings_tts_voice)
        item("local-models", "tts-download", "下载音色模型", "Qwen3-TTS|音色|download|删除|断点", R.string.s7_group_tts, downloadTarget = ModelPack.TTS.target)
        item("local-models", "asr-download", "Qwen3-ASR", "会议转写|download|下载|删除|续传", R.string.s7_model_asr, downloadTarget = ModelPack.ASR.target)
        item("local-models", "speaker-prepare", "说话人模型", "Pyannote|CAM++|speaker|下载|删除", R.string.s7_model_speakers, downloadTarget = ModelPack.SPEAKERS.target)
        item("local-models", "sensevoice-download", "SenseVoice", "日语|同传|听写|ASR|download|下载", R.string.s7_model_sensevoice, downloadTarget = ModelPack.SENSEVOICE.target)
        item("local-models", "streaming-download", "流式听写模型", "Zipformer|streaming|download|下载", R.string.s7_model_streaming, downloadTarget = ModelPack.STREAMING.target)
        item("local-models", "vad-download", "语音活动检测", "Silero|VAD|download|下载", R.string.s7_model_vad, downloadTarget = ModelPack.VAD.target)
        item("local-models", "ocr-model", "PP-OCRv5 模型", "OCR|模型|下载|删除|磁盘", R.string.s7_model_ocr, downloadTarget = ModelPack.OCR.target)
        item("local-models", "semantic-model", "下载 BGE 模型", "semantic|embedding|bge|语义模型|下载", R.string.s7_model_semantic, downloadTarget = ModelPack.SEMANTIC.target)
        item("local-models", "image-download", "Qwen-Image-2.1", "端侧出图|local image|download|下载", R.string.s7_model_image_base, downloadTarget = LocalImagePack.BASE.target)
        item("voice", "speech-import", "从已授权目录导入语音模型", "import|目录路径|校验")
        item("voice", "local-asr-test", "验收本地 ASR", "test.wav|offline|自检", visibility = SettingsVisibility.DEBUG)
        item("voice", "online-asr-test", "验收在线 ASR", "test.wav|upload|自检", visibility = SettingsVisibility.DEBUG)

        item("privacy", "media-enabled", "启用媒体工具", "image|video|generation", R.string.s7_privacy_media_enable)
        item("media", "media-name", "服务名称", "media service")
        item("media", "media-url", "服务 HTTPS 地址", "media endpoint|URL")
        item("media", "media-key", "替换 API Key（留空保留）", "密钥|清除 Key|credential|媒体 API Key")
        item("media", "media-discover", "刷新模型列表", "discover|保存并拉取模型")
        item("media", "media-t2i", "文生图", "t2i|text to image|默认模型")
        item("media", "media-i2i", "图生图", "i2i|image to image")
        item("media", "media-t2v", "文生视频", "t2v|text to video")
        item("media", "media-i2v", "图生视频", "i2v|image to video")
        item("media", "media-r2v", "参考生视频", "r2v|reference to video")
        item("media", "media-templates", "展开五种模式的接口模板", "template|恢复千问模板|JSON 模板")
        item("media", "media-tasks", "生成任务", "task|刷新|查询服务状态|下载结果|打开文件", R.string.settings_media_tasks)

        item("local-image", "local-image-model", "端侧图片生成", "Qwen-Image-2.1|on-device image|模型导入|model import", R.string.local_image_import)
        item("local-image", "local-image-tasks", "端侧图片任务", "本地图像编辑|image editing|Turbo", R.string.local_image_tasks)

        item("automation", "automation-open", "自动化与后台", "automation|background|rule|定时|晨报|补跑", R.string.automation_settings)
        item("ocr", "ocr-workspace", "办公文字识别", "OCR|图片|Paddle|ML Kit|文字识别", R.string.settings_ocr_title)
        item("interpret", "interpret-defaults", "同声传译", "同传|interpretation|headphones|语言方向|默认路线", R.string.interpret_title)
        item("interpret", "interpret-duration", "会话时长上限", "同传时长|session time limit", R.string.interpret_duration)

        item("tools", "approval-mode", "权限审批控制", "approval|全部手动|自动审批|全部权限", R.string.settings_p1_approval)
        item("tools", "app-identity", "当前应用", "package|权限范围|工作目录")
        item("permissions", "files", "所有文件访问", "permission|文件", visibility = SettingsVisibility.SIDELOAD)
        item("permissions", "photos", "照片与视频（可部分授权）", "permission|media|photos")
        item("permissions", "audio", "音频文件", "permission|audio")
        item("permissions", "media_location", "照片位置", "permission|location")
        item("permissions", "notifications", "通知", "permission|notification")
        item("permissions", "location", "大致位置", "permission|location|定位|地图", R.string.settings_office_location)
        item("permissions", "notification-access", "系统通知使用权", "permission|notification access|通知监听", R.string.settings_office_notification_access, SettingsVisibility.SIDELOAD)
        item("permissions", "notification-allowlist", "通知监听白名单", "permission|notification allowlist|通知监听", R.string.settings_office_notification_allowlist, SettingsVisibility.SIDELOAD)
        item("permissions", "calendar", "日历", "permission|calendar")
        item("permissions", "contacts", "联系人", "permission|contacts")
        item("permissions", "exact_alarm", "精确定时", "permission|alarm|闹钟", visibility = SettingsVisibility.SIDELOAD)
        item("permissions", "overlay", "悬浮窗（默认关闭）", "permission|overlay", visibility = SettingsVisibility.SIDELOAD)
        item("permissions", "call_log", "通话记录", "permission|call log", visibility = SettingsVisibility.SIDELOAD)
        item("permissions", "sms", "短信", "permission|SMS", visibility = SettingsVisibility.SIDELOAD)
        item("privacy", "local-content", "本地内容发送范围", "privacy|隐私|upload|local content sharing|online model|允许本地文件上传|在线会话中的本地内容|每次批准|仅端侧", R.string.privacy_upload_title)
        item("privacy", "cloud-dictation", "云端听写", "听写|dictation|cloud dictation", R.string.s7_privacy_dictation)
        item("privacy", "meeting-asr", "会议音频在线转写", "meeting|ASR|cloud audio", R.string.s7_privacy_meeting)
        item("privacy", "interpret-route", "同传默认路线", "同传|interpretation|cloud translation", R.string.s7_privacy_interpret)
        item("privacy", "parse-route", "默认解析路由", "route|cloud|文件解析", R.string.settings_p1_parse_route)
        item("privacy", "route-priority", "本次选择优先级", "route|priority|engine|审批|配额")
        item("privacy", "quota-edit", "预算与上传限制", "quota|配额|budget|upload|编辑")
        item("privacy", "quota-enabled", "允许云解析请求", "quota|配额")
        item("privacy", "quota-remaining", "今日实际剩余", "quota|配额|字节")
        item("privacy", "quota-budget", "每日预算", "quota|配额|budget")
        item("privacy", "quota-reserve", "单次费用预留", "quota|配额|reserve", locationNoteRes = R.string.settings_note_quota_reserve)
        item("privacy", "quota-calls", "每日次数限制", "quota|配额|calls", locationNoteRes = R.string.settings_note_quota_calls)
        item("privacy", "quota-single-bytes", "单次上传限制", "quota|配额|single bytes", locationNoteRes = R.string.settings_note_quota_single_bytes)
        item("privacy", "quota-daily-bytes", "每日上传限制", "quota|配额|daily bytes", locationNoteRes = R.string.settings_note_quota_daily_bytes)
        item("storage", "storage-grant", "共享存储授权", "files|permission|目录", R.string.settings_storage_grant, SettingsVisibility.SIDELOAD)
        item("storage", "storage-import", "导入文件", "import|工作区", R.string.settings_storage_import)
        item("storage", "storage-export", "导出工作区", "export|ZIP", R.string.settings_storage_export)
        item("storage", "index-progress", "索引进度", "index progress")
        item("storage", "index-build", "构建真实目录索引", "index|path|目录路径")
        item("storage", "semantic-index", "语义索引", "semantic index|build|clear|语义检索", R.string.semantic_title)
        item("storage-space", "storage-space-management", "存储空间管理", "storage management|storage usage|disk space|clear cache|quick delete|分类占用|清理缓存|快速删除", R.string.s7_storage_space_title)
        item("trash", "trash-view", "查看回收站", "trash|recycle bin|restore|permanent deletion|clear|files|projects|videos|to-do|todo|recycle|restore|文件|会议|会话|工程|视频|待办|恢复|永久删除|清空", R.string.s7_trash_browse)
        item("storage", "trash-auto", "回收站自动清理", "trash|30天|automatic cleanup")

        item("appearance", "theme", "主题", "theme|深色|浅色", R.string.settings_theme)
        item("appearance", "liquid-glass", "液态玻璃", "玻璃|折光|透明|liquid glass|refractive|translucent", R.string.settings_liquid_glass)
        item("appearance", "dynamic-color", "动态取色", "dynamic color|壁纸", R.string.settings_dynamic_color)
        item("appearance", "language", "语言", "language|中文|English", R.string.settings_language)
        item("appearance", "run-glow", "运行光效", "glow|edge", R.string.settings_run_glow)
        item("appearance", "glow-intensity", "运行光效强度", "glow|intensity", R.string.settings_glow_intensity)
        item("appearance", "home-glow", "主页触摸光效", "glow|touch|彩虹", R.string.settings_home_glow)
        item("appearance", "reduce-motion", "减少动效", "animation|reduce motion", R.string.settings_p1_reduce_motion)
        item("appearance", "chat-pet", "Deepy 聊天宠物", "pet|小宠物|像素鲸", R.string.settings_chat_pet)
        item("advanced", "prompt-mode", "提示词模式", "prompt mode|极客|高级|advanced", R.string.settings_prompt_mode)
        val modeToolTerms = "模式工具|工具搜索|工具分类|模式工具白名单|mode tools|tool search|tool allowlist"
        item("advanced", "standard-tools", "标准模式工具", "$modeToolTerms|标准工具|standard tools",
            R.string.tool_modes_standard, locationNoteRes = R.string.settings_mode_tools_location)
        item("advanced", "minimal-tools", "极简模式工具", "$modeToolTerms|极简工具|minimal tools",
            R.string.tool_modes_minimal, locationNoteRes = R.string.settings_mode_tools_location)
        item("advanced", "geek-tools", "极客模式工具", "$modeToolTerms|极客工具|geek tools",
            R.string.tool_modes_geek, locationNoteRes = R.string.settings_mode_tools_location)
        item("advanced", "geek-prompt", "极客系统提示词", "system prompt", R.string.settings_geek_prompt, locationNoteRes = R.string.settings_geek_controls_location)
        item("advanced", "geek-skills", "内置技能", "skill", R.string.settings_geek_skills, locationNoteRes = R.string.settings_geek_controls_location)
        item("advanced", "custom-skills", "自定义技能", "custom skill|JSON", R.string.settings_geek_custom_skills, locationNoteRes = R.string.settings_geek_controls_location)
        item("advanced", "mcp-config", "MCP 服务器", "MCP|URL|key", R.string.settings_geek_mcp)
        item("advanced", "mcp-test", "测试 MCP", "MCP|test|检查配置", R.string.tool_modes_mcp_test, locationNoteRes = R.string.settings_mcp_edit_location)
        item("advanced", "mcp-disabled", "禁用 MCP 工具", "MCP|disabled tools", R.string.tool_modes_mcp_manage_tools, locationNoteRes = R.string.settings_mcp_tools_location)

        item("development", "lab", "模型实验室", "model lab", R.string.nav_lab, SettingsVisibility.DEBUG)

        fun apk(id: String, title: String, visibility: SettingsVisibility = SettingsVisibility.SIDELOAD) =
            item("development", id, title, "APK|toolchain", visibility = visibility)
        apk("apk-enable", "加载端侧APK开发工具")
        apk("apk-prepare", "准备内置运行时")
        apk("apk-check", "检查工具链")
        apk("apk-build", "构建示例并验收", SettingsVisibility.DEBUG_SIDELOAD)
        apk("apk-install-demo", "安装验收示例", SettingsVisibility.DEBUG_SIDELOAD)
        apk("apk-install-permission", "允许安装生成的APK")
        apk("apk-migration-open", "打开旧签名迁移助手")
        apk("apk-migration", "迁移旧版开发签名")
        item("development", "apk-guide", "查看完整开发流程", "APK|Skill|guide")
        item("development", "development-verify", "验证内置Skill和Termux下载", "Termux|acceptance", visibility = SettingsVisibility.DEBUG)
        apk("apk-status", "查看内置工具链状态")
        item("development", "termux-download", "下载并验证Termux（不安装）", "Termux|download")
        item("development", "scripts-enable", "允许脚本工具", "JavaScript|Rhino|scripts")
        item("development", "scripts-list", "已注册脚本", "JavaScript|scripts|manifest")
        item("development", "scripts-guide", "编写可调用脚本", "JavaScript|scripts|guide")
        item("development", "termux-authorize", "授权Termux桥接", "Termux|authorization")
        item("development", "termux-install", "自动下载并安装Termux", "Termux|install|安装或初始化Termux|打开初始化")
        item("development", "termux-permission", "系统命令权限", "Termux|RUN_COMMAND|授予")
        item("development", "termux-app-permission", "打开应用权限设置", "Termux|permissions")
        item("development", "termux-guide", "环境准备与能力边界", "Termux|ADB|allow-external-apps")
        item("development", "termux-check", "检查桥接状态（只读）", "Termux|diagnostic", visibility = SettingsVisibility.DEBUG)

        item(DIAGNOSTICS_CATEGORY, "device", "设备状态与自检", "device|hardware|试跑|复制基准|benchmark", R.string.nav_device)
        item(DIAGNOSTICS_CATEGORY, "gallery", "组件预览", "component gallery", R.string.ds_gallery_title)
        item(DIAGNOSTICS_CATEGORY, "regression-v160", "运行1.6.0隔离回归", "regression|自检")
        item(DIAGNOSTICS_CATEGORY, "storage-diagnostic", "存储可达性诊断（只读）", "storage|diagnostic")
        item(DIAGNOSTICS_CATEGORY, "storage-usage", "本应用存储占用（只读）", "storage|usage")
        item(DIAGNOSTICS_CATEGORY, "statistics-demo", "会话统计演示（无网络）", "statistics|demo")
        item(DIAGNOSTICS_CATEGORY, "timeline-demo", "工具时序演示（无网络）", "timeline|demo")
        item(DIAGNOSTICS_CATEGORY, "regression-archive", "运行可撤销归档自检", "legacy|archive")
        item(DIAGNOSTICS_CATEGORY, "regression-ocr", "运行本地扫描PDF OCR自检", "legacy|OCR")
        item(DIAGNOSTICS_CATEGORY, "regression-utilities", "运行实用文件功能自检", "legacy|utilities")
        item(DIAGNOSTICS_CATEGORY, "regression-v04", "运行v0.4缺陷回归自检", "legacy|regression")
        item(DIAGNOSTICS_CATEGORY, "regression-v05", "运行v0.5框架验收", "legacy|regression")
        item(DIAGNOSTICS_CATEGORY, "regression-v06", "运行v0.6问题回归验收", "legacy|regression")
        item(DIAGNOSTICS_CATEGORY, "regression-v07", "运行v0.7问题回归验收", "legacy|regression")
        item("about", "agreement", "使用协议", "agreement|terms|privacy|隐私|许可|license", R.string.agreement_open)
        item("about", "version", "版本", "version", R.string.settings_p1_version)
        item("about", "author", "原权利人", "author|copyright|作者", R.string.settings_project_rightsholder)
        item("about", "project", "项目出处", "project|source", R.string.settings_project)
        item("about", "project-license", "项目许可", "license|Apache", R.string.settings_project_license)
    }

    private val itemsById = items.associateBy { it.id }

    fun item(id: String): SettingsItem? = itemsById[id]

    fun homeIcon(tag: String): SettingsIcon = when {
        tag.startsWith("settings-") -> category(tag.removePrefix("settings-"))?.icon
        tag.startsWith("setting-") -> item(tag.removePrefix("setting-"))?.let(::iconFor)
        else -> null
    } ?: SettingsIcon.Sliders

    fun search(
        query: String,
        sideload: Boolean,
        deepSeekConfigured: Boolean,
        debug: Boolean = BuildConfig.DEBUG,
        resolve: (Int) -> String = { "" },
    ): List<SettingsItem> {
        val terms = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        if (terms.isEmpty()) return emptyList()
        return items.filter { item ->
            val category = categories.getValue(item.categoryId)
            item.visibility.allows(sideload, deepSeekConfigured, debug) &&
                category.visibility.allows(sideload, deepSeekConfigured, debug) &&
                terms.all { term ->
                    sequenceOf(item.title, item.titleRes?.let(resolve).orEmpty(), resolve(category.title), category.id)
                        .plus(item.keywords)
                        .any { it.contains(term, ignoreCase = true) }
                }
        }
    }
}
