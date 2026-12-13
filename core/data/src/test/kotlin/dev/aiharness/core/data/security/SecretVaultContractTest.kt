package dev.aiharness.core.data.security

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SecretVault 的契约测试，用内存实现跑（真实 Keystore 实现要 Android 设备）。
 *
 * 价值在于：上层（供应商表单、适配器）只依赖接口，这些语义一旦被某个实现破坏，
 * 这里会先红。真机上的 KeystoreSecretVault 另由 androidTest 覆盖（M1 补）。
 */
class SecretVaultContractTest {

    /** 内存实现：语义与 Keystore 版一致，只是不落盘。 */
    private class InMemoryVault : SecretVault {
        val map = LinkedHashMap<String, String>()
        override suspend fun put(keyRef: String, secret: String) {
            require(keyRef.isNotBlank()) { "keyRef 不能为空" }
            map[keyRef] = secret
        }
        override suspend fun get(keyRef: String): String? = map[keyRef]
        override suspend fun delete(keyRef: String) { map.remove(keyRef) }
        override suspend fun contains(keyRef: String): Boolean = map.containsKey(keyRef)
    }

    @Test
    fun `写入后能原样读回`() = runBlocking {
        val vault = InMemoryVault()
        val ref = vault.newKeyRef()
        vault.put(ref, "sk-abc123")
        assertEquals("sk-abc123", vault.get(ref))
        assertTrue(vault.contains(ref))
    }

    @Test
    fun `未配置的引用返回 null 而不是抛异常`() = runBlocking {
        val vault = InMemoryVault()
        assertNull(vault.get("k_does_not_exist"))
        assertFalse(vault.contains("k_does_not_exist"))
    }

    @Test
    fun `删除后读不到`() = runBlocking {
        val vault = InMemoryVault()
        val ref = vault.newKeyRef()
        vault.put(ref, "secret")
        vault.delete(ref)
        assertNull(vault.get(ref))
        assertFalse(vault.contains(ref))
    }

    @Test
    fun `同一引用覆盖写入取最新值`() = runBlocking {
        val vault = InMemoryVault()
        val ref = vault.newKeyRef()
        vault.put(ref, "old")
        vault.put(ref, "new")
        assertEquals("new", vault.get(ref))
        assertEquals(1, vault.map.size)
    }

    @Test
    fun `空白引用被拒绝`() = runBlocking {
        val vault = InMemoryVault()
        listOf("", " ", "\t").forEach { bad ->
            val threw = runCatching { vault.put(bad, "x") }.isFailure
            assertTrue(threw, "空白 keyRef [$bad] 应被拒绝")
        }
    }

    @Test
    fun `引用名唯一且不含供应商信息`() {
        val vault = InMemoryVault()
        val refs = (1..200).map { vault.newKeyRef() }
        assertEquals(200, refs.toSet().size, "引用名必须唯一")
        refs.forEach { ref ->
            assertTrue(ref.startsWith("k_"), "引用名应带 k_ 前缀：$ref")
            assertFalse(ref.contains("-"), "引用名不应含连字符（UUID 已去掉）：$ref")
            // 引用名本身不该泄露任何业务信息。
            listOf("openai", "anthropic", "http", "api", "key", "sk-").forEach { leak ->
                assertFalse(ref.lowercase().contains(leak), "引用名泄露了 [$leak]：$ref")
            }
        }
        assertNotEquals(refs[0], refs[1])
    }
}