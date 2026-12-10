// intake-kotlin (SPEC 6.9, M8.7): intake-service's contract, in Kotlin. A deployment runs this or the
// TypeScript service, never both.
import java.net.URI
import java.security.MessageDigest

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.allopen")
    id("com.google.devtools.ksp")
    id("io.micronaut.application")
    id("com.gradleup.shadow")
}

val kotlinVersion = providers.gradleProperty("kotlinVersion").get()

repositories {
    mavenCentral()
}

dependencies {
    ksp("io.micronaut:micronaut-http-validation")
    ksp("io.micronaut.serde:micronaut-serde-processor")
    implementation("io.micronaut.kotlin:micronaut-kotlin-runtime")
    implementation("io.micronaut.serde:micronaut-serde-jackson")
    implementation("io.micronaut.flyway:micronaut-flyway")
    implementation("io.micronaut.sql:micronaut-jdbc-hikari")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    implementation("org.jetbrains.kotlin:kotlin-reflect:${kotlinVersion}")
    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:${kotlinVersion}")
    // The model behind intake (SPEC 6.9), through the official SDK.
    implementation("com.anthropic:anthropic-java:3.19.0")
    // Local embeddings (SPEC 9.22): the model runs in ONNX Runtime, the tokenizer in DJL's bindings.
    implementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    implementation("ai.djl.huggingface:tokenizers:0.41.0")
    runtimeOnly("ch.qos.logback:logback-classic")
    runtimeOnly("tools.jackson.module:jackson-module-kotlin")
    runtimeOnly("org.yaml:snakeyaml")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
    testImplementation("io.micronaut:micronaut-http-client")
    testImplementation("org.testcontainers:testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "sitesync.intake.ApplicationKt"
}

kotlin {
    jvmToolchain(25)
}

graalvmNative.toolchainDetection = false

micronaut {
    runtime("netty")
    testRuntime("junit5")
    processing {
        incremental(true)
        annotations("sitesync.intake.*")
    }
}

// The contract files intake-service owns (SPEC 6.9) go on the classpath under contract/. This build
// copies them and never edits them.
val contract = rootProject.layout.projectDirectory.dir("intake-service")
tasks.processResources {
    from(contract.dir("seed")) { into("contract/seed") }
    from(contract.dir("prompts")) { into("contract/prompts"); exclude("README.md") }
    from(contract.dir("fixtures")) { into("contract/fixtures") }
    // The fake model's fixtures, listed, since a jar's resources can't be listed reliably (SPEC 6.9).
    val fixtures = contract.dir("fixtures/llm")
    inputs.dir(fixtures)
    doLast {
        val names = fixtures.asFile.listFiles { f -> f.name.endsWith(".json") }.orEmpty().map { it.name }.sorted()
        destinationDir.resolve("contract/fixtures/llm/index.txt").writeText(names.joinToString("\n", postfix = "\n"))
    }
}
sourceSets.test {
    resources.srcDir(contract.dir("contract"))
}

// all-MiniLM-L6-v2 at the Hugging Face commit intake-service loads, checked by SHA-256 (SPEC 6.9).
// The Docker image copies these files in; the service never downloads at runtime.
val embeddingRevision = "751bff37182d3f1213fa05d7196b954e230abad9"
val embeddingFiles = mapOf(
    "onnx/model.onnx" to "759c3cd2b7fe7e93933ad23c4c9181b7396442a2ed746ec7c1d46192c469c46e",
    "tokenizer.json" to "da0e79933b9ed51798a3ae27893d3c5fa4a201126cef75586296df9b4d2c62a0",
)
val embeddingModelDir = layout.buildDirectory.dir("embedding-model")
val downloadEmbeddingModel by tasks.registering {
    description = "Downloads the embedding model at a pinned revision and checks its SHA-256."
    val dir = embeddingModelDir
    // No declared outputs: Gradle would empty the directory before running, and the Docker build
    // keeps it in a cache mount. Each run checks the files' SHA-256 and downloads only what's wrong.
    doLast {
        fun sha256Of(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        for ((path, sha256) in embeddingFiles) {
            val target = dir.get().file(path.substringAfterLast('/')).asFile
            // Already here and right (the Docker build keeps the directory in a cache): no download.
            if (target.isFile && sha256Of(target) == sha256) continue
            target.parentFile.mkdirs()
            val url = "https://huggingface.co/Xenova/all-MiniLM-L6-v2/resolve/$embeddingRevision/$path"
            val partial = File(target.path + ".part")
            URI(url).toURL().openStream().use { input -> partial.outputStream().use { input.copyTo(it) } }
            val actual = sha256Of(partial)
            check(actual == sha256) { "$path: SHA-256 $actual, expected $sha256" }
            partial.renameTo(target)
        }
    }
}

tasks.test {
    dependsOn(downloadEmbeddingModel)
    systemProperty("intake.embedding.model-dir", embeddingModelDir.get().asFile.path)
}

tasks.named<JavaExec>("run") {
    dependsOn(downloadEmbeddingModel)
    systemProperty("intake.embedding.model-dir", embeddingModelDir.get().asFile.path)
}

tasks.withType<AbstractTestTask>().configureEach {
    failOnNoDiscoveredTests = false
}
