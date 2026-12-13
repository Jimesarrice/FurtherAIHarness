package dev.aiharness.ui.settings

import dev.aiharness.BuildConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SettingsIndexTest {
    @Test
    fun `inventory has unique resolvable entries and includes every pushed choice`() {
        val ids = SettingsIndex.items.map { it.id }
        assertEquals(ids.toSet().size, ids.size)
        SettingsIndex.items.forEach { item ->
            assertNotNull(SettingsIndex.category(item.categoryId), item.id)
            assertTrue(item.title.isNotBlank())
        }
        SettingsChoice.entries.forEach { choice ->
            assertTrue(SettingsIndex.items.any { it.categoryId == choice.category && it.id == choice.key }, choice.route)
            val expected = choice.takeIf { it != SettingsChoice.PROBE_MODEL || BuildConfig.DEBUG }
            assertEquals(expected, SettingsChoice.resolve(choice.category, choice.key), choice.route)
        }
    }

    @Test
    fun `privacy is the single settings destination and old routes still resolve`() {
        val keys = listOf("local-content", "parse-route", "quota-enabled", "search-mode", "search-provider",
            "media-enabled", "tts-backend", "meeting-asr", "cloud-dictation", "interpret-route", "deepseek-enabled", "deepseek-other")
        keys.forEach { key -> assertEquals("privacy", SettingsIndex.items.single { it.id == key }.categoryId, key) }
        assertEquals("settings/privacy", settingsCategoryRoute("cloud"))
        assertEquals("settings/privacy", settingsCategoryRoute("search"))
        assertEquals(SettingsChoice.PARSE_ROUTE, SettingsChoice.resolve("cloud", "parse-route"))
        assertEquals(SettingsChoice.SEARCH_PROVIDER, SettingsChoice.resolve("search", "search-provider"))
        assertEquals(SettingsChoice.TTS_BACKEND, SettingsChoice.resolve("voice", "tts-backend"))
        val modes = dev.aiharness.core.data.settings.LocalContentPrivacy.entries
        assertEquals(3, modes.map { it.labelRes() }.toSet().size)
        assertEquals(dev.aiharness.core.data.settings.LocalContentPrivacy.ALLOW,
            dev.aiharness.core.data.settings.AppSettings.DEFAULT.localContentPrivacy)
        assertTrue(SettingsIndex.search("允许本地文件上传", false, false).any { it.id == "local-content" })
    }

    @Test
    fun `download search hits resolve to real model rows and omit removed controls`() {
        val rows = modelDownloadRows()
        val ids = setOf("tts-download", "asr-download", "speaker-prepare", "sensevoice-download", "streaming-download",
            "vad-download", "ocr-model", "semantic-model", "image-download")
        assertEquals(ids, SettingsIndex.items.filter { it.downloadTarget != null }.map { it.id }.toSet())
        SettingsIndex.items.filter { it.id in ids }.forEach { hit ->
            assertEquals(MODEL_DOWNLOADS_ROUTE, settingsCategoryRoute(hit.categoryId))
            val target = assertNotNull(hit.downloadTarget, hit.id)
            assertNotNull(downloadTargetIndex(rows, target), hit.id)
        }
        assertTrue(SettingsIndex.items.none { it.id in setOf("tts-delete", "asr-delete", "speaker-clear") })
        for (id in listOf("import-chat", "select-chat", "inference-route")) {
            assertEquals("settings/local-models", settingsCategoryRoute(SettingsIndex.items.single { it.id == id }.categoryId))
        }
    }

    @Test
    fun `storage management and cleanup search open the same settings page`() {
        for (sideload in listOf(false, true)) {
            for (term in listOf("存储空间管理", "分类占用", "清理缓存", "quick delete")) {
                val hit = SettingsIndex.search(term, sideload, false).single { it.id == "storage-space-management" }
                assertEquals(STORAGE_SPACE_ROUTE, settingsCategoryRoute(hit.categoryId))
            }
        }
    }

    @Test
    fun `unified trash is a direct search destination in both editions`() {
        for (sideload in listOf(false, true)) {
            for (term in listOf("回收站", "recycle bin", "会议 恢复", "permanent deletion", "待办")) {
                val hit = SettingsIndex.search(term, sideload, false).single { it.id == "trash-view" }
                assertEquals(UNIFIED_TRASH_ROUTE, settingsCategoryRoute(hit.categoryId))
            }
        }
    }

    @Test
    fun `automation is searchable and opens directly from office`() {
        val category = SettingsIndex.groups.single { it.id == "office" }.categories.single { it.id == "automation" }
        assertEquals("automation", category.route)
        assertEquals("automation-open", SettingsIndex.search("补跑", false, false).single().id)
    }

    @Test
    fun `interpretation defaults are searchable under office`() {
        val office = SettingsIndex.groups.single { it.id == "office" }
        assertEquals("settings/interpret", office.categories.single { it.id == "interpret" }.route)
        listOf("同声传译", "interpretation", "同传时长").forEach { term ->
            assertTrue(SettingsIndex.search(term, false, false).any { it.categoryId == "interpret" })
        }
    }

    @Test
    fun `local image generation is searchable alongside online media`() {
        val group = SettingsIndex.groups.single { it.id == "conversation" }
        assertEquals("settings/local-image", group.categories.single { it.id == "local-image" }.route)
        for (term in listOf("端侧图片生成", "model import", "Qwen-Image-2.1", "Turbo")) {
            assertTrue(SettingsIndex.search(term, false, false).any { it.categoryId == "local-image" }, term)
        }
    }

    @Test
    fun `image OCR and model settings are searchable under office`() {
        val office = SettingsIndex.groups.single { it.id == "office" }
        assertEquals("settings/ocr", office.categories.single { it.id == "ocr" }.route)
        assertEquals(setOf("ocr-workspace"), SettingsIndex.search("OCR", false, false)
            .filter { it.categoryId == "ocr" }.map { it.id }.toSet())
    }

    @Test
    fun `lab is searchable only in debug under developer settings in both editions`() {
        for (sideload in listOf(false, true)) {
            for (query in listOf("实验室", "model lab")) {
                val lab = SettingsIndex.search(query, sideload, false, debug = true).single { it.id == "lab" }
                assertEquals("development", lab.categoryId)
                assertEquals("settings/development", settingsCategoryRoute(lab.categoryId))
                assertTrue(SettingsIndex.search(query, sideload, false, debug = false).none { it.id == "lab" })
            }
            assertEquals(sideload, SettingsIndex.search("APK", sideload, false).any { it.id == "apk-enable" })
        }
    }

    @Test
    fun `mail is hidden from settings and search`() {
        assertTrue(SettingsIndex.groups.flatMap { it.categories }.none { it.id == "mail" })
        for (query in listOf("邮件", "Outlook", "mail")) {
            assertTrue(SettingsIndex.search(query, true, true).none { it.categoryId == "mail" }, query)
        }
    }

    @Test
    fun `semantic downloads and index go to their respective pages`() {
        val model = SettingsIndex.search("BGE", false, false).single { it.id == "semantic-model" }
        val index = SettingsIndex.search("语义检索", false, false).single { it.id == "semantic-index" }
        assertEquals("local-models", model.categoryId)
        assertEquals("storage", index.categoryId)
    }

    @Test
    fun `legacy category ids and model route alias resolve`() {
        val legacy = "setup models chat appearance search voice media tools cloud permissions storage development advanced diagnostics about"
        legacy.split(' ').forEach { assertNotNull(SettingsIndex.category(it), it) }
        assertEquals("model-downloads", settingsCategoryRoute("models"))
        assertEquals("model-downloads", settingsCategoryRoute("model-downloads"))
        assertEquals("providers", settingsCategoryRoute("providers"))
        assertEquals("assistants", settingsCategoryRoute("assistants"))
    }

    @Test
    fun `search finds quota Termux voices and glow by individual setting`() {
        fun results(query: String) = SettingsIndex.search(query, true, true).map { it.id }.toSet()
        assertTrue(results("配额").containsAll(listOf("quota-enabled", "quota-budget", "quota-calls", "quota-daily-bytes")))
        assertTrue(results("Termux").containsAll(listOf("termux-authorize", "termux-download", "termux-permission")))
        assertTrue(results("音色").containsAll(listOf("qwen-voice", "tts-download", "tts-voice")))
        assertTrue(results("光效").containsAll(listOf("run-glow", "glow-intensity", "home-glow")))
        assertEquals(setOf("glow-intensity"), results("  GLOW   intensity  "))
        assertTrue(results("   ").isEmpty())
    }

    @Test
    fun `Deepy is searchable under appearance in both editions`() {
        for (sideload in listOf(false, true)) {
            val item = SettingsIndex.search("Deepy", sideload, false).single { it.id == "chat-pet" }
            assertEquals("appearance", item.categoryId)
            assertEquals("settings/appearance", settingsCategoryRoute(item.categoryId))
        }
    }

    @Test
    fun `appearance mode tools and provider parameters are searchable with their navigation icons`() {
        val cases = listOf(
            Triple("liquid-glass", "settings/appearance", listOf("液态玻璃", "liquid glass", "折光")),
            Triple("geek-tools", "settings/advanced", listOf("模式工具", "tool allowlist", "工具搜索", "geek tools")),
            Triple("standard-tools", "settings/advanced", listOf("标准工具", "standard tools")),
            Triple("minimal-tools", "settings/advanced", listOf("极简工具", "minimal tools")),
            Triple("provider-parameters", "providers", listOf("供应商参数", "temperature", "generation parameters", "top_p")),
        )
        for ((id, route, terms) in cases) {
            for (term in terms) {
                val item = SettingsIndex.search(term, sideload = false, deepSeekConfigured = false).single { it.id == id }
                assertEquals(route, SettingsIndex.routeFor(item), term)
                assertEquals(SettingsIndex.iconFor(item), SettingsIndex.homeIcon("setting-$id"), term)
            }
        }
        val files = SettingsIndex.groups.single { it.id == "files" }
        assertEquals(listOf("storage", "storage-space", "trash"), files.categories.map { it.id })
    }

    @Test
    fun `location notes are resolved for conditional items`() {
        val withNotes = SettingsIndex.items.filter { it.locationNoteRes != null }
        assertTrue(withNotes.isNotEmpty(), "Should have items with location notes")
        val noteIds = setOf(
            "download-partials", "search-endpoint", "search-key", "provider-parameters",
            "geek-prompt", "geek-skills", "standard-tools", "minimal-tools", "geek-tools", "custom-skills",
            "mcp-test", "mcp-disabled", "quota-reserve", "quota-calls", "quota-single-bytes",
            "quota-daily-bytes", "delete-chat"
        )
        withNotes.forEach { item ->
            assertTrue(noteIds.contains(item.id), "${item.id} has location note but not in expected set")
        }
        val allNoteIds = withNotes.map { it.id }.toSet()
        assertTrue(allNoteIds.containsAll(noteIds), "Some expected notes are missing: ${noteIds.subtract(allNoteIds)}")
    }

    @Test
    fun `search finds A-class items by new title and preserved keywords`() {
        fun results(query: String) = SettingsIndex.search(query, false, false).map { it.id }.toSet()

        // media-t2i: new title "文生图", preserved keyword "默认模型"
        assertTrue(results("文生图").contains("media-t2i"))
        assertTrue(results("默认模型").contains("media-t2i"))

        // media-i2i: new title "图生图"
        assertTrue(results("图生图").contains("media-i2i"))

        // media-t2v: new title "文生视频"
        assertTrue(results("文生视频").contains("media-t2v"))

        // media-i2v: new title "图生视频"
        assertTrue(results("图生视频").contains("media-i2v"))

        // media-r2v: new title "参考生视频"
        assertTrue(results("参考生视频").contains("media-r2v"))

        // media-key: new title "替换 API Key（留空保留）", preserved keyword "媒体 API Key"
        assertTrue(results("替换").contains("media-key"))
        assertTrue(results("媒体").contains("media-key"))

        // media-templates: new title "展开五种模式的接口模板", preserved keyword "JSON 模板"
        assertTrue(results("展开").contains("media-templates"))
        assertTrue(results("JSON").contains("media-templates"))

        // quota-remaining: new title "今日实际剩余"
        assertTrue(results("今日实际剩余").contains("quota-remaining"))

        assertTrue(results("说话人").contains("speaker-prepare"))

        // provider-config: new title "在线供应商"
        assertTrue(results("在线供应商").contains("provider-config"))
    }
}
