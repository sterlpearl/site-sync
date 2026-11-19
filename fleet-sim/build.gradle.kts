// A load generator for the scale test (issue #10, docs/scale-test.md): many edge-agents in one
// JVM, each a full edge-agent application context with its own SQLite file and site ID.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("io.micronaut.application")
    id("com.gradleup.shadow")
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":edge-agent"))
    implementation(project(":common"))
    implementation("io.micronaut:micronaut-inject")
    implementation("io.micronaut.data:micronaut-data-model")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    runtimeOnly("ch.qos.logback:logback-classic")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "sitesync.fleet.FleetKt"
}

kotlin {
    jvmToolchain(25)
}

micronaut {
    testRuntime("junit5")
}

tasks.named<Jar>("shadowJar") {
    // SQLite's native library (ADR 0005), as for edge-agent.
    manifest.attributes("Enable-Native-Access" to "ALL-UNNAMED")
}

tasks.withType<AbstractTestTask>().configureEach {
    failOnNoDiscoveredTests = false
}
