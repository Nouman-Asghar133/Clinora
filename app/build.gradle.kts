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
        resValue("string", "update_repo", System.getenv("GITHUB_REPOSITORY") ?: "NoumanAsghar3000/Clinora")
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
    // resValues: the update check reads the repository name that CI puts into a string resource
    buildFeatures { compose = true; resValues = true }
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

/** Copies the repository's LICENSE into the app's assets so the About screen works offline. */
abstract class CopyLicense : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val candidates: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copyLicenseFile() {
        val out = outputDir.get().asFile.apply { mkdirs() }
        candidates.files.firstOrNull { it.isFile }?.copyTo(File(out, "license.txt"), overwrite = true)
    }
}

// Variant API: the generated folder is registered together with the task that produces it
androidComponents {
    onVariants { variant ->
        val copyLicense = tasks.register<CopyLicense>("copy${variant.name.replaceFirstChar { it.uppercase() }}License") {
            candidates.from(rootProject.files("LICENSE", "LICENSE.txt", "LICENSE.md"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(copyLicense, CopyLicense::outputDir)
    }
}
