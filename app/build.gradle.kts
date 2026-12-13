import com.android.build.api.artifact.SingleArtifact
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

// app: application shell, navigation, settings and on-device model screens.

val signingProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val releaseStoreFile = signingProps.getProperty("storeFile")?.let { rootProject.file(it) }
val hasReleaseSigning = releaseStoreFile?.exists() == true &&
    !signingProps.getProperty("storePassword").isNullOrBlank() &&
    !signingProps.getProperty("keyAlias").isNullOrBlank() &&
    !signingProps.getProperty("keyPassword").isNullOrBlank()

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "dev.aiharness"
    compileSdk = libs.versions.compileSdk.get().toInt()
    ndkVersion = "27.0.12077973"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }

    defaultConfig {
        val mirror = providers.gradleProperty("aih.qwenImage.mirror").orNull.orEmpty().trim()
        val mirrorUrl = if (mirror.isBlank()) "" else URI(mirror).let { uri ->
            require(uri.scheme.equals("https", ignoreCase = true) && uri.host != null &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
                "aih.qwenImage.mirror must be an HTTPS base URL"
            }
            uri.toASCIIString().trimEnd('/') + "/"
        }
        buildConfigField("String", "QWEN_IMAGE_MIRROR", '"' + mirrorUrl + '"')
        buildConfigField("boolean", "QWEN4_CONTEXT_64K_EXPERIMENT", "false")
        applicationId = "com.ruijiewl.furtherharness"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 87
        versionName = "2.3.4"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The on-device engines are validated on arm64 only.
        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_static"); cppFlags += "-O2" } }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("sideload") {
            dimension = "distribution"
            buildConfigField("boolean", "SIDELOAD", "true")
        }
        create("play") {
            dimension = "distribution"
            applicationIdSuffix = ".play"
            buildConfigField("boolean", "SIDELOAD", "false")
        }
    }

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
        debug {
            // Keep on-device backend verification isolated from the ordinary debug install.
            val denseValidation = providers.gradleProperty("aih.dense.validation").orNull == "true"
            applicationIdSuffix = if (denseValidation) ".densevalidation" else ".debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
        // Release code with debug signing, for installing over an existing debug build.
        create("releaseTest") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // Angus and Jakarta publish notices under the same resource name; keep all notices.
        resources.merges += "/META-INF/NOTICE.md"
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/DEPENDENCIES",
            "/META-INF/LICENSE*",
        )
        jniLibs {
            // Keep extraction for executable toolchain assets and the existing native loaders.
            useLegacyPackaging = true
            // The sideload release stages and validates the tested runtime at app priority.
            pickFirsts += "lib/arm64-v8a/libc++_shared.so"
            // Sherpa 1.12.40 and ORT 1.24.3 contain byte-identical arm64 runtimes (VERS_1.24.3).
            // Keep both JNI frontends, with one shared runtime. Recheck the hashes when upgrading either AAR.
            pickFirsts += "lib/arm64-v8a/libonnxruntime.so"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// MobiInfer runs in :mobiinfer and loads its own libraries from APK assets.
val mobiInferLabApk = providers.gradleProperty("aih.mobiinfer.labApk")
val mobiInferNativeDir = providers.gradleProperty("aih.mobiinfer.nativeDir")
val mobiInferContext64k = providers.gradleProperty("aih.mobiinfer.context64k").map(String::toBooleanStrict).getOrElse(false)
val npuPrebuilt = providers.gradleProperty("aih.npu.prebuilt")
require(!(mobiInferLabApk.isPresent && mobiInferNativeDir.isPresent)) { "Select a single MobiInfer runtime" }
require(!mobiInferContext64k || mobiInferNativeDir.isPresent) { "The Qwen4 64K experiment needs a K-only nativeDir" }
androidComponents {
    onVariants(selector().withBuildType("debug").withFlavor("distribution" to "sideload")) { variant ->
        if (mobiInferNativeDir.isPresent || mobiInferLabApk.isPresent) {
            if (mobiInferContext64k) {
                checkNotNull(variant.buildConfigFields).put("QWEN4_CONTEXT_64K_EXPERIMENT",
                    com.android.build.api.variant.BuildConfigField("boolean", "true", null))
            }
            val stage = tasks.register<StageMobiInferRuntime>("stageMobiInferRuntime") {
                context64k.set(mobiInferContext64k)
                if (mobiInferNativeDir.isPresent) nativeDir.set(rootProject.file(mobiInferNativeDir.get()))
                else labApk.set(rootProject.file(mobiInferLabApk.get()))
                outputDirectory.set(layout.buildDirectory.dir("generated/mobiinfer/assets"))
            }
            checkNotNull(variant.sources.assets).addGeneratedSourceDirectory(stage, StageMobiInferRuntime::outputDirectory)
        }
    }
    onVariants(selector().withBuildType("release").withFlavor("distribution" to "sideload")) { variant ->
        val nativeInputs = rootProject.layout.projectDirectory.dir("engine/local/release-native")
        val missingInputs = listOfNotNull(
            if (npuPrebuilt.orNull.isNullOrBlank()) "-Paih.npu.prebuilt=<NPU jniLibs directory>" else null,
            if (mobiInferNativeDir.orNull.isNullOrBlank()) "-Paih.mobiinfer.nativeDir=<standard MobiInfer native directory>" else null,
        )
        val stageCxx = tasks.register<StageSideloadReleaseCxxRuntime>("stageSideloadReleaseCxxRuntime") {
            requiredInputs.set(missingInputs)
            experimentalMobiInfer.set(mobiInferContext64k)
            npuPrebuilt.orNull?.takeIf(String::isNotBlank)?.let { npuDir.set(rootProject.file(it)) }
            receipt.set(nativeInputs.file("npu.SHA256SUMS"))
            outputDirectory.set(layout.buildDirectory.dir("generated/sideloadRelease/nativeRuntime/jniLibs"))
        }
        tasks.matching { it.name == "preSideloadReleaseBuild" }.configureEach { dependsOn(stageCxx) }
        checkNotNull(variant.sources.jniLibs).addGeneratedSourceDirectory(stageCxx, StageSideloadReleaseCxxRuntime::outputDirectory)
        // The DSP objects are loaded by FastRPC. Preserve the verified bytes through APK packaging.
        variant.packaging.jniLibs.keepDebugSymbols.add("**/libggml-htp-v*.so")

        val mergedNativeLibs = variant.artifacts.get(SingleArtifact.MERGED_NATIVE_LIBS)
        val stage = tasks.register<StageMobiInferRuntime>("stageSideloadReleaseMobiInferRuntime") {
            context64k.set(false)
            mobiInferNativeDir.orNull?.takeIf(String::isNotBlank)?.let { nativeDir.set(rootProject.file(it)) }
            releaseReceipt.set(nativeInputs.file("mobiinfer.SHA256SUMS"))
            npuReceipt.set(nativeInputs.file("npu.SHA256SUMS"))
            mergedNpuLibs.set(mergedNativeLibs)
            releaseNotices.set(nativeInputs.dir("licenses"))
            outputDirectory.set(layout.buildDirectory.dir("generated/sideloadRelease/nativeRuntime/assets"))
        }
        checkNotNull(variant.sources.assets).addGeneratedSourceDirectory(stage, StageMobiInferRuntime::outputDirectory)
    }
}

abstract class StageSideloadReleaseCxxRuntime @javax.inject.Inject constructor(
    private val files: org.gradle.api.file.FileSystemOperations,
) : DefaultTask() {
    @get:Input
    abstract val requiredInputs: ListProperty<String>

    @get:Input
    abstract val experimentalMobiInfer: Property<Boolean>

    @get:Optional
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val npuDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val receipt: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        require(requiredInputs.get().isEmpty()) {
            "sideloadRelease requires both verified native backends. Supply ${requiredInputs.get().joinToString(" and ")}."
        }
        require(!experimentalMobiInfer.get()) { "sideloadRelease requires the standard MobiInfer runtime. Set aih.mobiinfer.context64k=false." }
        val source = npuDir.dir("arm64-v8a").get().asFile
        val approved = NativeRuntimeReceipt.read(receipt.get().asFile)
        val supplied = npuDir.get().asFile.walkTopDown().filter { it.isFile && it.extension == "so" }
            .map { it.relativeTo(npuDir.get().asFile).invariantSeparatorsPath }.toSet()
        require(supplied == approved.keys.map { "arm64-v8a/$it" }.toSet()) {
            "aih.npu.prebuilt must contain the approved arm64-v8a runtime (including Hexagon v81, OpenCL and the CPU variants)."
        }
        NativeRuntimeReceipt.verify(source, approved, "aih.npu.prebuilt")
        files.sync {
            from(source.resolve("libc++_shared.so")) { into("arm64-v8a") }
            into(outputDirectory)
        }
    }
}

