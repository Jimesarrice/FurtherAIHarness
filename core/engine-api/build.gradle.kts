// 纯 JVM Kotlin 模块：全 app 共享的流式推理契约。
// 不依赖 Android，可在桌面 JVM 上直接编译与单测（scripts/verify-jvm.sh）。
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// 不用 jvmToolchain(17)：本机只有 JDK 21，toolchain 解析会去找 JDK 17 并可能触发
// 自动下载（未配 foojay resolver 时直接失败）。改为「用当前 JDK 编译、字节码 targeting 17」，
// 与 Android 侧 D8 的 17 上限一致，也不需要额外 JDK。
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    // 能力档案 JSON 编解码（ModelCapabilitiesJson）：Room 只存 JSON 字符串，
    // provider/chat 两个 UI 共用同一格式，不能各写一套。
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
}