package dev.aiharness.device

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.ModelEntity
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.data.security.KeystoreSecretVault
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 设备侧种子工具：把真实供应商（含密钥）写入 Keystore + Room，供真机走查使用。
 *
 * 密钥不落源码：通过 instrumentation 参数传入：
 *   adb shell am instrument -w \
 *     -e class dev.aiharness.device.SeedProviderDeviceTest \
 *     -e apiKey "..." -e baseUrl "..." -e modelId "..." \
 *     dev.aiharness.debug.test/androidx.test.runner.AndroidJUnitRunner
 *
 * 这不是生产代码；它验证 Keystore 写入/读取 + ProviderRepository 的 keyRef 纪律。
 */
@RunWith(AndroidJUnit4::class)
class SeedProviderDeviceTest {

    @Test
    fun seedProviderWithRealKey() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val apiKey = args.getString("apiKey")
        assumeTrue("缺少 apiKey 参数，跳过设备种子", !apiKey.isNullOrBlank())
        val baseUrl = args.getString("baseUrl") ?: "https://api.nonelinear.com.cn/v1"
        val modelId = args.getString("modelId") ?: "deepseek-v4.1-flash"
        val apiType = args.getString("apiType") ?: ProviderRepository.API_OPENAI
        val providerName = args.getString("providerName") ?: "NoneLinear"
        val providerId = args.getString("providerId") ?: "p-ext-nonelinear"
        val modelEntityId = args.getString("modelEntityId") ?: "m-ext-deepseek-v41-flash"
        val sessionTitle = args.getString("sessionTitle") ?: "外部供应商验证"

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val vault = KeystoreSecretVault(context)
        val db = Room.databaseBuilder(
            context.applicationContext,
            AiHarnessDatabase::class.java,
            AiHarnessDatabase.NAME,
        ).addMigrations(*AiHarnessDatabase.ALL_MIGRATIONS).build()
        try {
            val providers = ProviderRepository(db.providerDao(), db.modelDao(), vault)
            val provider = providers.save(
                name = providerName,
                apiType = apiType,
                baseUrl = baseUrl,
                apiKey = apiKey,
                id = providerId,
            )
            assertTrue("Keystore 读取的密钥应与写入一致", apiKey == providers.apiKeyFor(provider))
            assertTrue(
                "provider 行应已落库",
                db.providerDao().byId(providerId)?.id == providerId,
            )

            db.modelDao().byId(modelEntityId)?.let { db.modelDao().delete(it) }
            db.modelDao().insert(
                ModelEntity(
                    id = modelEntityId,
                    providerId = provider.id,
                    modelId = modelId,
                    displayName = modelId,
                    capabilitiesJson = """{"tools":true,"vision":false,"source":"USER_MANUAL"}""",
                    addedAt = System.currentTimeMillis(),
                )
            )
            // 单测与聊天都依赖外键：先确保 provider 行存在，再建会话。
            SessionRepository(db.sessionDao()).create(sessionTitle, modelRef = modelEntityId)
            Unit
        } finally {
            db.close()
        }
    }
}
