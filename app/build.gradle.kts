plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.clinora.app"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.clinora.app"
        minSdk = 24
        targetSdk = 37
        // CI passes the release version; the update check compares it with the newest GitHub release
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("VERSION_NAME") ?: "1.0.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        create("release") {
            System.getenv("KEYSTORE_FILE")?.let {
                storeFile = file(it)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        debug { ndk { abiFilters += "x86_64" } } // CI emulator
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    buildFeatures { compose = true }
    sourceSets { getByName("main") { assets.srcDir(layout.buildDirectory.dir("generated/licenseAssets")) } }
}
dependencies {
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("mil.nga:tiff:3.0.0")
    implementation("androidx.exifinterface:exifinterface:1.4.1")
    implementation("androidx.core:core:1.17.0")
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.0")
    implementation("androidx.documentfile:documentfile:1.1.0")
}

// package the repository's LICENSE so the About screen works offline
val copyLicense by tasks.registering(Copy::class) {
    from(rootProject.projectDir) { include("LICENSE", "LICENSE.txt", "LICENSE.md"); rename { "license.txt" } }
    into(layout.buildDirectory.dir("generated/licenseAssets"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
tasks.configureEach { if (name != "copyLicense" && name != "clean") dependsOn(copyLicense) }
