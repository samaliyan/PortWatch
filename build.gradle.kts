plugins {
    id("com.android.application") version "9.5.3" apply false
    // Kotlin is built into AGP 9; the Compose compiler plugin also pins the Kotlin version.
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
    id("app.cash.paparazzi") version "2.0.0-alpha05.1" apply false
}
