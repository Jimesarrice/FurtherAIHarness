package dev.aiharness.core.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * DataStore 设置读写。
 *
 * 每个测试用**独立文件**建 DataStore，不走 SettingsStore.create 的进程级单例 ——
 * 否则测试之间会互相污染，红了也不知道是谁写坏的。
 *
 * Robolectric 固定 API 34：影子 SQLite/文件系统行为稳定且依赖已缓存，
 * 不随 targetSdk 漂移。与真机 API 36 的差异属已知验证缺口（见交付报告）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsStoreTest {

    private lateinit var context: Context
    private lateinit var raw: DataStore<Preferences>
    private lateinit var store: SettingsStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val file = File(context.filesDir, "test-${UUID.randomUUID()}.preferences_pb")
        raw = PreferenceDataStoreFactory.create(produceFile = { file })
        store = SettingsStore(raw)
    }

    @Test
    fun `Deepy defaults off and both switch values survive datastore reopen`() = runBlocking {
        val file = File(context.filesDir, "deepy-${UUID.randomUUID()}.preferences_pb")

        suspend fun openStore(check: suspend (SettingsStore) -> Unit) {
            val job = Job()
            try {
                val dataStore = PreferenceDataStoreFactory.create(scope = CoroutineScope(job), produceFile = { file })
                check(SettingsStore(dataStore))
            } finally {
                job.cancelAndJoin()
            }
        }

        try {
            openStore { settings ->
                assertEquals(false, settings.settings.first().chatPetEnabled)
                settings.setChatPetEnabled(true)
            }
            openStore { settings ->
                assertEquals(AppSettings.DEFAULT.copy(chatPetEnabled = true), settings.settings.first())
                settings.setChatPetEnabled(false)
            }
            openStore { settings -> assertEquals(AppSettings.DEFAULT, settings.settings.first()) }
        } finally {
            file.delete()
        }
        Unit
    }

    @Test
    fun `liquid glass defaults off and preserves both values across datastore reopen`() = runBlocking {
        val file = File(context.filesDir, "glass-${UUID.randomUUID()}.preferences_pb")
        suspend fun withStore(check: suspend (SettingsStore) -> Unit) {
            val job = Job()
            try {
                val dataStore = PreferenceDataStoreFactory.create(scope = CoroutineScope(job), produceFile = { file })
                check(SettingsStore(dataStore))
            } finally {
                job.cancelAndJoin()
            }
        }
        try {
            withStore { store ->
                assertEquals(false, store.settings.first().liquidGlassEnabled)
                store.setThemeMode("dark")
                store.setLiquidGlassEnabled(true)
            }
            withStore { store ->
                assertEquals(AppSettings.DEFAULT.copy(themeMode = "dark", liquidGlassEnabled = true), store.settings.first())
                store.setLiquidGlassEnabled(false)
            }
            withStore { store -> assertEquals(AppSettings.DEFAULT.copy(themeMode = "dark"), store.settings.first()) }
        } finally {
            file.delete()
        }
        Unit
    }

    @Test
    fun `session display settings persist across datastore reopen`() = runBlocking {
        val file = File(context.filesDir, "session-list-${UUID.randomUUID()}.preferences_pb")
        val firstJob = kotlinx.coroutines.Job()
        val secondJob = kotlinx.coroutines.Job()
        try {
            val first = SettingsStore(PreferenceDataStoreFactory.create(scope = kotlinx.coroutines.CoroutineScope(firstJob), produceFile = { file }))
            assertEquals(SessionListPreferences(), first.sessionListPreferences.first())
            first.setSessionGroupingEnabled(false)
            first.setFlatSessionSort(FlatSessionSort.MANUAL)
            first.setSessionGroupCollapsed("group-a", true)
            first.setSessionGroupCollapsed("group-b", true)
            first.setSessionGroupCollapsed("group-a", false)
            firstJob.cancel()
            firstJob.join()

            val rawReopened = PreferenceDataStoreFactory.create(scope = kotlinx.coroutines.CoroutineScope(secondJob), produceFile = { file })
            val reopened = SettingsStore(rawReopened)
            assertEquals(SessionListPreferences(false, FlatSessionSort.MANUAL, setOf("group-b")), reopened.sessionListPreferences.first())
            reopened.setSessionGroupingEnabled(true)
            assertEquals(SessionListPreferences(true, FlatSessionSort.MANUAL, setOf("group-b")), reopened.sessionListPreferences.first())
            rawReopened.edit { it[androidx.datastore.preferences.core.stringPreferencesKey("session_flat_sort")] = "unknown" }
            assertEquals(SessionListPreferences(true, FlatSessionSort.RECENT, setOf("group-b")), reopened.sessionListPreferences.first())
        } finally {
            firstJob.cancel()
            secondJob.cancel()
            firstJob.join()
            secondJob.join()
            file.delete()
        }
    }

    @Test
    fun `provider and model reorder and defaults survive reopening settings`() = runBlocking {
        assertEquals(ProviderPreferences(), store.providerPreferences.first())
        val prior = store.settings.first()
        store.saveProviderOrder(listOf("b", "a"))
        store.saveModelOrder("a", listOf("a2", "a1"))
        store.setProviderDefault("a", "a2")
        val reopened = SettingsStore(raw)
        val preferences = reopened.providerPreferences.first()
        assertEquals(listOf("b", "a"), preferences.providerOrder)
        assertEquals(listOf("a2", "a1"), preferences.modelOrders["a"])
        assertEquals("a", preferences.defaultProviderId)
        assertEquals("a2", preferences.defaultModelId)
        val models = listOf("a1", "b1", "a2", "c1", "a3").mapIndexed { order, id ->
            dev.aiharness.core.data.db.ModelEntity(id, id.take(1), id, id, addedAt = order.toLong())
        }
        val providerIds = listOf("a", "b", "c")
        assertEquals(models, ProviderPreferences().orderModels(models, providerIds))
        assertEquals(listOf("b1", "a2", "a1", "a3", "c1"), preferences.orderModels(models, providerIds).map { it.id })
        assertEquals(listOf("a2", "b1", "a1", "c1", "a3"),
            preferences.copy(providerOrder = emptyList()).orderModels(models, providerIds).map { it.id })
        assertEquals(prior, reopened.settings.first())
        reopened.setProviderDefault("b")
        assertEquals("b", store.providerPreferences.first().defaultProviderId)
        assertNull(store.providerPreferences.first().defaultModelId)
    }

    @Test
    fun `privacy defaults safely and previous settings survive changing privacy`() = runBlocking {
        store.setInterpretRoute(InterpretRoutePreference.ALTERNATE_CLOUD)
        store.setCloudDictationEnabled(true)
        store.setDefaultDictationRoute(DictationRoutePreference.CLOUD_SENTENCES)
        store.setTtsBackend("qwen3-local")
        val previous = SettingsStore(raw).settings.first()
        assertEquals(LocalContentPrivacy.ALLOW, previous.localContentPrivacy)
        assertEquals(true, previous.meetingCloudAudioEnabled)
        assertEquals(true, SettingsStore(raw).cloudDictationEnabled.first())
        for ((revision, mode) in LocalContentPrivacy.entries.withIndex()) {
            store.setLocalContentPrivacy(mode)
            store.setMeetingCloudAudioEnabled(false)
            val reopened = SettingsStore(raw)
            assertEquals(previous.copy(
                localContentPrivacy = mode,
                meetingCloudAudioEnabled = false,
                localContentPrivacyRevision = revision.toLong() + 1,
                localContentPrivacyExplicit = true,
            ), reopened.settings.first())
            assertEquals(InterpretRoutePreference.ALTERNATE_CLOUD, reopened.interpretSettings.first().route)
        }
        assertEquals(LocalContentPrivacy.ASK, LocalContentPrivacy.fromStorage("unknown"))
    }

    @Test
    fun `selecting the default Allow persists an explicit choice on reopen`() = runBlocking {
        val before = store.settings.first()
        assertEquals(LocalContentPrivacy.ALLOW, before.localContentPrivacy)
        assertEquals(false, before.localContentPrivacyExplicit)

        store.setLocalContentPrivacy(LocalContentPrivacy.ALLOW)
        val reopened = SettingsStore(raw)
        val selected = reopened.settings.first()
        assertEquals(before.copy(localContentPrivacyExplicit = true, localContentPrivacyRevision = 1), selected)

        reopened.setLocalContentPrivacy(LocalContentPrivacy.ALLOW)
        assertEquals(selected, SettingsStore(raw).settings.first())
    }

    @Test
    fun `explicit legacy ASK is retained and read failure is local only`() = runBlocking {
        assertEquals(LocalContentPrivacy.ALLOW, store.settings.first().localContentPrivacy)
        raw.edit { it[androidx.datastore.preferences.core.stringPreferencesKey("local_content_privacy")] = "ask" }
        val legacy = SettingsStore(raw).settings.first()
        assertEquals(LocalContentPrivacy.ASK, legacy.localContentPrivacy)
        assertEquals(true, legacy.localContentPrivacyExplicit)
        val unreadable = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> by raw {
            override val data = kotlinx.coroutines.flow.flow<androidx.datastore.preferences.core.Preferences> {
                throw java.io.IOException("fixture read failure")
            }
        }
        val failed = SettingsStore(unreadable).settings.first()
        assertEquals(LocalContentPrivacy.LOCAL_ONLY, failed.localContentPrivacy)
        assertEquals(false, failed.localContentPrivacyReadable)
    }

    @Test
    fun `image license is default off independently persisted and revocable`() = runBlocking {
        assertEquals(false, store.localImageNonCommercial.first())
        store.setLocalImageNonCommercial(true)
        assertEquals(true, SettingsStore(raw).localImageNonCommercial.first())
        store.setLocalImageNonCommercial(false)
        assertEquals(false, SettingsStore(raw).localImageNonCommercial.first())
    }

    @Test
    fun `interpretation defaults are compatible and persist independently`() = runBlocking {
        val previous = store.settings.first()
        assertEquals(InterpretSettings(), store.interpretSettings.first())
        raw.edit { it[androidx.datastore.preferences.core.stringPreferencesKey("interpret_default_pair")] = "EN_ZH" }
        assertEquals(InterpretPair.ZH_EN, store.interpretSettings.first().pair)
        store.setInterpretPair(InterpretPair.EN_JA)
        store.setInterpretRoute(InterpretRoutePreference.ALTERNATE_CLOUD)
        store.setInterpretMaxMinutes(12)
        val reopened = SettingsStore(raw)
        assertEquals(InterpretSettings(InterpretPair.EN_JA, InterpretRoutePreference.ALTERNATE_CLOUD, 12),
            reopened.interpretSettings.first())
        kotlin.test.assertFailsWith<IllegalArgumentException> { store.setInterpretMaxMinutes(0) }
        assertEquals(previous, reopened.settings.first())
    }

    @Test
    fun `Qwen音色独立持久化并保留在线音色`() = runBlocking {
        store.setTtsVoice("alloy")
        store.setQwenTtsVoice("serena")
        SettingsStore(raw).settings.test {
            val saved=awaitItem()
            assertEquals("serena",saved.qwenTtsVoice)
            assertEquals("alloy",saved.ttsVoice)
            cancelAndIgnoreRemainingEvents()
        }
        kotlin.test.assertFailsWith<IllegalArgumentException>{store.setQwenTtsVoice("not-a-voice")}
        Unit
    }

    @Test
    fun `对话语音配置原子更新且无效参数不产生部分变更`() = runBlocking {
        val before=store.settings.first()
        kotlin.test.assertFailsWith<IllegalArgumentException>{store.configureTts(backend="qwen3-local",localVoice="invalid")}
        assertEquals(before,store.settings.first())
        store.configureTts("qwen3-local","vivian","alloy","tts-1","configured-provider")
        val updated=store.settings.first()
        assertEquals("qwen3-local",updated.ttsBackend);assertEquals("vivian",updated.qwenTtsVoice)
        assertEquals("alloy",updated.ttsVoice);assertEquals("tts-1",updated.ttsModel);assertEquals("configured-provider",updated.audioProviderId)
    }

    @Test fun `online synthesis must be selected even when a provider is configured`() = runBlocking {
        val before = store.settings.first()
        assertEquals("online", before.ttsBackend)
        assertEquals(false, before.ttsBackendExplicit)
        store.configureTts(providerId = "configured-provider")
        assertEquals(false, SettingsStore(raw).settings.first().ttsBackendExplicit)
        store.setTtsBackend("online")
        assertEquals(true, SettingsStore(raw).settings.first().ttsBackendExplicit)
    }

    @Test
    fun `default route survives reopening the datastore without granting cloud consent`() = runBlocking {
        val file = File(context.filesDir, "route-${UUID.randomUUID()}.preferences_pb")
        suspend fun <T> open(block: suspend (SettingsStore) -> T): T {
            val job = kotlinx.coroutines.SupervisorJob()
            val scope = kotlinx.coroutines.CoroutineScope(job + kotlinx.coroutines.Dispatchers.IO)
            return try {
                block(SettingsStore(PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })))
            } finally {
                job.cancel()
                job.join()
            }
        }
        open {
            assertEquals(DictationRoutePreference.SYSTEM, it.settings.first().defaultDictationRoute)
            it.setDefaultDictationRoute(DictationRoutePreference.CLOUD_SENTENCES)
        }
        open {
            assertEquals(DictationRoutePreference.CLOUD_SENTENCES, it.settings.first().defaultDictationRoute)
            assertEquals(false, it.cloudDictationEnabled.first())
            kotlin.test.assertFailsWith<IllegalArgumentException> {
                it.setDefaultDictationRoute(DictationRoutePreference.CLOUD_REALTIME)
            }
            it.setDefaultDictationRoute(DictationRoutePreference.SENSEVOICE)
        }
        open {
            assertEquals(DictationRoutePreference.SENSEVOICE, it.settings.first().defaultDictationRoute)
            assertEquals(dev.aiharness.core.engine.SpeechInputRoute.LOCAL_SENSEVOICE, it.settings.first().defaultDictationRoute.route)
        }
        Unit
    }

    @Test
    fun `cloud dictation is default off and separate from legacy ASR and TTS settings`() = runBlocking {
        val legacy = store.readAsrSettings()
        val settings = store.settings.first()
        assertEquals(false, store.cloudDictationEnabled.first())
        assertNull(store.readCloudDictationAsrSettings())
        store.setCloudDictationEnabled(true)
        val reopened = SettingsStore(raw)
        assertEquals(true, reopened.cloudDictationEnabled.first())
        assertEquals(legacy, reopened.readCloudDictationAsrSettings())
        assertEquals(settings, reopened.settings.first())
        reopened.setCloudDictationEnabled(false)
        assertEquals(false, store.cloudDictationEnabled.first())
        assertNull(store.readCloudDictationAsrSettings())
    }

    @Test fun `meeting online ASR distinguishes missing preferences from failure`() = runBlocking {
        assertEquals(true, store.settings.first().meetingCloudAudioEnabled)
        val failed = object : DataStore<Preferences> by raw {
            override val data = kotlinx.coroutines.flow.flow<Preferences> { throw java.io.IOException("fixture") }
        }
        val settings = SettingsStore(failed).settings.first()
        assertEquals(false, settings.meetingCloudAudioEnabled)
        assertEquals(LocalContentPrivacy.LOCAL_ONLY, settings.localContentPrivacy)
    }

    @Test
    fun `failed cloud preference read emits false even after a true snapshot`() = runBlocking {
        val failing = object : DataStore<Preferences> by raw {
            override val data = kotlinx.coroutines.flow.flow {
                emit(androidx.datastore.preferences.core.preferencesOf(
                    androidx.datastore.preferences.core.booleanPreferencesKey("chat_cloud_dictation_enabled") to true,
                ))
                throw java.io.IOException("synthetic failure")
            }
        }
        SettingsStore(failing).cloudDictationEnabled.test {
            assertEquals(true, awaitItem())
            assertEquals(false, awaitItem())
            awaitComplete()
        }
    }

    @Test
    fun `空存储读出默认快照`() = runBlocking {
        store.settings.test {
            assertEquals(AppSettings.DEFAULT, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `五个字段各自往返一致`() = runBlocking {
        store.setThemeMode("dark")
        store.setDynamicColor(true)
        store.setLanguage("en")
        store.setContextLimit(32768)
        store.setDefaultThinkingLevel("xhigh")

        store.settings.test {
            val s = awaitItem()
            assertEquals("dark", s.themeMode)
            assertEquals(true, s.dynamicColor)
            assertEquals("en", s.language)
            assertEquals(32768, s.contextLimit)
            assertEquals("xhigh", s.defaultThinkingLevel)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `光效设置独立持久化和回落`() = runBlocking {
        val defaults = store.settings.first()
        assertEquals(true, defaults.runGlowEnabled)
        assertEquals("medium", defaults.runGlowIntensity)
        assertEquals(true, defaults.homeTouchGlowEnabled)

        store.setRunGlowEnabled(false)
        store.setRunGlowIntensity("low")
        store.setHomeTouchGlowEnabled(false)
        val saved = SettingsStore(raw).settings.first()
        assertEquals(false, saved.runGlowEnabled)
        assertEquals("low", saved.runGlowIntensity)
        assertEquals(false, saved.homeTouchGlowEnabled)

        store.setRunGlowIntensity("high")
        kotlin.test.assertFailsWith<IllegalArgumentException> { store.setRunGlowIntensity("invalid") }
        assertEquals("high", SettingsStore(raw).settings.first().runGlowIntensity)
        raw.edit { it[androidx.datastore.preferences.core.stringPreferencesKey("run_glow_intensity")] = "invalid" }
        assertEquals("medium", SettingsStore(raw).settings.first().runGlowIntensity)
    }

    @Test
    fun `写入时越界值被钳制`() = runBlocking {
        store.setContextLimit(0)
        store.settings.test {
            assertEquals(ContextLimit.MIN, awaitItem().contextLimit)
            cancelAndIgnoreRemainingEvents()
        }
        store.setContextLimit(Int.MAX_VALUE)
        store.settings.test {
            assertEquals(ContextLimit.MAX, awaitItem().contextLimit)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `磁盘上的越界旧值在读出时也被钳制`() = runBlocking {
        // 绕过 setter 直接写脏数据，模拟旧版本/手改文件留下的越界值。
        raw.edit { it[intPreferencesKey("context_limit")] = 999_999_999 }
        store.settings.test {
            assertEquals(ContextLimit.MAX, awaitItem().contextLimit)
            cancelAndIgnoreRemainingEvents()
        }
        raw.edit { it[intPreferencesKey("context_limit")] = -5 }
        store.settings.test {
            assertEquals(ContextLimit.MIN, awaitItem().contextLimit)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `默认助手可写入和清除`() = runBlocking {
        store.setDefaultAssistant("assistant-1")
        store.settings.test {
            assertEquals("assistant-1", awaitItem().defaultAssistantId)
            cancelAndIgnoreRemainingEvents()
        }
        store.setDefaultAssistant(null)
        store.settings.test {
            assertNull(awaitItem().defaultAssistantId)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `修改后 Flow 推送新快照`() = runBlocking {
        store.settings.test {
            assertEquals(AppSettings.DEFAULT, awaitItem())
            store.setThemeMode("light")
            assertEquals("light", awaitItem().themeMode)
            store.setLanguage("zh")
            assertEquals("zh", awaitItem().language)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `存储层不擅自改写枚举字符串`() = runBlocking {
        // 校验回落是 UI 层（ThemeMode/Language/ThinkingLevel.fromX）的职责，
        // 存储层原样保存，便于将来加档位时旧数据不被静默篡改。
        store.setThemeMode("solarized")
        store.setDefaultThinkingLevel("ultra")
        store.settings.test {
            val s = awaitItem()
            assertEquals("solarized", s.themeMode)
            assertEquals("ultra", s.defaultThinkingLevel)
            // 但解析出来的枚举一定是安全默认值。
            assertEquals(dev.aiharness.core.engine.ThinkingLevel.DEFAULT, s.thinkingLevelEnum)
            assertEquals(Language.SYSTEM, s.languageEnum)
            cancelAndIgnoreRemainingEvents()
        }
    }
}