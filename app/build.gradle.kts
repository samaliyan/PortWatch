import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    // Renders screens on the JVM for screenshot checks (no emulator needed).
    id("app.cash.paparazzi")
}

android {
    namespace = "com.samaliyan.portwatch"
    // Current Compose needs API 37.1 or later to compile against (this does not change targetSdk).
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.samaliyan.portwatch"
        minSdk = 26
        targetSdk = 36
        versionCode = 7
        versionName = "1.5.0"
    }

    // Every release must be signed with the same key, or updates will not install over
    // the old version. The key comes from GitHub Secrets (see README), never from the repo.
    val keystoreB64 = System.getenv("SIGNING_KEYSTORE_BASE64")
    val keystoreFile = layout.buildDirectory.file("signing/release.keystore").get().asFile
    val hasReleaseKey = !keystoreB64.isNullOrBlank()
    if (hasReleaseKey) {
        keystoreFile.parentFile.mkdirs()
        keystoreFile.writeBytes(Base64.getMimeDecoder().decode(keystoreB64))
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = keystoreFile
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = System.getenv("SIGNING_ALIAS")?.takeIf { it.isNotBlank() } ?: "portwatch"
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(bom)
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    // No longer updated (last release 1.7.8), so pinned instead of taken from the BOM.
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // QR codes for sharing server lists (pure Java, no camera library needed).
    implementation("com.google.zxing:core:3.5.4")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for unit tests (the Android one is only a stub on the JVM).
    testImplementation("org.json:json:20260814")
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    // Paparazzi breaks Gradle 9's HTML test report: https://github.com/cashapp/paparazzi/issues/2111
    reports.html.required = false
}
