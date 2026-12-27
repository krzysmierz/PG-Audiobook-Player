plugins {
    id("com.android.application")
}

android {
    namespace = "pg.audiobook.probe"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }

    // Separate UIDs, so the service of one variant cannot keep the network open for the other.
    flavorDimensions += "background"
    productFlavors {
        create("usluga") {
            applicationId = "pg.audiobook.probe.usluga"
            manifestPlaceholders["label"] = "Próba LAN z usługą"
        }
        create("bez") {
            applicationId = "pg.audiobook.probe.bez"
            manifestPlaceholders["label"] = "Próba LAN bez usługi"
        }
    }
    buildFeatures.buildConfig = true
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":link"))
    implementation("androidx.media3:media3-exoplayer:1.11.2")
}
