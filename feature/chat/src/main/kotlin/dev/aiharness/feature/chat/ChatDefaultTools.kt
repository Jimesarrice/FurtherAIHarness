package dev.aiharness.feature.chat

/**
 * 普通对话默认可见的工具名（不含按需加入的开发工具、MCP 与助手自定义工具）。
 * 从 ChatViewModel 的伴生对象迁出，仅为让同模块单测能够校验可见性约定。
 */
internal object ChatDefaultTools {
    val TOOLS: Set<String> = setOf(
        "calculate", "datetime", "web_search", "read_url",
        "media_service_info", "media_provider_doc", "media_request_preview", "media_template_update", "media_generate", "media_task", "media_download",
        "doc_read", "doc_write", "doc_edit", "doc_export", "library_search", "semantic_search", TRANSLATE, "meeting_read", "asr_transcribe", MEETING_SUMMARIZE, MEETING_EXTRACT_ACTIONS,
        "video_project_create", "video_project", "video_script_write", "video_code_write", "video_narrate", "video_sfx_write", "video_audio_merge", "video_frames", "video_render", "video_task", "video_review", "video_cleanup_preview", "svg_render", "video_script_review", "video_script_confirm", "video_voice_settings", "video_voice_configure", "video_audio_import", "video_audio_record", "video_narrate_retry", "video_cleanup",
        "file_read", "file_write", "file_list", "file_search", "view_image",
        "file_duplicates", "text_diff", "rename_plan", "rename_apply", "rename_undo", "pdf_merge", "pdf_split", "office_read", "office_replace", "office_fill_template", "office_table_edit", "office_insert", "office_review_read", "xlsx_read_range", "xlsx_write_range", "xlsx_append_rows", "pptx_read", "pptx_replace", "pptx_fill_template", "pptx_duplicate_slide", "xlsx_fill_template", "office_open_external", "pdf_annotate", "pdf_form_fill", "pdf_sign", "pdf_ocr_layer", "image_ocr", "doc_scan",
        "archive_plan", "archive_apply", "archive_undo", "trash_list", "trash_purge", "trash_purge_now", "trash_empty", "storage_diagnostics", "app_storage_usage", "app_cache_clear", "cloud_quota_status",
        "path_resolve", "file_stat", "file_hash", "file_read_range", "file_read_binary", "file_write_range",
        "file_mkdir", "file_move", "file_copy", "file_rename", "file_delete", "file_restore", "file_zip", "file_unzip", "archive_inspect",
        "permission_status", "permission_request", "request_approval", "device_info", "screen_capture", "doc_parse", "image_meta", "media_probe",
        "index_build", "index_status", "index_explain", "clipboard_read", "clipboard_write", "intent_send", "intent_view",
        "media_query", "media_import", "notification_post", "notification_list", "calendar_query", "calendar_insert", "calendar_update", "contacts_query",
        "calendar_delete", "calendar_reminder", "calendar_attendees", "phone_dial", "sms_compose", "contacts_insert",
        "notification_listen_query", "print_document", "saf_pick", "saf_read", "saf_write", "map_open", "location_get", "mail_compose_intent",
        "automation_create", "automation_list", "automation_run_log", "automation_disable",
        "image_generate_local", "image_edit_local",
        "app_list", "app_launch", "task_schedule", "task_cancel", "audit_query", "audit_undo", "system_undo",
    )
}
