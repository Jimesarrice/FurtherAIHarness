package dev.aiharness.core.data.repo

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.data.settings.ProviderGenerationOptions
import dev.aiharness.core.data.settings.ProviderGenerationSettings
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RepositoriesTest {

    private lateinit var db: AiHarnessDatabase
    private lateinit var vault: FakeVault
    private lateinit var providers: ProviderRepository
    private lateinit var sessions: SessionRepository
    private var now = 100L

    private class FakeVault : SecretVault {
        val values = mutableMapOf<String, String>()
        private var counter = 0

        override suspend fun put(keyRef: String, secret: String) {
            values[keyRef] = secret
        }

        override suspend fun get(keyRef: String): String? = values[keyRef]

        override suspend fun delete(keyRef: String) {
            values.remove(keyRef)
        }

        override suspend fun contains(keyRef: String): Boolean = keyRef in values

        override fun newKeyRef(): String = "k_test_${counter++}"
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AiHarnessDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vault = FakeVault()
        providers = ProviderRepository(db.providerDao(), db.modelDao(), vault) { now }
        sessions = SessionRepository(db.sessionDao()) { now }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `provider secret goes to vault and database stores only keyRef`() = runBlocking {
        val saved = providers.save(
            name = "本地 Ollama",
            apiType = ProviderRepository.API_OPENAI,
            baseUrl = "http://127.0.0.1:11434/v1/",
            apiKey = "sk-super-secret",
        )

        assertEquals("http://127.0.0.1:11434/v1", saved.baseUrl)
        assertNotEquals("sk-super-secret", saved.keyRef)
        assertEquals("sk-super-secret", vault.values[saved.keyRef])
        assertEquals("sk-super-secret", providers.apiKeyFor(saved))

        // 序列化到 DB 的整行不含明文（toString 覆盖全部字段）
        assertFalse(saved.toString().contains("sk-super-secret"))
    }

    @Test
    fun `blank api key on update preserves existing secret`() = runBlocking {
        val saved = providers.save("P", ProviderRepository.API_OPENAI, "https://api.example.com/v1", "sk-1")
        val updated = providers.save(
            name = "P2",
            apiType = ProviderRepository.API_ANTHROPIC,
            baseUrl = "https://api.example.com/v1",
            apiKey = "  ",
            id = saved.id,
        )

        assertEquals(saved.keyRef, updated.keyRef)
        assertEquals("sk-1", vault.values[updated.keyRef])
        assertEquals("P2", updated.name)
        assertEquals(ProviderRepository.API_ANTHROPIC, updated.apiType)
    }

    @Test
    fun `a changed API base unlinks old credentials and headers while invalidating stale snapshots`() = runBlocking {
        val saved = providers.save(
            "P", ProviderRepository.API_OPENAI, "https://api.example.com/v1", "original",
            headersJson = "{\"x-fixture\":\"kept-on-original-address\"}",
        )
        val sameAddress = providers.save("Updated", ProviderRepository.API_OPENAI_RESPONSES,
            "https://api.example.com/v1/", id = saved.id)
        assertEquals("original", providers.apiKeyFor(sameAddress))
        assertEquals(saved.headersJson, sameAddress.headersJson)

        val changed = providers.save("Updated", ProviderRepository.API_GEMINI,
            "https://api.example.com/another-path", id = saved.id)
        assertEquals(saved.id, changed.id)
        assertEquals("{}", changed.headersJson)
        assertNull(changed.keyRef)
        assertNull(providers.apiKeyFor(sameAddress))
        assertNull(vault.values[saved.keyRef])

        val replacement = providers.save("Updated", ProviderRepository.API_GEMINI,
            changed.baseUrl, "replacement", id = changed.id)
        assertNotEquals(saved.keyRef, replacement.keyRef)
        assertEquals("replacement", providers.apiKeyFor(replacement))
        assertNull(providers.apiKeyFor(saved))
    }

    @Test
    fun `generation preferences survive datastore reopen and stay separate from provider headers`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.filesDir, "provider-generation-${UUID.randomUUID()}.preferences_pb")
        suspend fun withRepository(block: suspend (ProviderRepository) -> Unit) {
            val job = Job()
            try {
                val dataStore = PreferenceDataStoreFactory.create(scope = CoroutineScope(job), produceFile = { file })
                block(ProviderRepository(db.providerDao(), db.modelDao(), vault,
                    generationSettings = ProviderGenerationSettings(dataStore)))
            } finally {
                job.cancelAndJoin()
            }
        }

        val base = "https://api.example.com/v1"
        val options = ProviderGenerationOptions(temperature = 0f, topP = 0.9f, presencePenalty = 0f, seed = 0)
        val saved = providers.save("First", ProviderRepository.API_OPENAI_CHAT_COMPLETIONS, base, "fixture", headersJson = "{\"x-test\":\"value\"}")
        val other = providers.save("Other", ProviderRepository.API_OPENAI, base)
        try {
            withRepository { repository ->
                assertEquals(ProviderGenerationOptions(), repository.byId(saved.id)?.generationOptions)
                repository.save(saved.name, saved.apiType, base, id = saved.id) { options }
                assertEquals(options, repository.observeProviders().first().single { it.id == saved.id }.generationOptions)
                assertEquals(ProviderGenerationOptions(), db.providerDao().byId(saved.id)?.generationOptions)
                assertEquals(saved.headersJson, db.providerDao().byId(saved.id)?.headersJson)
            }
            withRepository { repository ->
                assertEquals(options, repository.byId(saved.id)?.generationOptions)
                assertEquals(ProviderGenerationOptions(), repository.byId(other.id)?.generationOptions)
                repository.save(saved.name, saved.apiType, base, id = saved.id) { ProviderGenerationOptions() }
                assertEquals(ProviderGenerationOptions(), repository.byId(saved.id)?.generationOptions)
                repository.save(saved.name, saved.apiType, base, id = saved.id) { options }
                repository.delete(saved)
                repository.save(saved.name, saved.apiType, base, id = saved.id)
                assertEquals(ProviderGenerationOptions(), repository.byId(saved.id)?.generationOptions)
            }
        } finally {
            file.delete()
        }
        Unit
    }

    @Test
    fun `clear and delete remove secrets and cascade models`() = runBlocking {
        val saved = providers.save("P", ProviderRepository.API_OPENAI, "https://api.example.com/v1", "sk-1")
        db.modelDao().insert(
            ModelEntity(
                id = "m1",
                providerId = saved.id,
                modelId = "gpt-x",
                displayName = "GPT-X",
                addedAt = now,
            )
        )
        assertEquals(1, providers.observeModels(saved.id).first().size)

        providers.clearApiKey(saved)
        assertNull(vault.values[saved.keyRef])
        assertNull(db.providerDao().byId(saved.id)?.keyRef)

        providers.delete(db.providerDao().byId(saved.id)!!)
        assertNull(db.providerDao().byId(saved.id))
        assertTrue(providers.observeModels(saved.id).first().isEmpty(), "外键 CASCADE 应清理模型")
    }

    @Test
    fun `invalid provider input is rejected`() = runBlocking {
        val failures = listOf(
            runCatching { providers.save("", ProviderRepository.API_OPENAI, "https://x/v1", null) },
            runCatching { providers.save("P", "grpc", "https://x/v1", null) },
            runCatching { providers.save("P", ProviderRepository.API_OPENAI, "ftp://x", null) },
        )
        assertTrue(failures.all { it.isFailure })
    }

    @Test
    fun `session lifecycle create rename model touch delete`() = runBlocking {
        val s = sessions.create("新会话", modelRef = "m1")
        assertEquals("新会话", s.title)
        assertEquals("m1", s.modelRef)
        assertEquals(1, sessions.observeAll().first().size)

        now = 200L
        sessions.rename(s.id, "改了标题")
        sessions.setModel(s.id, null)
        sessions.touch(s.id)
        val after = sessions.byId(s.id)!!
        assertEquals("改了标题", after.title)
        assertNull(after.modelRef)
        assertEquals(200L, after.updatedAt)

        sessions.delete(s.id)
        assertNull(sessions.byId(s.id))
    }

    @Test
    fun `conditional title update never overwrites a manual rename`() = runBlocking {
        val s = sessions.create("新会话", modelRef = "m1")
        assertEquals(1, sessions.renameIf(s.id, "新会话", "临时标题"))
        now = 200L
        sessions.rename(s.id, "手动标题")
        now = 300L
        assertEquals(0, sessions.renameIf(s.id, "临时标题", "生成标题"))
        val saved = sessions.byId(s.id)!!
        assertEquals("手动标题", saved.title)
        assertEquals(200L, saved.updatedAt)
        assertEquals("m1", saved.modelRef)
    }

    @Test
    fun `blank title falls back to placeholder`() = runBlocking {
        val s = sessions.create("   ")
        assertEquals("新会话", s.title)
    }
    @Test
    fun `overlapping session updates preserve independent fields`() = runBlocking {
        val session = sessions.create("before")
        val rename = async(Dispatchers.IO) { sessions.rename(session.id, "after") }
        val model = async(Dispatchers.IO) { sessions.setModel(session.id, "local:model.gguf") }
        rename.await()
        model.await()
        val saved = sessions.byId(session.id)!!
        assertEquals("after", saved.title)
        assertEquals("local:model.gguf", saved.modelRef)
    }

    @Test
    fun `draft cleanup is conditional and never removes existing messages`() = runBlocking {
        val empty = sessions.create("新会话", temporary = true)
        sessions.deleteEmptyTemporary(empty.id)
        assertNull(sessions.byId(empty.id))
        val draft = sessions.create("新会话", temporary = true)
        val text = "草稿\n带空格  "
        sessions.setDraft(draft.id, text)
        sessions.deleteEmptyTemporary(draft.id)
        assertEquals(text, sessions.byId(draft.id)?.draftText)
        sessions.setDraft(draft.id, "")
        db.eventDao().insert(dev.aiharness.core.data.db.EventEntity(
            sessionId = draft.id, seq = 0, type = "user/message", payloadJson = "{}", createdAt = now,
        ))
        sessions.deleteEmptyTemporary(draft.id)
        assertTrue(sessions.byId(draft.id) != null)
        val whitespace = sessions.create("新会话", temporary = true)
        sessions.setDraft(whitespace.id," \n\t\r ")
        sessions.deleteEmptyTemporary(whitespace.id)
        assertNull(sessions.byId(whitespace.id))
        val old = sessions.create("原有空对话")
        sessions.deleteEmptyTemporary(old.id)
        assertTrue(sessions.byId(old.id) != null)
    }

}
