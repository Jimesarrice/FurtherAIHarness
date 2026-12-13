// core/ui — 主题令牌（浅/深/系统三态）、通用组件、i18n。
// 对应计划书 §3.2 core-ui、§4.10（R15）。
//
// 设计令牌纯数据：light/dark 共享非颜色令牌（间距/圆角/字号），
// 只有颜色随主题切换 —— PocketPal 模式（01 分册）。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "dev.aiharness.core.ui"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(platform(libs.compose.bom))
    api(libs.compose.ui)
    api(libs.compose.ui.graphics)
    api(libs.compose.material3)
    // 刻意不引 material-icons-extended：实测其 AAR 35.7MB（core 仅 0.8MB），
    // 8 个图标就把空壳 APK 撑到 22MB / 18 个 dex，与 §7 冷启动 <2s 冲突。
    // 图标改为 core/ui/icons/AppIcons.kt 里的自有 24×24 路径，按需增补。
    api(libs.compose.ui.tooling.preview)
    debugApi(libs.compose.ui.tooling)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.annotation)
    // BackHandler for AppSheet's guarded dismiss; already in the app graph via feature modules.
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.compose.ui.test.manifest)
}