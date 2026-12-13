// core/session — 会话事件日志（纯 Kotlin/JVM，计划书 §3.2 core-session、§3.4 DSH 模式，M2）。
//
// append-only 事件日志 + deriveMessages 投影冻结（模型可见⟺已落库）+ 进程被杀恢复
// （扫描未闭合 turn 补合成 tool 错误 + turn/end，DSH interruptedTurnClosers）。
// 不依赖 Android：桌面 JVM 单测（scripts/verify-jvm.sh 覆盖）。
// Room events 表持久化属 core-data 后续；本模块提供 EventStore 接口 + 内存实现 + 投影/恢复纯逻辑。
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core:engine-api"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}