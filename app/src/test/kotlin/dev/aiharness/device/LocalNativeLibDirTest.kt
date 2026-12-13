package dev.aiharness.device

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class LocalNativeLibDirTest {
    @Test
    fun keepsLocalCpuAndHexagonLibraries() {
        listOf(
            "libggml.so",
            "libggml-base.so",
            "libggml-cpu.so",
            "libggml-hexagon.so",
            "libggml-htp-v73.so",
            "libggml-htp-v75.so",
            "libaih-ggml-cpu-android_armv8.0_1.so",
        ).forEach { name -> assertTrue(isLocalLibraryName(name), name) }
    }

    @Test
    fun excludesBmoeAndUnrelatedLibraries() {
        listOf(
            "libggml-cpu-android_armv8.0_1.so",
            "libggml-cpu-android_armv9.2_2.so",
            "libbmoe-ggml-base.so",
            "libbmoe-server.so",
            "libjpeg.so",
            "libc++_shared.so",
            "libaiharness_jni.so",
        ).forEach { name -> assertFalse(isLocalLibraryName(name), name) }
    }
}
