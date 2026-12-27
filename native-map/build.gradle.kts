plugins {
    id("com.android.application")
}

val client = rootProject.layout.projectDirectory.dir("app/src/main")
val labDir = layout.buildDirectory.dir("generated/lab")
val assetsDir = labDir.map { it.dir("assets") }
val stylesDir = labDir.map { it.dir("styles") }
val classesDir = labDir.map { it.dir("java") }
val resDir = labDir.map { it.dir("res") }
val libsDir = labDir.map { it.dir("libs") }
val architectures = providers.gradleProperty("sloiRustAbis").orElse("arm64-v8a,x86_64").get()

android {
    namespace = "app.sloi.map"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.sloi.lab"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.2"
        ndk { abiFilters += architectures.split(",") }
    }
    flavorDimensions += "renderer"
    productFlavors {
        create("opengl") {
            dimension = "renderer"
            applicationIdSuffix = ".opengl"
            resValue("string", "app_name", "Слои · OpenGL")
        }
        create("vulkan") {
            dimension = "renderer"
            applicationIdSuffix = ".vulkan"
            resValue("string", "app_name", "Слои · Vulkan")
        }
    }
    buildFeatures {
        buildConfig = true
        resValues = true
    }
    sourceSets.named("main") {
        assets.srcDirs(assetsDir.get().asFile, stylesDir.get().asFile)
        java.srcDir(classesDir.get().asFile)
        res.srcDir(resDir.get().asFile)
        jniLibs.srcDir(libsDir.get().asFile)
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val labAssets by tasks.registering(Sync::class) {
    from(client.dir("assets")) {
        include("vendor/ofm-sprite*", "vendor/map-fonts/**", "vendor/ofm-*.LICENSE.txt",
            "modules/bus-stops-spb.json", "modules/metro-spb.json")
    }
    into(assetsDir)
}
val labIcons by tasks.registering(Sync::class) {
    from(client.dir("res")) {
        include("drawable/ic_launcher*.xml", "mipmap-anydpi-v26/ic_launcher.xml", "values/colors.xml")
        include("xml/network_security_config.xml", "raw/transit_root_ca.pem", "raw/transit_sub_ca_2024.pem")
    }
    into(resDir)
}
val labSource by tasks.registering(Sync::class) {
    from(client.dir("java")) { include("app/sloi/map/StopNameLayer.java") }
    into(classesDir)
}
val labStyles by tasks.registering(Exec::class) {
    val generator = rootProject.file("tools/prepare_native_map_style.mjs")
    inputs.files(generator, client.file("assets/basemap.js"), client.file("assets/building-info.js"),
        client.file("assets/layer-settings.js"))
    outputs.dir(stylesDir)
    commandLine("node", generator, stylesDir.get().asFile)
}
val labRust by tasks.registering(Exec::class) {
    val toolchain = providers.gradleProperty("sloiRustToolchain").orElse("1.100.1").get()
    commandLine("python3", rootProject.file("tools/build_android_layers.py"),
        "--target-dir", layout.buildDirectory.dir("cargo").get().asFile,
        "--toolchain", toolchain, "--abis", architectures, "--output", libsDir.get().asFile)
    if (gradle.startParameter.isOffline) args("--offline")
    outputs.dir(libsDir)
    outputs.upToDateWhen { false }
}
tasks.named("preBuild") { dependsOn(labAssets, labIcons, labSource, labStyles, labRust) }

dependencies {
    val sdk = "13.8.1"
    implementation("androidx.core:core:1.16.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    add("openglImplementation", "org.maplibre.gl:android-sdk-opengl:$sdk")
    add("vulkanImplementation", "org.maplibre.gl:android-sdk-vulkan:$sdk")
}
