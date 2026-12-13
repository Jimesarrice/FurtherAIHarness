package dev.aiharness.core.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

const val NATIVE_TOOL_SELECTION_NAME = "tool_select"

/** Host-owned classification; read-only does not describe where a tool's data goes. */
object ToolPrivacy {
    data class Rule(
        val source: LocalContentSource? = null,
        val egress: Egress = Egress.NONE,
        val legacyLocalProcessing: Boolean = false,
        val blocksRecordingReference: Boolean = false,
        val outboundSources: Set<LocalContentSource> = emptySet(),
        val resultOnly: Boolean = false,
        val resolvedEgress: Boolean = false,
        val inputSources: Set<LocalContentSource> = emptySet(),
        val gateOnDevice: Boolean = false,
    )

    enum class Egress { NONE, CONTEXT, UPLOAD, RESTRICTED }

    private val rules: Map<String, Rule> = buildMap {
        fun add(rule: Rule, vararg tools: String) = tools.forEach { check(put(it, rule) == null) { it } }
        add(Rule(legacyLocalProcessing = true), NATIVE_TOOL_SELECTION_NAME, "datetime", "calculate", "doc_scan", "pdf_ocr_layer",
            "pdf_annotate", "pdf_form_fill", "pdf_sign", "office_replace", "office_fill_template", "office_table_edit",
            "office_insert", "xlsx_write_range", "xlsx_append_rows", "pptx_replace", "pptx_fill_template",
            "pptx_duplicate_slide", "xlsx_fill_template")
        // Metadata and approvals retain their independent tool/OS permission checks.
        // The reserved chat task-list tool returns only IDs and a version; it has no outbound effects.
        add(Rule(), "task_list", "file_hash", "media_probe", "apk_toolchain_check",
            "image_meta", "device_info", "storage_diagnostics", "app_cache_clear", "cloud_quota_status", "deepseek_balance", "deepseek_models", "file_delete")
        add(Rule(LocalContentSource.FILE_PATH), "path_resolve", "archive_inspect", "index_explain",
            "file_duplicates", "file_search", "trash_list", "app_storage_usage", "index_status", "index_build")
        add(Rule(LocalContentSource.FILE_PATH, legacyLocalProcessing = true), "file_list", "file_stat")
        add(Rule(LocalContentSource.FILE_PATH, legacyLocalProcessing = true, resultOnly = true),
            "file_write", "file_write_range", "file_mkdir", "file_copy", "file_move", "file_rename", "pdf_merge", "pdf_split")
        // Local mutations return receipts (including paths in error details), not file contents.
        add(Rule(LocalContentSource.FILE_PATH, legacyLocalProcessing = true, resultOnly = true),
            "doc_write", "doc_edit", "trash_purge", "trash_purge_now", "trash_empty", "file_restore", "audit_undo",
            "file_zip", "file_unzip", "rename_apply", "rename_undo", "archive_apply", "archive_undo", "doc_export",
            "apk_project_create", "apk_workspace_status", "saf_read")
        add(Rule(LocalContentSource.FILE_PATH, legacyLocalProcessing = true), "rename_plan", "archive_plan")
        // These lists can include script source, user-defined names, and custom provider templates.
        add(Rule(LocalContentSource.SENSITIVE_TEXT, legacyLocalProcessing = true),
            "script_list", "automation_list", "media_service_info", "media_request_preview")
        add(Rule(LocalContentSource.SENSITIVE_TEXT), "termux_status", "media_provider_doc")
        add(Rule(LocalContentSource.CLOUD_FILES, Egress.CONTEXT, legacyLocalProcessing = true,
            resultOnly = true, resolvedEgress = true, gateOnDevice = true), "media_download")
        add(Rule(LocalContentSource.CLOUD_FILES, legacyLocalProcessing = true, resultOnly = true), "media_task")
        add(Rule(LocalContentSource.APPS, resultOnly = true), "app_launch", "apk_app_status", "apk_run")
        add(Rule(LocalContentSource.FILE_PATH, resultOnly = true), "termux_prepare")
        add(Rule(legacyLocalProcessing = true), "skill_create", "automation_create", "automation_run_log", "automation_disable",
            "apk_toolchain_status", "apk_toolchain_prepare", "apk_development_guide", "apk_install", "termux_cancel",
            "media_template_update", "saf_pick", "task_cancel", "system_undo")
        // Keep raw recording references out of these handoffs; action approval remains independent.
        add(Rule(legacyLocalProcessing = true, blocksRecordingReference = true),
            "map_open", "clipboard_write", "notification_post", "phone_dial", "task_schedule")
        // Operations with an opaque external target require the host's per-call decision.
        add(Rule(LocalContentSource.DOCUMENT, Egress.RESTRICTED), "apk_test", "apk_build")
        add(Rule(egress = Egress.RESTRICTED, blocksRecordingReference = true), "termux_run", "mcp_add")
        add(Rule(LocalContentSource.CLOUD_FILES, Egress.CONTEXT, blocksRecordingReference = true,
            outboundSources = setOf(LocalContentSource.CLOUD_FILES), resultOnly = true, resolvedEgress = true,
            gateOnDevice = true), "deepseek_file_delete")
        // Registration/removal only returns the caller-supplied name, hash and bridge metadata.
        add(Rule(), "script_register", "script_remove")
        add(Rule(LocalContentSource.DOCUMENT), "apk_project_file")
        add(Rule(LocalContentSource.SENSITIVE_TEXT), "audit_query")
        add(Rule(legacyLocalProcessing = true), "permission_status", "permission_request", "request_approval")
        add(Rule(LocalContentSource.CONTACTS), "contacts_query")
        add(Rule(LocalContentSource.CALL_LOG), "calllog_query")
        add(Rule(LocalContentSource.CALENDAR), "calendar_query")
        // List exposes event details; writes may sync via the system calendar provider.
        add(Rule(egress = Egress.RESTRICTED), "calendar_attendees", "calendar_reminder")
        // Calendar IDs can target sync-backed accounts; the contact editor selects its own account.
        add(Rule(egress = Egress.RESTRICTED, blocksRecordingReference = true),
            "calendar_insert", "calendar_update", "calendar_delete", "contacts_insert")
        add(Rule(LocalContentSource.CLIPBOARD), "clipboard_read")
        add(Rule(LocalContentSource.LOCATION), "location_get")
        add(Rule(LocalContentSource.APPS), "app_list")
        // Output provenance comes from the actual attachment, not from the type of tool called.
        add(Rule(legacyLocalProcessing = true), "image_generate_local")
        add(Rule(legacyLocalProcessing = true, inputSources = setOf(LocalContentSource.MEDIA, LocalContentSource.FILE_PATH)),
            "image_edit_local")
        add(Rule(LocalContentSource.MEDIA), "media_query", "media_import", "view_image", "screen_capture")
        add(Rule(LocalContentSource.DOCUMENT), "video_project", "video_script_review", "video_script_confirm",
            "video_script_write", "video_code_write", "video_project_create", "video_cleanup")
        add(Rule(LocalContentSource.DOCUMENT, legacyLocalProcessing = true), "doc_read", "file_read", "file_read_range",
            "file_read_binary", "text_diff", "library_search", "semantic_search", "office_read", "office_review_read",
            "xlsx_read_range", "pptx_read")
        add(Rule(LocalContentSource.SENSITIVE_TEXT, legacyLocalProcessing = true), "image_ocr")
        add(Rule(LocalContentSource.SMS, legacyLocalProcessing = true), "sms_query")
        add(Rule(LocalContentSource.MAIL, legacyLocalProcessing = true), "mail_read", "mail_list", "mail_search")
        add(Rule(LocalContentSource.MAIL), "mail_query", "email_list", "email_read", "email_search", "email_query")
        add(Rule(LocalContentSource.NOTIFICATION, legacyLocalProcessing = true), "notification_list", "notification_listen_query")
        add(Rule(LocalContentSource.NOTIFICATION), "notification_query", "notification_read", "notification_search", "notifications_list")
        add(Rule(LocalContentSource.RECORDING, legacyLocalProcessing = true), "meeting_read", "asr_transcribe",
            "meeting_summarize", "meeting_extract_actions")
        add(Rule(LocalContentSource.RECORDING), "recording_read", "recording_list", "recording_transcribe",
            "video_audio_record", "video_audio_import")
        add(Rule(), "video_audio_merge", "video_frames", "video_render", "video_task", "video_review", "video_sfx_write",
            "video_cleanup_preview", "svg_render", "video_voice_settings", "video_voice_configure")
        // The listing exposes account filenames but takes no model-chosen request arguments.
        add(Rule(LocalContentSource.CLOUD_FILES), "deepseek_files")
        add(Rule(egress = Egress.CONTEXT, resolvedEgress = true), "web_search", "read_url", "deepseek_search", "deepseek_fetch", "translate", "mail_send")
        add(Rule(LocalContentSource.CLOUD_FILES, Egress.CONTEXT, resultOnly = true, resolvedEgress = true,
            gateOnDevice = true), "media_generate")
        add(Rule(egress = Egress.UPLOAD, outboundSources = setOf(LocalContentSource.DOCUMENT), resolvedEgress = true), "video_narrate", "video_narrate_retry")
        add(Rule(egress = Egress.UPLOAD, outboundSources = setOf(LocalContentSource.MAIL), resolvedEgress = true), "mail_reply")
        add(Rule(LocalContentSource.DOCUMENT, Egress.UPLOAD, blocksRecordingReference = true, resolvedEgress = true), "doc_parse",
            "deepseek_ocr", "deepseek_file_analyze")
        add(Rule(egress = Egress.RESTRICTED, blocksRecordingReference = true), "intent_send", "intent_view",
            "mail_compose_intent", "sms_compose", "office_open_external", "print_document", "saf_write")
    }

