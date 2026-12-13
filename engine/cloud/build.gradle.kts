// engine/cloud — OpenAI 兼容云端适配器（纯 Kotlin/JVM，M1 实质起点）。
//
// 计划书 §3.2 映射：engine-api 的适配器/模型发现/思考映射部分 + core-network 的
// OkHttp/SSE/错误分类（本批合并落地，拆分时机见 settings.gradle.kts 注释）。
// 不依赖 Android：桌面 JVM 单测（MockWebServer）+ 对本地 Ollama 真实端到端。
// 将来 :app 以 implementation(project(":engine:cloud")) 接入，密钥经
// core-data 的 Keystore 引用以 lambda 注入，本模块不持有明文密钥。
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// 与 core/engine-api 同口径：当前 JDK 编译、字节码 targeting 17，不触发 toolchain 下载。
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core:engine-api"))
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.mockwebserver)
    // 上下文计量校准真实端到端（ContextCalibrationEndToEndTest）需 TokenMeter；仅测试期依赖，无环。
    testImplementation(project(":core:context"))
    // Agent 工具循环真实端到端（AgentToolLoopEndToEndTest）需 AgentLoop/内置工具；仅测试期依赖，无环。
    testImplementation(project(":agent"))
}