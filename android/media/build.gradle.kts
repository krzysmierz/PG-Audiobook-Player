plugins {
    id("com.android.library")
}

android {
    namespace = "pg.audiobook.media"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig.minSdk = 34
    testOptions.unitTests.isIncludeAndroidResources = true
    testOptions.unitTests.all { it.systemProperty("samples", rootDir.resolve("../samples/cisza").path) }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":domain"))
    api("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-inspector:1.11.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.10.2")

    testImplementation(kotlin("test-junit"))
    testImplementation("androidx.media3:media3-test-utils-robolectric:1.11.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}
