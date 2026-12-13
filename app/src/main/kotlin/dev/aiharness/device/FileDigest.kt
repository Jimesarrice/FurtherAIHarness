package dev.aiharness.device

import java.io.File
import java.security.MessageDigest

internal object FileDigest {

    /** 流式 SHA256（小写 hex）；下载完成后校验镜像内容。 */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private const val BUFFER_BYTES = 1024 * 1024
}
