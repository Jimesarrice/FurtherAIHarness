// engine/bmoe — BigMoeOnEdge 专家流式引擎的 Android 模块（Apache-2.0）。
//
// 引擎以官方 Android arm64 可执行文件分发：bmoe-server 以 lib*.so 命名放进 jniLibs，
// 系统解压到 nativeLibraryDir 后由 App 用 ProcessBuilder 启动（与官方 Android App 同口径）。
// 本模块只做进程生命周期、OpenAI 兼容客户端与前台服务，不改引擎源码。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "dev.aiharness.engine.bmoe"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core:engine-api"))
    implementation(project(":engine:cloud"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
}