abstract class StageMobiInferRuntime @javax.inject.Inject constructor(
    private val archives: org.gradle.api.file.ArchiveOperations,
    private val files: org.gradle.api.file.FileSystemOperations,
) : DefaultTask() {
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val labApk: RegularFileProperty

    @get:Optional
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val nativeDir: DirectoryProperty

    @get:Input
    abstract val context64k: Property<Boolean>

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val releaseReceipt: RegularFileProperty

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val npuReceipt: RegularFileProperty

    @get:Optional
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mergedNpuLibs: DirectoryProperty

    @get:Optional
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val releaseNotices: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        if (releaseReceipt.isPresent) {
            require(nativeDir.isPresent) { "sideloadRelease requires -Paih.mobiinfer.nativeDir=<standard MobiInfer native directory>." }
            NativeRuntimeReceipt.verify(
                mergedNpuLibs.dir("lib/arm64-v8a").get().asFile,
                NativeRuntimeReceipt.read(npuReceipt.get().asFile),
                "sideloadRelease merged NPU runtime",
            )
        }
        if (nativeDir.isPresent) {
            val source = nativeDir.get().asFile
            val expected = setOf(
                "libc++_shared.so", "libggml-base.so", "libggml-cpu.so", "libggml-hexagon.so",
                "libggml-htp-v81.so", "libggml.so", "libllama-common.so", "libllama.so",
                "libmobiinfer.so", "libmtmd.so", "libomni.so", "libomp.so",
            )
            val hashes = NativeRuntimeReceipt.read(source.resolve("SHA256SUMS"))
            require(hashes.keys == expected) { "MobiInfer build receipt must list the 12 runtime libraries" }
            if (releaseReceipt.isPresent) {
                require(hashes == NativeRuntimeReceipt.read(releaseReceipt.get().asFile)) {
                    "aih.mobiinfer.nativeDir must match the approved standard MobiInfer Qwen4 (50485b2) release receipt."
                }
            }
            NativeRuntimeReceipt.verify(source, hashes, "MobiInfer runtime")
            if (context64k.get()) {
                val llama = source.resolve("libllama.so").readBytes().toString(Charsets.ISO_8859_1)
                val mobiinfer = source.resolve("libmobiinfer.so").readBytes().toString(Charsets.ISO_8859_1)
                require("MOBIINFER_QWEN4_KV\u0000" in llama && "key_only = %d" in llama &&
                    "Qwen4 64K tool context=%d" in mobiinfer) {
                    "The Qwen4 64K experiment needs native libraries built with MOBIINFER_APP_CONTEXT_64K_EXPERIMENT=1"
                }
            }
            files.sync {
                from(source) {
                    include(expected)
                    into("mobiinfer/lib/arm64-v8a")
                }
                from(source.resolve("SHA256SUMS")) { into("mobiinfer") }
                if (releaseNotices.isPresent) from(releaseNotices) { into("licenses/native-inference") }
                into(outputDirectory)
            }
            return
        }
        val apk = labApk.get().asFile
        require(NativeRuntimeReceipt.sha256(apk) == "62fa84a1f3a7815898b6c3d9ab646fcc3294ddbc6e0b5a54bc3d51eb7462b9dd") {
            "Expected the Qwen4-MobiInfer-Lab APK verified in gap-study/apk-verify/manifest.json"
        }
        files.sync {
            from(archives.zipTree(apk)) {
                include("lib/arm64-v8a/*.so")
                into("mobiinfer")
            }
            into(outputDirectory)
        }
    }
}

