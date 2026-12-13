// agent — Agent 工具循环（纯 Kotlin/JVM，计划书 §3.2 agent、§4.6 R9）。
//
// 纯 Flow 循环、零 UI 依赖、可单测：工具注册表、内置工具（calculate/datetime）、
// fail-closed 审批门、迭代上限/错误回喂/重复提醒/并行守卫。
// 消费 core/engine-api 的 CompletionEngine 契约（不依赖具体适配器）；
// 真实工具循环 e2e 在 engine/cloud 测试期依赖本模块（无环）。
// web_search/read_url（R14，需 OkHttp/搜索供应商）属后续批次。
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
    // 会话事件日志（M2 core-session）：AgentLoop 可选落库每轮事件（模型可见⟺已落库）。
    api(project(":core:session"))
    implementation(project(":core:context"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    // 联网工具（R14 web_search/read_url）需 HTTP；URL 纪律：仅真实目标后端，禁代理替换。
    implementation(libs.okhttp)
    implementation("org.mozilla:rhino:1.7.15")

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockwebserver)
}