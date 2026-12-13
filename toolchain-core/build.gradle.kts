import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.io.File

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}
val prepared = layout.buildDirectory.dir("generated/embedded")
val prepareEmbeddedRuntime = tasks.register("prepareEmbeddedRuntime") {
    val upstream = rootProject.layout.projectDirectory.dir("toolchain/src/main")
    val payloadInventory = layout.projectDirectory.file("embedded-payload.sha256")
    inputs.file(payloadInventory)
    inputs.dir(upstream.dir("assets"))
    inputs.dir(upstream.dir("jniLibs/arm64-v8a"))
    outputs.dir(prepared)
    doLast {
        val upstreamAssets = upstream.dir("assets").asFile
        val upstreamNative = upstream.dir("jniLibs/arm64-v8a").asFile
        fun requireInput(condition: Boolean, path: String) = check(condition) {
            "Incomplete embedded APK toolchain ($path). Restore the pinned 1.0.1 inputs with " +
                "scripts/restore-apk-toolchain-release.py, then rebuild."
        }
        val payload = payloadInventory.asFile.readLines().associate { line ->
            line.substringAfter("  ") to line.substringBefore("  ")
        }
        payload.forEach { (path, hash) ->
            val input = upstreamAssets.resolve(path)
            requireInput(input.isFile && sha256(input) == hash, path)
        }
        val manifestFile = upstreamAssets.resolve("toolchain-manifest.json")
        val nativeMap = upstreamAssets.resolve("runtime-native-map.json")
        requireInput(manifestFile.isFile, manifestFile.name)
        requireInput(nativeMap.isFile, nativeMap.name)
        val manifest = JsonSlurper().parse(manifestFile) as Map<*, *>
        val records = manifest["native"] as List<*>
        val nativeNames = records.map { record ->
            val entry = record as Map<*, *>
            val name = entry["file"].toString()
            val input = upstreamNative.resolve(name)
            requireInput(input.isFile && input.length() == (entry["bytes"] as Number).toLong() &&
                sha256(input) == entry["sha256"], name)
            name
        }.toSet()
        val mappedNames = (JsonSlurper().parse(nativeMap) as Map<*, *>).values
        requireInput(nativeNames.size == 151 && nativeNames.containsAll(mappedNames.map { it.toString() }) &&
            nativeNames.containsAll(listOf("libaihrunner.so", "libaihcompat.so", "libaihjava.so", "libaihaapt2.so", "libaihbusybox.so")), nativeMap.name)
        val output = prepared.get().asFile
        output.deleteRecursively()
        val assets = output.resolve("assets/embedded-toolchain")
        val native = output.resolve("jniLibs/arm64-v8a")
        assets.mkdirs(); native.mkdirs()
        copy { from(upstream.dir("assets")); into(assets) }
        val old = "libc++_shared.so\u0000".toByteArray()
        val renamed = "libaih_tcxx.so\u0000".toByteArray()
        val inventory = nativeNames.sorted().map(upstreamNative::resolve).map { source ->
            val bytes = source.readBytes()
            for (offset in 0..(bytes.size - old.size)) {
                if (old.indices.all { bytes[offset + it] == old[it] }) {
                    old.indices.forEach { bytes[offset + it] = if (it < renamed.size) renamed[it] else 0 }
                }
            }
            val name = if (source.name == "libc++_shared.so") "libaih_tcxx.so" else source.name
            native.resolve(name).writeBytes(bytes)
            mapOf("file" to name, "bytes" to bytes.size, "sha256" to MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        }
        check(inventory.size == 151)
        val mapFile = assets.resolve("runtime-native-map.json")
        mapFile.writeText(mapFile.readText().replace("libc++_shared.so", "libaih_tcxx.so"))
        assets.resolve("toolchain-manifest.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf(
            "schema" to 1, "version" to "1.0.1-integrated.1", "deployment" to "embedded", "abi" to "arm64-v8a",
            "java" to "OpenJDK17", "android_api" to 36, "host_min_api" to 26, "native" to inventory,
            "payload" to payload.keys.toList(),
            "heap_compatibility" to "Checked API30/android_mallopt and API31+/mallopt before HotSpot"
        ))))
    }
}
// Hash the large module image without allocating its full size.
fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

android {
    namespace = "dev.aiharness.toolchain.embedded"
    compileSdk = 36
    defaultConfig { minSdk = 26; ndk { abiFilters += "arm64-v8a" } }
    sourceSets.getByName("main") {
        assets.srcDir(prepared.map { it.dir("assets") })
        jniLibs.srcDir(prepared.map { it.dir("jniLibs") })
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
tasks.named("preBuild") { dependsOn(prepareEmbeddedRuntime) }

dependencies { testImplementation(libs.junit) }