object NativeRuntimeReceipt {
    fun read(receipt: File): Map<String, String> {
        require(receipt.isFile) { "Missing native runtime receipt: $receipt" }
        val linePattern = Regex("([a-f0-9]{64})\\s+\\*?(?:\\./)?(lib[+a-zA-Z0-9._-]+\\.so)")
        val hashes = linkedMapOf<String, String>()
        for (line in receipt.readLines()) {
            val (digest, name) = requireNotNull(linePattern.matchEntire(line.trim())) {
                "Invalid native runtime receipt: $receipt"
            }.destructured
            require(hashes.put(name, digest) == null) { "Duplicate $name in $receipt" }
        }
        require(hashes.isNotEmpty()) { "Empty native runtime receipt: $receipt" }
        return hashes
    }

    fun verify(directory: File, approved: Map<String, String>, label: String) {
        for ((name, digest) in approved) {
            val library = directory.resolve(name)
            require(library.isFile && sha256(library) == digest) { "$label: missing or mismatched $library" }
        }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }
}

dependencies {
    implementation(libs.androidx.work.runtime)
    implementation(files("libs/sherpa-onnx-1.12.40.aar"))
    implementation(files("libs/qwenimage21-0.4.0.aar"))
    implementation(project(":engine:image-local"))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.24.3")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation(libs.androidsvg)
    implementation(project(":core:ui"))
    implementation(project(":core:data"))
    implementation(project(":feature:providers"))
    implementation(project(":feature:chat"))
    implementation(project(":feature:interpret"))
    implementation(project(":feature:workspace"))
    implementation(project(":feature:todo"))
    implementation(project(":feature:assistants"))
    implementation(project(":agent"))
    implementation(project(":toolchain-core"))
    implementation(project(":engine:local"))
    implementation(project(":engine:cloud"))
    implementation(project(":core:context"))

    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.pdfbox.android)
    implementation(libs.opencv)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)

    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.androidx.datastore.preferences)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.compose.ui.test.junit4)

    androidTestImplementation(project(":engine:cloud"))
    androidTestImplementation(libs.okhttp)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
}
















