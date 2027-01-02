plugins {
    id("com.android.library")
    kotlin("plugin.serialization")
}

android {
    namespace = "pg.audiobook.link"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig.minSdk = 34
    testOptions.unitTests.isIncludeAndroidResources = true
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":domain"))
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation(project(":library"))
    testImplementation(kotlin("test-junit"))
    testImplementation("androidx.sqlite:sqlite-bundled-jvm:2.7.1")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    testImplementation("org.robolectric:robolectric:4.18.1")
}
