import org.gradle.work.DisableCachingByDefault
import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    id("com.android.application")
}

val sloiRustAbis = providers.gradleProperty("sloiRustAbis").orNull?.trim()

android {
    namespace = "app.sloi.map"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.sloi.map"
        minSdk = 26
        targetSdk = 36
        versionCode = 49
        versionName = "0.7.25"
        buildConfigField("boolean", "NATIVE_LAYER_BENCHMARK", (!sloiRustAbis.isNullOrEmpty()).toString())
    }

    buildTypes {
        release {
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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.16.0")
    implementation("org.locationtech.jts:jts-core:1.20.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// The map uses the bundled Rust/Wasm index. Only the optional comparison
// build needs a second copy compiled as Android shared libraries.
@DisableCachingByDefault(because = "Cargo tracks native compiler dependencies")
abstract class BuildAndroidLayers : DefaultTask() {
    @get:Inject abstract val runner: ExecOperations
    @get:Internal abstract val script: RegularFileProperty
    @get:Internal abstract val cargoTargetDir: DirectoryProperty
    @get:Input abstract val abis: Property<String>
    @get:Input abstract val rustToolchain: Property<String>
    @get:Input abstract val offline: Property<Boolean>
    @get:OutputDirectory abstract val libraries: DirectoryProperty

    @TaskAction
    fun build() {
        val args = mutableListOf(
            "python3", script.get().asFile.absolutePath,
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
    val buildScript = rootProject.layout.projectDirectory.file("tools/build_android_layers.py")
    val offlineBuild = gradle.startParameter.isOffline

    androidComponents.onVariants { variant ->
        val capitalized = variant.name.replaceFirstChar { it.uppercase() }
        val nativeLayers = tasks.register<BuildAndroidLayers>("build${capitalized}RustLayers") {
            abis.set(sloiRustAbis)
            rustToolchain.set(sloiRustToolchain)
            script.set(buildScript)
            cargoTargetDir.set(rustBuildDir)
            offline.set(offlineBuild)
            // External toolchain/dependency freshness belongs to Cargo. Run
            // its cached build each time these generated inputs are requested.
            outputs.upToDateWhen { false }
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(nativeLayers, BuildAndroidLayers::libraries)
    }
}
