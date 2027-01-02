plugins {
    id("com.android.application")
    kotlin("plugin.compose")
    kotlin("plugin.parcelize")
    kotlin("plugin.serialization")
}

android {
    namespace = "pg.audiobook.app"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        // -Pproba installs a separate copy, so device tests never touch the user's app and its data. -Pproba=name makes yet
        // another one, for when the user listens in the first.
        val copy = providers.gradleProperty("proba").orNull
        applicationId = "pg.audiobook.player" + if (copy == null) "" else ".proba" + if (copy.isEmpty()) "" else ".$copy"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }

    buildFeatures.compose = true
    // The log does not exist outside of a device.
    testOptions.unitTests.isReturnDefaultValues = true
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":domain"))
    implementation(project(":library"))
    implementation(project(":media"))
    implementation(project(":link"))
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.media3:media3-session:1.11.2")
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.10.2")

    testImplementation(kotlin("test-junit"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
