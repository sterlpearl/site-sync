package sitesync.edge

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.output.Slf4jLogConsumer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.utility.MountableFile
import sitesync.common.identity.Pem
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sqs.SqsClient
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * The site key in a TPM (ADR 0013 amendment 5, SPEC 6.1), against swtpm. The edge-agent jar runs
 * in a container built like the Dockerfile's edge-agent-tpm target, plus swtpm and tpm2-abrmd.
 * One test, in order: enrol into the TPM, sync to ingest-api over mutual TLS, renew over mutual
 * TLS, then let the certificate expire while the agent is stopped and renew with a TPM-signed
 * token. The certificates last 1 minute, step-ca's shortest, so this takes about two minutes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TpmIdentityTest {
    private val network = Network.newNetwork()
    private val stepCa = stepCaContainer("localhost,step-ca").withNetwork(network).withNetworkAliases("step-ca")
    private val localstack = LocalStackContainer("localstack/localstack:4.14.0")
        .withServices("sqs").withNetwork(network).withNetworkAliases("localstack")
    private val work: Path = Files.createTempDirectory("tpm-identity")
    private lateinit var ingestApi: GenericContainer<*>
    private lateinit var edge: GenericContainer<*>
    private val http = HttpClient.newHttpClient()

    private fun start() {
        stepCa.start()
        localstack.start()
        SqsClient.builder()
            .endpointOverride(localstack.endpoint)
            .region(Region.of(localstack.region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(localstack.accessKey, localstack.secretKey)))
            .build().use { sqs -> sqs.createQueue { it.queueName("inventory-events") } }
        val server = stepCa.enrolInto(work, "ingest-api", "server", provisioner = "servers", sans = "ingest-api")
        ingestApi = GenericContainer("eclipse-temurin:25-jre")
            .withNetwork(network)
            .withNetworkAliases("ingest-api")
            .withCopyFileToContainer(MountableFile.forHostPath(System.getProperty("sitesync.ingest-api.jar")), "/app/app.jar")
            .withCopyFileToContainer(MountableFile.forHostPath(server), "/identity")
            .withCommand("java", "-jar", "/app/app.jar")
            .withEnv("SQS_ENDPOINT", "http://localstack:4566")
            .withEnv("AWS_REGION", localstack.region)
            .withEnv("AWS_ACCESS_KEY_ID", localstack.accessKey)
            .withEnv("AWS_SECRET_ACCESS_KEY", localstack.secretKey)
            .withEnv("INGEST_TLS_ENABLED", "true")
            .withEnv("INGEST_TLS_DIR", "/identity")
            .withEnv("STEP_CA_URL", "https://step-ca:9000")
            .withLogConsumer(Slf4jLogConsumer(LoggerFactory.getLogger("ingest-api")).withPrefix("ingest-api"))
            .waitingFor(Wait.forLogMessage(".*Startup completed.*", 1).withStartupTimeout(Duration.ofMinutes(2)))
        ingestApi.start()

        edge = GenericContainer(tpmImage())
            .withNetwork(network)
            .withEnv("SITE_ID", "site-a")
            .withEnv("EDGE_DEVICE_KEYS", "scanner-1=$DEVICE_KEY")
            .withEnv("EDGE_DATA_DIR", "/data")
            .withEnv("INGEST_URL", "https://ingest-api:8443")
            .withEnv("EDGE_IDENTITY_ENABLED", "true")
            .withEnv("STEP_CA_URL", "https://step-ca:9000")
            .withEnv("EDGE_IDENTITY_CHECK_EVERY", "2s")
            // step-ca backdates notBefore by a minute, so a "1m" certificate spans two, and 0.75
            // renews it 30s after it's issued.
            .withEnv("EDGE_IDENTITY_RENEW_AFTER", "0.75")
            .withEnv("EDGE_SYNC_STARTUP_DELAY_MAX", "200ms")
            .withEnv("EDGE_SYNC_BACKOFF_CAP", "1s")
            .withEnv("HEARTBEAT_INTERVAL", "1s")
            .withEnv("MICRONAUT_HTTP_SERVICES_INGEST_CONNECT_TTL", "5s")
            .withExposedPorts(8080)
            .withLogConsumer(Slf4jLogConsumer(LoggerFactory.getLogger("edge-tpm")).withPrefix("edge-tpm"))
            .waitingFor(Wait.forLogMessage(".*swtpm ready.*", 1).withStartupTimeout(Duration.ofMinutes(1)))
        edge.start()
    }

    /** edge-agent-tpm's packages (docker/tpm/install-tpm.sh) and ENV, plus swtpm; the jar from this build. */
    private fun tpmImage() = ImageFromDockerfile("site-sync-edge-tpm-test", false)
        .withFileFromPath("install-tpm.sh", Path.of("../docker/tpm/install-tpm.sh"))
        .withFileFromPath("enrol-tpm.sh", Path.of("../docker/tpm/enrol-tpm.sh"))
        .withFileFromClasspath("start-swtpm.sh", "tpm/start-swtpm.sh")
        .withFileFromPath("app.jar", Path.of(System.getProperty("sitesync.edge-agent.jar")))
        .withDockerfileFromBuilder {
            it.from("eclipse-temurin:25-jre")
                .copy("install-tpm.sh", "/tmp/install-tpm.sh")
                .run(
                    "bash /tmp/install-tpm.sh && apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends " +
                        "swtpm swtpm-tools tpm2-abrmd libtss2-tcti-tabrmd0 dbus && rm -rf /var/lib/apt/lists/*",
                )
                .copy("enrol-tpm.sh", "/usr/local/bin/enrol-tpm")
                .copy("start-swtpm.sh", "/usr/local/bin/start-swtpm")
                // As edge-agent-tpm, except the TCTI: tpm2-abrmd here, /dev/tpmrm0 on a real edge.
                .env(
                    mapOf(
                        "EDGE_KEY_STORE" to "tpm",
                        "EDGE_IDENTITY_DIR" to "/identity",
                        "TPM2_PKCS11_STORE" to "/identity/tpm2-pkcs11",
                        "TPM2_PKCS11_TCTI" to "tabrmd:bus_type=session",
                        "TPM2TOOLS_TCTI" to "tabrmd:bus_type=session",
                        "DBUS_SESSION_BUS_ADDRESS" to "unix:path=/run/dbus-session",
                    ),
                )
                .run("chmod +x /usr/local/bin/enrol-tpm /usr/local/bin/start-swtpm")
                .copy("app.jar", "/app/app.jar")
                .entryPoint("/usr/local/bin/start-swtpm")
                .build()
        }

    @AfterAll
    fun stop() {
        if (::edge.isInitialized) edge.stop()
        if (::ingestApi.isInitialized) ingestApi.stop()
        stepCa.stop()
        localstack.stop()
        network.close()
    }

    @Test
    fun `a site whose key is in the TPM enrols, syncs over mutual TLS, and renews before and after expiry`() {
        start()
        val root = work.resolve("root_ca.crt")
        stepCa.copyFileFromContainer("/home/step/certs/root_ca.crt", root.toString())
        edge.copyFileToContainer(MountableFile.forHostPath(root), "/root-ca.crt")

        // Enrolment: the key is generated in the TPM; nothing on disk holds it in the clear.
        val enrolled = sh("CA_ROOT=/root-ca.crt enrol-tpm site-a /identity ${token()} 1m")
        assertTrue("enrolled with its key in the TPM" in enrolled, enrolled)
        assertEquals(listOf("ca-root.crt", "site.crt", "tpm.pin", "tpm2-pkcs11"), sh("ls /identity").lines().filter { it.isNotBlank() })
        assertEquals("600", sh("stat -c %a /identity/tpm.pin").trim())
        val first = certificate()
        assertTrue("already enrolled" in sh("enrol-tpm site-a /identity ${token()}"), "a second run leaves the site alone")
        assertEquals(first.serialNumber, certificate().serialNumber)

        // Sync: the HTTP client presents site.crt, signing with the TPM key.
        startAgent()
        scanAndAwaitSynced("SKU-TPM-1")
        awaitTrue("ingest-api saw the enrolled certificate") { presented(first.serialNumber) }

        // Renewal over mutual TLS with the TPM key, then the new certificate goes to ingest-api.
        awaitTrue("renewed over mutual TLS", timeoutSeconds = 60) { "Renewed the site certificate; valid until" in agentLog() }
        val renewed = certificate()
        assertEquals(first.publicKey, renewed.publicKey, "same key, still in the TPM")
        scanAndAwaitSynced("SKU-TPM-2")
        awaitTrue("ingest-api saw the renewed certificate") { presented(renewed.serialNumber) }

        // Expiry while stopped: the agent renews with a renew token signed by the TPM key.
        stopAgent()
        val wait = Duration.between(Instant.now(), renewed.notAfter.toInstant()).plusSeconds(2)
        if (!wait.isNegative) Thread.sleep(wait.toMillis())
        startAgent()
        awaitTrue("renewed after expiry", timeoutSeconds = 60) { "Renewed the site certificate after it expired" in agentLog() }
        val afterExpiry = certificate()
        assertEquals(first.publicKey, afterExpiry.publicKey)
        scanAndAwaitSynced("SKU-TPM-3")
        awaitTrue("ingest-api saw the certificate renewed after expiry") { presented(afterExpiry.serialNumber) }
    }

    private fun token(): String {
        val result = stepCa.execInContainer(
            "step", "ca", "token", "site-a", "--provisioner", "enrol", "--provisioner-password-file", "/tmp/stepca-password",
            "--not-after", "1h", "--ca-url", "https://localhost:9000", "--root", "/home/step/certs/root_ca.crt",
        )
        check(result.exitCode == 0) { "step ca token failed: ${result.stderr}" }
        return result.stdout.trim()
    }

    private fun sh(command: String): String {
        val result = edge.execInContainer("bash", "-c", command)
        check(result.exitCode == 0) { "`$command` failed (${result.exitCode}): ${result.stdout.take(500)} ${result.stderr.take(1500)}" }
        return result.stdout
    }

    private fun certificate() = Pem.certificates(sh("cat /identity/site.crt")).first()

    private fun startAgent() {
        sh("mkdir -p /data && (nohup java -jar /app/app.jar >>/agent.log 2>&1 & echo \$! >/agent.pid)")
        awaitTrue("agent started", timeoutSeconds = 90) { "Startup completed" in agentLog().substringAfterLast("--- agent stopped ---") }
    }

    private fun stopAgent() {
        sh("kill \$(cat /agent.pid); while kill -0 \$(cat /agent.pid) 2>/dev/null; do sleep 0.2; done; echo --- agent stopped --- >>/agent.log")
    }

    private fun agentLog() = sh("cat /agent.log 2>/dev/null || true")

    private fun presented(serial: BigInteger) = "Site site-a presented certificate serial $serial," in ingestApi.logs

    private fun scanAndAwaitSynced(sku: String) {
        val response = http.send(
            HttpRequest.newBuilder(URI.create("${edgeUrl()}/scans"))
                .header("Authorization", "Bearer $DEVICE_KEY")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"sku":"$sku","type":"RECEIVED","quantity":1}"""))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(200, response.statusCode(), response.body())
        awaitTrue("$sku synced to ingest-api") { """"unsent":0,""" in status() }
    }

    private fun status(): String = http.send(
        HttpRequest.newBuilder(URI.create("${edgeUrl()}/sync/status")).header("Authorization", "Bearer $DEVICE_KEY").build(),
        HttpResponse.BodyHandlers.ofString(),
    ).body()

    private fun edgeUrl() = "http://${edge.host}:${edge.getMappedPort(8080)}"

    private fun awaitTrue(what: String, timeoutSeconds: Long = 30, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000
        while (System.nanoTime() < deadline) {
            if (runCatching(condition).getOrDefault(false)) return
            Thread.sleep(300)
        }
        throw AssertionError("timed out after ${timeoutSeconds}s waiting for: $what\n--- agent log ---\n${runCatching { agentLog().takeLast(4000) }.getOrDefault("")}")
    }

    private companion object {
        const val DEVICE_KEY = "tpm-test-device-key"
    }
}
