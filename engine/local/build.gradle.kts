// engine/local — Android library：端侧推理引擎（llama.cpp JNI + MoE-SSD 规划）。
// 纯 Kotlin 逻辑（moe/、catalog/、ChunkAssembler 等）不依赖 Android，
// 由 scripts/verify-jvm.sh 在桌面 JVM 上编译并跑单测；
// DeviceProfile.kt 与 native 装载路径只在 Android 构建里生效。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.aiharness.engine.local"
    compileSdk = libs.versions.compileSdk.get().toInt()
    ndkVersion = libs.versions.ndk.get()

    // A supplied jniLibs directory contains the complete runtime and replaces CMake.
    // Resolve paths from the repository root, as for the other native inputs.
    // The app verifies the approved NPU, OpenCL and CPU libraries for sideloadRelease.
    val npuPrebuilt = providers.gradleProperty("aih.npu.prebuilt").orNull
        ?.takeIf(String::isNotBlank)?.let { rootProject.file(it) }

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")

        // 批次四：真机本地部署测试通道（androidTest APK 自带引擎 .so + libc++_shared）。
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // 35B MoE-SSD 与 KleidiAI 只在 arm64 验证过（官方 demo 同口径）。
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                // 双后端切换：-Paih.llama.backend=omni 可回到 llama.cpp-omni 快照。
                // 默认 official：产品本地引擎使用官方 llama.cpp；Qwen4 由独立 bmoe-server 进程承担，
                // 不再依赖本地引擎的 MoE-SSD 能力。official 快照需要 KleidiAI v1.32.0
                // （联网拉取，或 -Paih.kleidiai.src 指向已解压源码）。
                val backend = (project.findProperty("aih.llama.backend") as String?) ?: "official"
                val sourceOverride = (project.findProperty("aih.llama.src") as String?)?.let { rootProject.file(it) }
                val bench = project.findProperty("aih.native.bench") == "true"
                if (npuPrebuilt == null) {
                    targets += "aiharness_jni"
                    // AGP must package the modules even though JNI uses dlopen, not a link dependency.
                    // Discover the targets from the selected snapshot, not a second list of CPU tiers.
                    val source = sourceOverride ?: rootProject.file(
                        if (backend == "omni") "third_party/llama.cpp-omni" else "third_party/llama.cpp",
                    )
                    val manifest = source.resolve("ggml/src/CMakeLists.txt")
                    if (manifest.isFile) {
                        val variants = Regex("""(?m)^\s*ggml_add_cpu_backend_variant\((android_[^\s)]+)""")
                            .findAll(providers.fileContents(layout.file(providers.provider { manifest })).asText.get())
                            .map { "ggml-cpu-${it.groupValues[1]}" }.toSet()
                        check(variants.isNotEmpty()) { "No Android ggml CPU variant targets found in $manifest" }
                        targets += variants
                    }
                    if (bench) targets += "llama-bench"
                }
                arguments += listOf(
                    "-DAIH_LLAMA_BACKEND=$backend",
                    "-DANDROID_STL=c++_shared",
                    // Put bench builds in a separate AGP native output directory.
                    "-DAIH_NATIVE_BENCH=${if (bench) "ON" else "OFF"}",
                )
                // 可选：指向打过构建期补丁的 llama 源（如 scripts/patch-omni-cpu-alloc-only.py
                // 生成的 build/llama-omni-alloc），用于 MoE-SSD 在 Android CPU 上跑通 LES。
                // 不传时行为不变（仍用 third_party 快照）。
                sourceOverride?.let { arguments += "-DAIH_LLAMA_SRC=${it.invariantSeparatorsPath}" }
                // 配合 aih.llama.src：离线构建时指向已解压的 KleidiAI 源，避免 FetchContent 访问 GitHub。
                (project.findProperty("aih.kleidiai.src") as String?)?.let {
                    arguments += "-DAIH_KLEIDIAI_SRC=$it"
                }
                cppFlags += listOf("-std=c++17", "-fexceptions", "-frtti")
            }
        }
    }

    if (npuPrebuilt == null) {
        buildTypes {
            getByName("debug") {
                externalNativeBuild {
                    cmake {
                        // 未优化的 llama.cpp 让 debug 构建中的本地推理几乎不可用，tok/s 测量也不具参考性。
                        arguments += "-DCMAKE_BUILD_TYPE=Release"
                    }
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            // NPU 预编译注入时不挂 cmake path（避免本机 NDK 触发 Hexagon 构建）。
            if (npuPrebuilt == null) {
                path = file("src/main/cpp/CMakeLists.txt")
                version = libs.versions.cmake.get()
            }
        }
    }

    // NPU 预编译 .so 注入（仅 aih.npu.prebuilt 设置时生效）。
    if (npuPrebuilt != null) {
        sourceSets["main"].jniLibs.srcDirs(npuPrebuilt)
    }

    packaging {
        jniLibs {
            // NPU 构建强制提取 native 库（extractNativeLibs=true）。
            // 根因（批次 5 真机实证）：默认 extractNativeLibs=false 时 .so 留在 APK 内按页对齐
            // 直接 mmap 加载——host 库（libaiharness_jni/libggml-hexagon）这样能加载，但 HTP DSP skel
            // （libggml-htp-v81.so）须是真实文件：ggml-hexagon 的 htp_lib_dir() 用 dladdr+目录扫描定位 skel，
            // FastRPC 在 DSP 侧按文件路径加载 skel；.so 困在 APK 里时扫不到→failed to open session 0x80000406。
            // 提取到 lib/arm64 后 skel 成真实文件，htp_lib_dir() 与 FastRPC 方能定位。
            // 仅 NPU 注入时开启；CPU 默认构建保持 false（零回归）。
            useLegacyPackaging = (npuPrebuilt != null)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // JVM 单测走 scripts/verify-jvm.sh（本机无 Android SDK 时的验证通道）；
    // 有 SDK 的环境也可用 gradle :engine:local:testDebugUnitTest。
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core:engine-api"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(project(":agent"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.core)

    // 真机 instrumented 测试（批次四）：加载真实 GGUF 并流式生成。
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.kotlin.test)
    androidTestImplementation(libs.kotlinx.coroutines.core)
}