import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}
val signingProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}
val releaseStoreFile = signingProps.getProperty("storeFile")?.let { rootProject.file(it) }
val hasReleaseSigning = releaseStoreFile?.isFile == true &&
    !signingProps.getProperty("storePassword").isNullOrBlank() &&
    !signingProps.getProperty("keyAlias").isNullOrBlank() &&
    !signingProps.getProperty("keyPassword").isNullOrBlank()
android {
    namespace="dev.aiharness.toolchain"
    compileSdk=36
    defaultConfig {applicationId="com.jimes.aiharness.toolchain";minSdk=26;targetSdk=36;versionCode=3;versionName="1.0.2-migration.1";ndk{abiFilters+=listOf("arm64-v8a")}}
    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
    }
    packaging {jniLibs.useLegacyPackaging=true;resources.excludes+=setOf("META-INF/DEPENDENCIES","META-INF/LICENSE*","META-INF/NOTICE*")}
    compileOptions{sourceCompatibility=JavaVersion.VERSION_17;targetCompatibility=JavaVersion.VERSION_17}
}
kotlin{compilerOptions{jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)}}
