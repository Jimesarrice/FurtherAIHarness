package dev.aiharness.core.data.security

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID

/**
 * 密钥保管库（计划书 §6.1：Keystore 加密，配置/日志/导出永不出现明文）。
 *
 * 抽象成接口是为了可测：真实实现依赖 Android Keystore，桌面 JVM 起不来；
 * 上层（供应商表单、适配器）只依赖本接口，单测用内存实现即可覆盖「配置只存引用」这条铁律。
 */
interface SecretVault {
    /** 写入/覆盖一个密钥。keyRef 由 [newKeyRef] 生成，调用方不要自己拼。 */
    suspend fun put(keyRef: String, secret: String)

    /** 读取；不存在返回 null（不抛异常，便于「未配置密钥」的正常分支）。 */
    suspend fun get(keyRef: String): String?

    suspend fun delete(keyRef: String)

    suspend fun contains(keyRef: String): Boolean

    /** 生成一个不透明引用名。刻意不含供应商名/URL，避免引用名本身泄露信息。 */
    fun newKeyRef(): String = "k_" + UUID.randomUUID().toString().replace("-", "")
}

/**
 * 基于 Android Keystore 的实现。
 *
 * 主密钥 AES256_GCM 存 Keystore（硬件支持时不出安全元件）；
 * 偏好键名用 AES256_SIV、值用 AES256_GCM 加密后落应用私有目录。
 * 因此即使有人拿到 xml 文件，也只见密文；数据库里更是只有 keyRef。
 */
class KeystoreSecretVault(context: Context) : SecretVault {

    private val prefs by lazy {
        val app = context.applicationContext
        val masterKey = MasterKey.Builder(app)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            app,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override suspend fun put(keyRef: String, secret: String) {
        require(keyRef.isNotBlank()) { "keyRef 不能为空" }
        // 必须同步 commit：DB 的 keyRef 一旦落库就假定密钥已持久化。
        // apply() 异步写盘，进程在落盘前退出会留下「有 keyRef、无密钥」的坏状态。
        check(prefs.edit().putString(keyRef, secret).commit()) { "密钥写入失败" }
    }

    override suspend fun get(keyRef: String): String? = prefs.getString(keyRef, null)

    override suspend fun delete(keyRef: String) {
        check(prefs.edit().remove(keyRef).commit()) { "密钥删除失败" }
    }

    override suspend fun contains(keyRef: String): Boolean = prefs.contains(keyRef)

    private companion object {
        const val FILE_NAME = "aiharness_secrets"
    }
}

/**
 * 日志脱敏（计划书 §6.1「日志脱敏过滤器」）。
 *
 * 只保留头尾各 2 字符用于人工比对，中间一律打码；长度 ≤8 时全打码，
 * 因为短密钥留头尾等于泄露大半。任何要把密钥写进日志/异常信息的地方都必须先过这里。
 */
object Redactor {
    fun secret(value: String?): String = when {
        value == null -> "<null>"
        value.isEmpty() -> "<empty>"
        value.length <= 8 -> "*".repeat(value.length)
        else -> value.take(2) + "*".repeat(value.length - 4) + value.takeLast(2)
    }
}