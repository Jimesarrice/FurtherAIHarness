// core/context — 上下文管理（纯 Kotlin/JVM，计划书 §3.2 core-context、§4.4 R7）。
//
// 计量（字符启发式 + usage 回填校准）、预算分配、压缩选段（免费剪枝 + 摘要选段，tool 对不拆）。
// 不依赖 Android/OkHttp：桌面 JVM 单测（scripts/verify-jvm.sh 覆盖）。
// LLM 摘要调用 / spill 落盘 / Room 持久化属 agent 循环层（M2），本模块只提供纯决策逻辑。
// 依赖 core/engine-api 的领域类型（ChatMessage/Role/TokenUsage/ModelCapabilities）。
plugins {
    alias(libs.plugins.kotlin.jvm)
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

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}