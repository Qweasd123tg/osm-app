import org.gradle.work.DisableCachingByDefault
import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    id("com.android.application")
}

val sloiVulkan = providers.gradleProperty("sloiVulkan").orNull == "true"
val sloiSlint = providers.gradleProperty("sloiSlint").orNull == "true"
val sloiSplitApks = providers.gradleProperty("sloiSplitApks").orNull == "true"
require(!sloiSlint || sloiVulkan) { "Slint requires -PsloiVulkan=true" }
require(!sloiSplitApks || sloiVulkan) { "ABI APKs require -PsloiVulkan=true" }
val androidAbis = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
val sloiRustAbis = providers.gradleProperty("sloiRustAbis").orNull?.trim()
    ?: if (sloiVulkan) androidAbis.joinToString(",") else null
val sloiSelectedAbis = sloiRustAbis?.split(",")?.map { it.trim() }.orEmpty()
if (sloiVulkan) {
    require(sloiSelectedAbis.isNotEmpty() && sloiSelectedAbis.all { it in androidAbis } &&
            sloiSelectedAbis.distinct().size == sloiSelectedAbis.size) {
        "Specify distinct supported ABIs in -PsloiRustAbis"
    }
}
val nativeMap = rootProject.file("native-map/src")
val stylesDir = layout.buildDirectory.dir("generated/vulkanStyles")

