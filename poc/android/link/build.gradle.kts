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
    testOptions.unitTests.isReturnDefaultValues = true // OkHttp logs through android.util.Log.
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":domain"))
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation(kotlin("test-junit"))
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
}
