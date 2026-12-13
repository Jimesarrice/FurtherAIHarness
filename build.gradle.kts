// 根构建脚本：只声明插件版本，具体配置在各模块。
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}

// Robolectric 离线供 SDK jar。
// 取证（2026-11-12）：Robolectric 4.16 在线拉 android-all-instrumented 时校验 POM 的 SHA-512，
// 内置期望 7cdc0b13… 与 central / aliyun / repo.maven.apache.org 三源实际发布的 POM
// （三源同哈希 fb97a302…）不一致，在线校验在任何网络下必失败。
// 故 jar 由 scripts/fetch-robolectric-sdk.mjs 下载并用 central 发布的 .sha1 独立校验，
// 测试 JVM 走 offline 模式从 .robolectric-deps/ 取，绕开 Robolectric 的坏校验链。
subprojects {
    tasks.withType<Test>().configureEach {
        systemProperty("robolectric.offline", "true")
        systemProperty(
            "robolectric.dependency.dir",
            rootProject.layout.projectDirectory.dir(".robolectric-deps").asFile.absolutePath,
        )
    }
}