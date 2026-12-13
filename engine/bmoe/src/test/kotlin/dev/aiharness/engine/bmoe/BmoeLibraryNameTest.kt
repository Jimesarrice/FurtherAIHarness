package dev.aiharness.engine.bmoe

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BmoeLibraryNameTest {
    @Test
    fun `selects server libraries CPU variants and NDK runtime`() {
        listOf(
            "libbmoe-server.so",
            "libbmoe-llama.so",
            "libbmoe-ggml-base.so",
            "libggml-cpu-android_armv8.2_1.so",
            "libggml-cpu-android_armv9.2_2.so",
            "libc++_shared.so",
        ).forEach { assertTrue(it, isBmoeLibraryName(it)) }
    }

    @Test
    fun `excludes toolchain and local engine libraries and other nonmatches`() {
        listOf(
            "libjpeg.so",
            "libz.so",
            "libpng16.so",
            "libturbojpeg.so",
            "libllama.so",
            "libggml.so",
            "libggml-cpu.so",
            "libbmoe.so",
            "libbmoe-server.so.bak",
            "libggml-cpu-android_armv8.2_1.txt",
            "libc++_shared.so.1",
        ).forEach { assertFalse(it, isBmoeLibraryName(it)) }
    }
}
