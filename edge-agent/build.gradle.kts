plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.allopen")
    id("com.google.devtools.ksp")
    id("io.micronaut.application")
    id("com.gradleup.shadow")
    id("io.micronaut.aot")
}

val kotlinVersion = providers.gradleProperty("kotlinVersion").get()

repositories {
    mavenCentral()
}

val ingestApiJar by configurations.creating { isCanBeConsumed = false; isTransitive = false }
val eventProcessorJar by configurations.creating { isCanBeConsumed = false; isTransitive = false }

dependencies {
    implementation(project(":common"))

    ksp("io.micronaut:micronaut-http-validation")
    ksp("io.micronaut.serde:micronaut-serde-processor")
    ksp("io.micronaut.data:micronaut-data-processor")
    implementation("io.micronaut.kotlin:micronaut-kotlin-runtime")
    implementation("io.micronaut.tracing:micronaut-tracing-opentelemetry-http")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    implementation("io.micronaut.serde:micronaut-serde-jackson")
    implementation("io.micronaut.data:micronaut-data-jdbc")
    implementation("io.micronaut.flyway:micronaut-flyway")
    implementation("io.micronaut.sql:micronaut-jdbc-hikari")
    implementation("io.micronaut:micronaut-http-client")
    // Already in the jar through Micronaut; TpmCertificateProvider publishes key stores with it,
    // as Micronaut's own FileCertificateProvider does.
    implementation("io.projectreactor:reactor-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    implementation("org.jetbrains.kotlin:kotlin-reflect:${kotlinVersion}")
    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:${kotlinVersion}")
    runtimeOnly("ch.qos.logback:logback-classic")
    runtimeOnly("tools.jackson.module:jackson-module-kotlin")
    runtimeOnly("org.yaml:snakeyaml")
    runtimeOnly("io.micronaut.sql:micronaut-jdbc-sqlite")
    testImplementation("org.apache.commons:commons-compress:1.28.0")
    testImplementation("org.testcontainers:testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-localstack")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-toxiproxy")
    testImplementation("software.amazon.awssdk:sqs")
    testRuntimeOnly("org.postgresql:postgresql")
    testImplementation("io.opentelemetry:opentelemetry-sdk-testing")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // The end-to-end sync test runs the real cloud services in containers, from their shadow jars.
    ingestApiJar(project(":ingest-api", "shadowRuntimeElements"))
    eventProcessorJar(project(":event-processor", "shadowRuntimeElements"))
}

application {
    mainClass = "sitesync.edge.ApplicationKt"
}

kotlin {
    jvmToolchain(25)
}

graalvmNative.toolchainDetection = false
graalvmNative {
    binaries {
        all {
            buildArgs.add("-H:+SharedArenaSupport")
        }
    }
}

micronaut {
    runtime("netty")
    testRuntime("junit5")
    processing {
        incremental(true)
        annotations("sitesync.edge.*")
    }
    aot {
        // Please review carefully the optimizations enabled below
        // Check https://micronaut-projects.github.io/micronaut-aot/latest/guide/ for more details
        convertYamlToJava = false
        precomputeOperations = false
        cacheEnvironment = false
        optimizeClassLoading = true
        deduceEnvironment = false
        optimizeNetty = true
        replaceLogbackXml = true
    }
}

tasks.named<io.micronaut.gradle.docker.MicronautDockerfile>("dockerfile") {
    baseImage = "eclipse-temurin:25-jre"
}

// https://docs.gradle.org/current/userguide/upgrading_major_version_9.html#test_task_fails_when_no_tests_are_discovered
tasks.withType<AbstractTestTask>().configureEach {
    failOnNoDiscoveredTests = false
}

// The SQLite driver loads its native library. JDK 25 warns about that, and later JDKs will block it
// unless it's allowed. The manifest entry covers `java -jar` (the Docker image).
tasks.named<Jar>("shadowJar") {
    manifest.attributes("Enable-Native-Access" to "ALL-UNNAMED")
}

tasks.test {
    jvmArgs(
        "--enable-native-access=ALL-UNNAMED",
        // One carrier for virtual threads, like a small edge box under load. If SQLite work ever runs on virtual
        // threads again, ConcurrentScanTest stalls here instead of only on some machines (SPEC 6.1).
        "-Djdk.virtualThreadScheduler.parallelism=1",
        "-Djdk.virtualThreadScheduler.maxPoolSize=1",
    )
    // TpmIdentityTest runs this module's own jar in a container with a software TPM.
    val edgeJar = tasks.named<Jar>("shadowJar").flatMap { it.archiveFile }
    inputs.files(ingestApiJar, eventProcessorJar, edgeJar)
    val ingest = ingestApiJar.elements.map { it.single().asFile.absolutePath }
    val processor = eventProcessorJar.elements.map { it.single().asFile.absolutePath }
    jvmArgumentProviders += CommandLineArgumentProvider {
        listOf(
            "-Dsitesync.ingest-api.jar=${ingest.get()}",
            "-Dsitesync.event-processor.jar=${processor.get()}",
            "-Dsitesync.edge-agent.jar=${edgeJar.get().asFile.absolutePath}",
        )
    }
}
