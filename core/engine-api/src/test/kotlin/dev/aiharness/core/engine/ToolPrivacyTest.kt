package dev.aiharness.core.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolPrivacyTest {
    private fun rule(name: String, args: String = "{}") = ToolPrivacy.classify(name, args)

    @Test fun distinguishesMetadataAndLocalReadersFromEgress() {
        assertNull(rule("media_query").source)
        assertEquals(LocalContentSource.MEDIA, rule("media_query", """{"details":true}""").source)
        assertEquals(LocalContentSource.MEDIA, rule("media_query", """{"query":"fixture"}""").source)
        assertNull(rule("image_meta").source)
        assertNull(rule("app_storage_usage").source)
        assertNull(rule("app_storage_usage", """{"category":"summary"}""").source)
        assertNull(rule("app_storage_usage", """{"category":"preferences"}""").source)
        assertTrue(ToolPrivacy.hasExplicitRule("app_cache_clear"))
        assertEquals(ToolPrivacy.Rule(legacyLocalProcessing = true), rule("app_cache_clear"))
        assertEquals(ToolPrivacy.Rule(), rule("app_cache_clear", """{"path":"fixture"}"""))
        assertEquals(LocalContentSource.FILE_PATH, rule("app_storage_usage", """{"category":"workspace"}""").source)
        assertEquals(LocalContentSource.CALENDAR, rule("calendar_attendees", """{"action":"list"}""").source)
        assertEquals(ToolPrivacy.Egress.RESTRICTED, rule("calendar_attendees", """{"action":"add"}""").egress)
        assertEquals(LocalContentSource.SENSITIVE_TEXT, rule("audit_query").source)
        assertEquals(ToolPrivacy.Egress.NONE, rule("pdf_split").egress)
        assertEquals(LocalContentSource.DOCUMENT, rule("pptx_read").source)
        assertEquals(ToolPrivacy.Egress.NONE, rule("doc_parse", """{"engine":"local"}""").egress)
        assertEquals(ToolPrivacy.Egress.UPLOAD, rule("doc_parse", """{"engine":"auto"}""").egress)
        assertEquals(ToolPrivacy.Egress.NONE, rule("mail_read").egress)
        assertEquals(ToolPrivacy.Egress.UPLOAD, rule("mail_read", """{"include_attachments":true}""").egress)
        assertEquals(ToolPrivacy.Egress.CONTEXT, rule("translate").egress)
        assertEquals(ToolPrivacy.Egress.NONE, rule("translate", """{"offline":true}""").egress)
    }

    @Test fun readActionsAndIdentifyingMetadataAreTagged() {
        assertEquals(LocalContentSource.DOCUMENT, rule("text_diff").source)
        assertEquals(LocalContentSource.DOCUMENT, rule("office_table_edit", """{"action":"read"}""").source)
        assertEquals(LocalContentSource.DOCUMENT, rule("pdf_form_fill", """{"action":"list"}""").source)
        assertNull(rule("office_table_edit", """{"action":"set_cells"}""").source)
        assertNull(rule("pdf_form_fill", """{"action":"fill"}""").source)
        assertEquals(LocalContentSource.FILE_PATH, rule("file_stat").source)
        assertEquals(LocalContentSource.FILE_PATH, rule("archive_inspect").source)
        assertNull(rule("file_hash").source)
        assertEquals(LocalContentSource.SENSITIVE_TEXT, rule("mcp_unknown").source)
        assertTrue(rule("mcp_unknown").resultOnly)
    }

    @Test fun diagnosticsAndImageInputsAreClassifiedIndependentlyOfOutputs() {
        assertNull(rule("termux_status").source)
        assertNull(rule("termux_status", """{"run_id":"  "}""").source)
        assertEquals(LocalContentSource.SENSITIVE_TEXT, rule("termux_status", """{"run_id":"fixture"}""").source)
        assertEquals(LocalContentSource.SENSITIVE_TEXT, rule("termux_status", """{"run_id":[]}""").source)
        assertNull(rule("termux_prepare", """{"action":"status"}""").source)
        assertEquals(LocalContentSource.FILE_PATH, rule("termux_prepare").source)
        assertEquals(ToolPrivacy.Egress.NONE, rule("media_task").egress)
        for (tool in listOf(rule("media_task", """{"id":"task"}"""), rule("deepseek_file_delete"))) {
            assertEquals(ToolPrivacy.Egress.CONTEXT, tool.egress)
            assertTrue(tool.resolvedEgress)
        }
        assertNull(rule("image_generate_local").source)
        assertNull(rule("image_edit_local").source)
        assertEquals(setOf(LocalContentSource.MEDIA, LocalContentSource.FILE_PATH), rule("image_edit_local").inputSources)
        for (name in listOf("script_x", "mcp_x")) {
            assertEquals(false, ToolPrivacy.hasExplicitRule(name))
            assertEquals(ToolPrivacy.Egress.RESTRICTED, rule(name).egress)
        }
    }

    @Test fun syncedAccountWritesStayRestrictedAndDeepSeekIdsAreAccountData() {
        for (name in listOf("calendar_insert", "calendar_update", "calendar_delete", "contacts_insert")) {
            assertEquals(ToolPrivacy.Egress.RESTRICTED, rule(name).egress)
        }
        val delete = rule("deepseek_file_delete", """{"file_id":"file-fixture"}""")
        assertEquals(LocalContentSource.CLOUD_FILES, delete.source)
        assertEquals(setOf(LocalContentSource.CLOUD_FILES), delete.outboundSources)
    }

    @Test fun localInputsRequireEgressConsentEvenWithoutPriorMessages() {
        val media = rule("media_generate", """{"images":["fixture.png"]}""")
        assertEquals(ToolPrivacy.Egress.CONTEXT, media.egress)
        assertTrue(media.resolvedEgress)
        assertEquals(ToolPrivacy.Egress.CONTEXT, rule("media_generate").egress)
        assertEquals(setOf(LocalContentSource.DOCUMENT), rule("mail_send", """{"attachment_paths":["fixture.pdf"]}""").outboundSources)
        assertEquals(setOf(LocalContentSource.MAIL), rule("mail_reply").outboundSources)
        assertEquals(setOf(LocalContentSource.DOCUMENT), rule("video_narrate_retry").outboundSources)
        assertEquals(ToolPrivacy.Egress.RESTRICTED, rule("mcp_unknown").egress)
        assertEquals(ToolPrivacy.Egress.RESTRICTED, rule("office_open_external", """{"action":"open"}""").egress)
        for (name in listOf("print_document", "saf_write", "intent_send", "intent_view", "office_open_external")) {
            val handoff = rule(name, """{"action":"open","path":"/cache/document"}""")
            assertTrue(LocalContentSource.DOCUMENT in handoff.inputSources, name)
        }
        assertTrue(rule("intent_send", """{"text":"public"}""").inputSources.isEmpty())
        for (action in listOf("compare", "apply")) {
            assertEquals(LocalContentSource.DOCUMENT, rule("office_open_external", """{"action":"$action"}""").source)
            assertEquals(ToolPrivacy.Egress.NONE, rule("office_open_external", """{"action":"$action"}""").egress)
        }
    }
}
