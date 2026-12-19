plugins {
    id("com.android.application")
}

android {
    namespace = "app.sloi.skate"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.sloi.skate"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.1"
    }

    // The package is a signed asset container. Omit generated R classes as
    // well as the Android plugin's automatic Kotlin runtime dependency.
    buildTypes.configureEach {
        isMinifyEnabled = true
        isDebuggable = false
    }
}

configurations.matching { it.name.endsWith("RuntimeClasspath") }.configureEach {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
}
