plugins {
    id("com.android.library")
    kotlin("plugin.serialization")
}

android {
    namespace = "pg.audiobook.library"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig.minSdk = 34
    // The same SQL files as on the Mac.
    sourceSets["main"].resources.directories += rootDir.resolve("../architektura/migracje").path
    testOptions.unitTests.isIncludeAndroidResources = true
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":domain"))
    api("androidx.sqlite:sqlite:2.7.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation(kotlin("test-junit"))
    testImplementation("androidx.sqlite:sqlite-bundled-jvm:2.7.1")
    testImplementation("org.robolectric:robolectric:4.18.1")
}
