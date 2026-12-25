plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
}

val sharedCases = rootDir.resolve("../shared-cases")

tasks.test {
    useJUnitPlatform()
    inputs.dir(sharedCases)
    systemProperty("sharedCases", sharedCases.path)
}
