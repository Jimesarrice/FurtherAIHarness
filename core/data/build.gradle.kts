// core/data — Room v1（11 张表）、DataStore 设置、Keystore 密钥引用。
// 对应计划书 §3.2 core-data、§5（数据模型）、§6.1（密钥保护）。
//
// 这一层刻意**不含任何网络与 UI**：供应商适配器在 engine 侧，屏幕在 app 侧。
// 好处是 Room schema 与设置读写可以脱离网络在 JVM（Robolectric）上完整验证。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "dev.aiharness.core.data"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            // Robolectric 需要真实资源与 Context（Room 要 SQLite，DataStore 要文件目录）。
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    // schema JSON 同时作为测试资产：MigrationTestHelper 靠它回放旧版本库。
    // v1 还没有迁移，但通道先建好，v2 起改表必须同时提交快照 + Migration + 测试。
    sourceSets.getByName("test").assets.srcDir("$projectDir/schemas")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
    // 迁移全量手写（计划书 §5）：不让 Room 生成 fallbackToDestructiveMigration 式兜底。
    arg("room.incremental", "true")
}

dependencies {
    // AppSettings 复用 ThinkingLevel 的 wireKey，避免两套档位常量各写一份。
    api(project(":core:engine-api"))
    // RoomEventStore 实现 core-session 的 EventStore 契约（事件日志持久化）。
    api(project(":core:session"))
    api(project(":engine:mail"))

    api(libs.androidx.room.runtime)
    api(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.security.crypto)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.androidx.arch.core.testing)
}