    fun hasExplicitRule(name: String): Boolean = name in rules || name in TodoToolNames.all

    fun classify(name: String, arguments: String): Rule {
        if (name in TodoToolNames.all) return Rule(LocalContentSource.TODO)
        val base = rules[name] ?: return Rule(LocalContentSource.SENSITIVE_TEXT, egress = Egress.RESTRICTED, resultOnly = true)
        val args = if (name in setOf("mail_read", "mail_send", "mail_reply", "doc_parse", "translate", "media_generate",
                "media_query", "app_storage_usage", "calendar_attendees", "calendar_reminder", "office_table_edit", "pdf_form_fill",
                "termux_status", "termux_prepare", "media_task", "intent_send", "intent_view", "office_open_external")) ToolArguments.objectOrNull(arguments) else null
        fun hasItems(key: String) = (args?.get(key) as? JsonArray)?.isNotEmpty() == true
        fun value(key: String) = (args?.get(key) as? JsonPrimitive)?.content
        return when {
            name == "termux_status" && args != null && ("run_id" !in args || value("run_id")?.isBlank() == true) ->
                Rule(legacyLocalProcessing = true)
            name == "termux_prepare" && value("action") in setOf("status", "open", "settings") ->
                Rule(legacyLocalProcessing = true)
            // A task refresh can send a stored task ID and authentication to the saved provider.
            name == "media_task" && (args == null || "id" in args && value("id")?.isBlank() != true) ->
                base.copy(egress = Egress.CONTEXT, resolvedEgress = true, gateOnDevice = true)
            name == "office_table_edit" && value("action") == "read" ||
                name == "pdf_form_fill" && value("action") == "list" -> base.copy(source = LocalContentSource.DOCUMENT)
            name == "mail_read" && (args == null || args.keys.any { it in setOf("include_attachments", "attachment_id", "destination") }) ->
                base.copy(egress = Egress.UPLOAD, legacyLocalProcessing = false, resolvedEgress = true)
            name in setOf("mail_send", "mail_reply") && hasItems("attachment_paths") ->
                base.copy(egress = Egress.UPLOAD, outboundSources = base.outboundSources + LocalContentSource.DOCUMENT)
            name == "media_query" && args != null && args.keys.none { it == "query" } &&
                (args["details"] == null || (args["details"] as? JsonPrimitive)?.content == "false") -> Rule()
            name == "app_cache_clear" && ToolArguments.objectOrNull(arguments)?.isEmpty() == true ->
                base.copy(legacyLocalProcessing = true)
            name == "app_storage_usage" && args != null &&
                (args["category"] == null || args["category"]?.toString() in setOf("\"summary\"", "\"preferences\"")) -> Rule()
            name in setOf("calendar_attendees", "calendar_reminder") && args?.get("action")?.toString() == "\"list\"" ->
                Rule(LocalContentSource.CALENDAR)
            name == "office_open_external" && value("action") in setOf("compare", "apply") ->
                Rule(source = LocalContentSource.DOCUMENT)
            name in setOf("print_document", "saf_write", "office_open_external") ||
                name in setOf("intent_send", "intent_view") && !value("path").isNullOrBlank() ->
                base.copy(inputSources = setOf(LocalContentSource.DOCUMENT, LocalContentSource.FILE_PATH))
            name == "doc_parse" && args?.get("engine")?.toString() == "\"local\"" ->
                base.copy(egress = Egress.NONE, blocksRecordingReference = false, legacyLocalProcessing = true)
            name == "translate" && listOf("sensitive", "offline").any { args?.get(it)?.toString() == "true" } ->
                base.copy(egress = Egress.NONE)
            else -> base
        }
    }
}