android {
    namespace = "app.sloi.map"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.sloi.map"
        minSdk = 26
        targetSdk = 36
        versionCode = 64
        versionName = "0.7.40"
        buildConfigField("boolean", "NATIVE_LAYER_BENCHMARK", (!sloiVulkan && !sloiRustAbis.isNullOrEmpty()).toString())
        buildConfigField("boolean", "SLOI_VULKAN", sloiVulkan.toString())
        buildConfigField("boolean", "SLOI_SLINT", sloiSlint.toString())
        if (sloiVulkan) {
            testInstrumentationRunner = "app.sloi.map.NativeMapGestureInstrumentation"
        }
        if (sloiVulkan && !sloiSplitApks) {
            ndk { abiFilters += sloiSelectedAbis }
        }
    }

    if (sloiSplitApks) {
        // Each output is a standalone APK with the same package and version.
        // AGP does not allow combining the ABI split mechanism with ndk.abiFilters.
        splits.abi {
            isEnable = true
            reset()
            include(*sloiSelectedAbis.toTypedArray())
            isUniversalApk = true
        }
        packaging.jniLibs {
            // Compress .so entries and let Android extract the selected ABI.
            // The ELF files themselves retain their 16 KiB page alignment.
            useLegacyPackaging = true
            // Exclude unselected MapLibre prebuilts from the universal output too.
            for (abi in androidAbis - sloiSelectedAbis.toSet()) {
                excludes.add("lib/$abi/**")
            }
        }
    }

    buildTypes {
        release {
            // Local upgrade builds keep the certificate used by the installed 0.7.x APK.
            // Leave other release builds unsigned for their own distribution key.
            if (providers.gradleProperty("sloiUpgradeSigning").orNull == "true") {
                signingConfig = signingConfigs.getByName("debug")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        buildConfig = true
    }
    if (sloiVulkan) {
        sourceSets.named("main") {
            java.srcDir(nativeMap.resolve("main/java"))
            java.srcDir("src/vulkan/java")
            assets.srcDirs(nativeMap.resolve("main/assets"), stylesDir.get().asFile)
        }
        sourceSets.named("test") {
            java.srcDir(nativeMap.resolve("test/java"))
            java.srcDir("src/vulkanTest/java")
        }
        sourceSets.named("androidTest") {
            java.srcDir("src/vulkanAndroidTest/java")
        }
        for (type in listOf("debug", "release")) {
            sourceSets.named(type) { manifest.srcFile("src/vulkan/AndroidManifest.xml") }
            buildTypes.named(type) { manifestPlaceholders["sloiBenchmark"] = (type == "debug").toString() }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    if (sloiVulkan) {
        implementation("org.maplibre.gl:android-sdk-vulkan:13.8.1")
        implementation("androidx.core:core:1.16.0")
        implementation("com.squareup.okhttp3:okhttp:4.12.0")
    }
    implementation("androidx.webkit:webkit:1.16.0")
    implementation("org.locationtech.jts:jts-core:1.20.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

if (sloiVulkan) {
    val generateVulkanStyles by tasks.registering(Exec::class) {
        val generator = rootProject.file("tools/prepare_native_map_style.mjs")
        inputs.files(generator, file("src/main/assets/basemap.js"), file("src/main/assets/building-info.js"),
            file("src/main/assets/layer-settings.js"))
        outputs.dir(stylesDir)
        commandLine("node", generator, stylesDir.get().asFile)
    }
    tasks.named("preBuild") { dependsOn(generateVulkanStyles) }
}

// The classic map uses the bundled Rust/Wasm index. Vulkan builds also need
// the Android JNI layer library and can optionally include the Slint UI.
@DisableCachingByDefault(because = "Cargo tracks native compiler dependencies")
abstract class BuildAndroidLayers : DefaultTask() {
    @get:Inject abstract val runner: ExecOperations
    @get:Internal abstract val script: RegularFileProperty
    @get:Internal abstract val cargoTargetDir: DirectoryProperty
    @get:Input abstract val abis: Property<String>
    @get:Input abstract val rustToolchain: Property<String>
    @get:Input abstract val component: Property<String>
    @get:Input abstract val offline: Property<Boolean>
    @get:OutputDirectory abstract val libraries: DirectoryProperty

    @TaskAction
    fun build() {
        val args = mutableListOf(
            "python3", script.get().asFile.absolutePath,
            "--component", component.get(),
            "--abis", abis.get(),
            "--toolchain", rustToolchain.get(),
            "--target-dir", cargoTargetDir.get().asFile.absolutePath,
            "--output", libraries.get().asFile.absolutePath
        )
        if (offline.get()) args.add("--offline")
        runner.exec { commandLine(args) }
    }
}

if (!sloiRustAbis.isNullOrEmpty()) {
    val sloiRustToolchain = providers.gradleProperty("sloiRustToolchain")
        .orElse(providers.environmentVariable("SLOI_RUST_TOOLCHAIN"))
        .orElse("1.100.1")
    val rustBuildDir = layout.buildDirectory.dir("rustLayers/cargo")
    val slintBuildDir = layout.buildDirectory.dir("slint/cargo")
    val buildScript = rootProject.layout.projectDirectory.file("tools/build_android_layers.py")
    val offlineBuild = gradle.startParameter.isOffline

    androidComponents.onVariants { variant ->
        val capitalized = variant.name.replaceFirstChar { it.uppercase() }
        val nativeLayers = tasks.register<BuildAndroidLayers>("build${capitalized}RustLayers") {
            abis.set(sloiRustAbis)
            rustToolchain.set(sloiRustToolchain)
            component.set("layers")
            script.set(buildScript)
            cargoTargetDir.set(rustBuildDir)
            offline.set(offlineBuild)
            // External toolchain/dependency freshness belongs to Cargo. Run
            // its cached build each time these generated inputs are requested.
            outputs.upToDateWhen { false }
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(nativeLayers, BuildAndroidLayers::libraries)
        if (sloiSlint) {
            val slint = tasks.register<BuildAndroidLayers>("build${capitalized}Slint") {
                abis.set(sloiRustAbis)
                rustToolchain.set(sloiRustToolchain)
                component.set("slint")
                script.set(buildScript)
                cargoTargetDir.set(slintBuildDir)
                offline.set(offlineBuild)
                outputs.upToDateWhen { false }
            }
            variant.sources.jniLibs?.addGeneratedSourceDirectory(slint, BuildAndroidLayers::libraries)
        }
    }
}
