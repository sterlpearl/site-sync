package sitesync.ingest

import io.micronaut.context.ApplicationContext
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.utility.MountableFile
import sitesync.common.identity.Pem
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.Principal
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager

/**
 * SPEC 6.2 / ADR 0013 step 2: client certificates at ingest-api, against a real step-ca (configured
 * by docker/step-ca/start.sh, as in compose) and real SQS (LocalStack). The context runs in `both`
 * mode, as compose does; the last tests start a second one in `certificate` mode.
 */
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IngestCertificateTest : TestPropertyProvider {

    private val stepCa: GenericContainer<*> = GenericContainer("smallstep/step-ca:0.30.2")
        .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/start.sh"), "/site-sync/start.sh")
        .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/site.tpl"), "/site-sync/site.tpl")
        .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/server.tpl"), "/site-sync/server.tpl")
        .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/enrol.sh"), "/site-sync/enrol.sh")
        .withEnv("DOCKER_STEPCA_INIT_NAME", "Site Sync Test CA")
        .withEnv("DOCKER_STEPCA_INIT_DNS_NAMES", "localhost")
        .withEnv("DOCKER_STEPCA_INIT_PROVISIONER_NAME", "enrol")
        .withEnv("DOCKER_STEPCA_INIT_PASSWORD_FILE", "/tmp/stepca-password")
        .withEnv("PROVISIONER_PASSWORD_FILE", "/tmp/stepca-password")
        .withEnv("CA_URL", "https://localhost:9000")
        .withCreateContainerCmdModifier {
            it.withEntrypoint("/bin/bash", "-c", "echo test-only-password > /tmp/stepca-password && exec /bin/bash /site-sync/start.sh")
        }
        .withExposedPorts(9000)
        .waitingFor(Wait.forLogMessage(".*Serving HTTPS on :9000.*", 1).withStartupTimeout(Duration.ofSeconds(60)))
    private val localstack = LocalStackContainer("localstack/localstack:4.14.0").withServices("sqs")

    private val work: Path = Files.createTempDirectory("ingest-certificates")
    private val tlsPort = freePort()
    private lateinit var properties: Map<String, String>

    override fun getProperties(): Map<String, String> {
        stepCa.start()
        localstack.start()
        localstack.execInContainer("awslocal", "sqs", "create-queue", "--queue-name", "inventory-events")
        enrol("ingest-api", "server", provisioner = "servers", sans = "ingest-api toxiproxy localhost")
        properties = mapOf(
            "aws.services.sqs.endpoint-override" to localstack.endpoint.toString(),
            "aws.region" to localstack.region,
            "aws.access-key-id" to localstack.accessKey,
            "aws.secret-key" to localstack.secretKey,
            "ingest.auth.mode" to "both",
            "ingest.tls.enabled" to "true",
            "ingest.tls.port" to tlsPort.toString(),
            "ingest.tls.dir" to work.resolve("server").toString(),
            "ingest.tls.ca-url" to "https://localhost:${stepCa.getMappedPort(9000)}",
            "ingest.tls.crl-refresh" to "1s",
        )
        return properties
    }

    @AfterAll
    fun stop() {
        localstack.stop()
        stepCa.stop()
    }

    // --- Sites by certificate ------------------------------------------------------------------

    @Test
    fun `a site's certificate authenticates its batches and heartbeats`() {
        val siteA = enrol("site-a", "site-a")
        assertEquals(202, post(siteA, "site-a", batch("site-a")).statusCode())
        assertEquals(202, post(siteA, "site-a", heartbeat("site-a"), path = "heartbeat").statusCode())
    }

    @Test
    fun `a certificate for another site's path is 403`() {
        val siteA = enrol("site-a", "site-a-403")
        val response = post(siteA, "site-b", batch("site-b"))
        assertEquals(403, response.statusCode())
        assert("credentials are not valid for site site-b" in response.body()) { response.body() }
    }

    @Test
    fun `a certificate wins over a token in both mode`() {
        val siteB = enrol("site-b", "site-b-both")
        assertEquals(403, post(siteB, "site-a", batch("site-a"), token = "test-token-site-a").statusCode())
    }

    @Test
    fun `a certificate for a site that isn't known is 401`() {
        val siteZ = enrol("site-z", "site-z")
        assertEquals(401, post(siteZ, "site-z", batch("site-z")).statusCode())
    }

    @Test
    fun `a certificate naming a site but without the site's URI is 401`() {
        // The servers provisioner can name anything; its template doesn't add the site URI.
        val impostor = enrol("site-a", "impostor", provisioner = "servers", sans = "site-a")
        assertEquals(401, post(impostor, "site-a", batch("site-a")).statusCode())
    }

    @Test
    fun `a revoked certificate is 401 once the CRL has it`() {
        val siteB = enrol("site-b", "site-b-revoked")
        assertEquals(202, post(siteB, "site-b", batch("site-b")).statusCode())
        exec("step ca revoke --cert /tmp/identity-site-b-revoked/site.crt --key /tmp/identity-site-b-revoked/site.key --ca-url https://localhost:9000 --root /home/step/certs/root_ca.crt")

        val deadline = Instant.now().plusSeconds(15)
        var status: Int
        do {
            Thread.sleep(500)
            status = post(siteB, "site-b", batch("site-b")).statusCode()
        } while (status != 401 && Instant.now().isBefore(deadline))
        assertEquals(401, status)
    }

    @Test
    fun `a certificate from another CA fails the TLS handshake`() {
        exec(
            "mkdir -p /tmp/other && cd /tmp/other && " +
                "step certificate create 'Other Root' root.crt root.key --profile root-ca --no-password --insecure -f && " +
                "step certificate create site-a leaf.crt sec1.key --profile leaf --ca root.crt --ca-key root.key --no-password --insecure -f && " +
                "step crypto key format --pkcs8 --pem --no-password --insecure sec1.key > site.key && cat leaf.crt > site.crt",
        )
        val dir = work.resolve("other").also { Files.createDirectories(it) }
        listOf("site.crt", "site.key").forEach { stepCa.copyFileFromContainer("/tmp/other/$it", dir.resolve(it).toString()) }
        Files.copy(work.resolve("server/ca-root.crt"), dir.resolve("ca-root.crt"))
        // The JDK client wouldn't offer a certificate outside the CAs the server names (it sends
        // none, which is a 401); forcing it shows the server rejects it in the handshake.
        assertThrows<SSLHandshakeException> { post(dir, "site-a", batch("site-a"), forceCertificate = true) }
    }

    // --- Tokens in both mode -------------------------------------------------------------------

    @Test
    fun `without a certificate, both mode takes the token`() {
        val noCertificate = work.resolve("server") // only its ca-root.crt is used
        assertEquals(202, post(noCertificate, "site-a", batch("site-a"), token = "test-token-site-a", presentCertificate = false).statusCode())
        assertEquals(401, post(noCertificate, "site-a", batch("site-a"), presentCertificate = false).statusCode())
    }

    // --- ingest-api's own certificate, in a context of its own ----------------------------------

    @Test
    fun `a server certificate that expired while ingest-api was down is renewed at startup and served`() {
        val siteA = enrol("site-a", "site-a-expired-server")
        // A 1-minute server certificate, left to expire, as after downtime longer than its life.
        val remote = "/tmp/identity-expired-server"
        exec(
            "mkdir -p $remote && cd $remote && " +
                "T=\$(step ca token ingest-api --san localhost --provisioner servers --provisioner-password-file /tmp/stepca-password --ca-url https://localhost:9000 --root /home/step/certs/root_ca.crt) && " +
                "step ca certificate ingest-api site.crt sec1.key --token \"\$T\" --not-after 1m --ca-url https://localhost:9000 --root /home/step/certs/root_ca.crt && " +
                "step crypto key format --pkcs8 --pem --no-password --insecure sec1.key > site.key && cp /home/step/certs/root_ca.crt ca-root.crt",
        )
        val dir = work.resolve("expired-server").also { Files.createDirectories(it) }
        listOf("site.crt", "site.key", "ca-root.crt").forEach { stepCa.copyFileFromContainer("$remote/$it", dir.resolve(it).toString()) }
        val notAfter = Pem.certificates(Files.readString(dir.resolve("site.crt"))).first().notAfter.toInstant()
        Thread.sleep(Duration.between(Instant.now(), notAfter).toMillis().coerceAtLeast(0) + 2_000)

        val port = freePort()
        val expired = properties + mapOf(
            "ingest.tls.port" to port.toString(), "micronaut.server.port" to "-1", "ingest.tls.dir" to dir.toString(),
            // Where the platform has no file watcher, the provider re-reads on this schedule (1m in application.yml).
            "micronaut.certificate.file.ingest-server.refresh-interval" to "2s",
        )
        ApplicationContext.run(EmbeddedServer::class.java, expired).use {
            // The handshake fails until the renewed certificate is written and the server reloads it.
            val deadline = Instant.now().plusSeconds(30)
            while (runCatching { post(siteA, "site-a", batch("site-a"), port = port).statusCode() }.getOrNull() != 202) {
                check(Instant.now().isBefore(deadline)) { "ingest-api never served a valid certificate" }
                Thread.sleep(500)
            }
        }
        // Renewal keeps the lifetime (step-ca renews for the same duration), so this one is a minute.
        assert(Pem.certificates(Files.readString(dir.resolve("site.crt"))).first().notAfter.toInstant().isAfter(notAfter))
    }

    // --- certificate mode, in a context of its own ---------------------------------------------

    @Test
    fun `certificate mode ignores tokens, and refuses every certificate until it has a CRL`() {
        val siteA = enrol("site-a", "site-a-certificate-mode")
        val port = freePort()
        val withMode = properties + mapOf("ingest.tls.port" to port.toString(), "micronaut.server.port" to "-1")

        ApplicationContext.run(EmbeddedServer::class.java, withMode + ("ingest.auth.mode" to "certificate")).use {
            awaitCrl { post(siteA, "site-a", batch("site-a"), port = port).statusCode() == 202 }
            assertEquals(401, post(siteA, "site-a", batch("site-a"), token = "test-token-site-a", port = port, presentCertificate = false).statusCode())
        }

        // step-ca unreachable from the start: no CRL ever, so even a valid certificate is refused.
        val noCa = withMode + mapOf("ingest.auth.mode" to "certificate", "ingest.tls.ca-url" to "https://localhost:${freePort()}")
        ApplicationContext.run(EmbeddedServer::class.java, noCa).use {
            Thread.sleep(1_500) // a failed fetch or two
            assertEquals(401, post(siteA, "site-a", batch("site-a"), port = port).statusCode())
        }
    }

    // --- Helpers ---------------------------------------------------------------------------------

    /** docker/step-ca/enrol.sh in the CA's container, then the three files copied out. */
    private fun enrol(name: String, label: String, provisioner: String = "enrol", sans: String = ""): Path {
        val remote = "/tmp/identity-$label"
        exec("PROVISIONER=$provisioner SANS='$sans' bash /site-sync/enrol.sh $name $remote")
        val dir = work.resolve(label).also { Files.createDirectories(it) }
        listOf("site.crt", "site.key", "ca-root.crt").forEach { stepCa.copyFileFromContainer("$remote/$it", dir.resolve(it).toString()) }
        return dir
    }

    private fun exec(command: String) {
        val result = stepCa.execInContainer("bash", "-c", command)
        check(result.exitCode == 0) { "`$command` failed (${result.exitCode}): ${result.stderr.take(500)}" }
    }

    private fun post(
        identity: Path,
        site: String,
        body: String,
        path: String = "events:batch",
        token: String? = null,
        port: Int = tlsPort,
        presentCertificate: Boolean = true,
        forceCertificate: Boolean = false,
    ): HttpResponse<String> {
        val root = Pem.certificates(Files.readString(identity.resolve("ca-root.crt"))).first()
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("root", root) }) }
        val keys = if (!presentCertificate) null else {
            val chain = Pem.certificates(Files.readString(identity.resolve("site.crt")))
            val key = Pem.privateKey(Files.readString(identity.resolve("site.key")))
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(KeyStore.getInstance("PKCS12").apply { load(null); setKeyEntry("site", key, CharArray(0), chain.toTypedArray()) }, CharArray(0))
            }.keyManagers.map { if (forceCertificate) AlwaysOffer(it as X509KeyManager) else it }.toTypedArray()
        }
        val tls = SSLContext.getInstance("TLS").apply { init(keys, trust.trustManagers, SecureRandom()) }
        val request = HttpRequest.newBuilder(URI("https://localhost:$port/v1/sites/$site/$path"))
            .header("Content-Type", "application/json")
            .apply { token?.let { header("Authorization", "Bearer $it") } }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return HttpClient.newBuilder().sslContext(tls).build().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
    }

    private fun awaitCrl(ready: () -> Boolean) {
        val deadline = Instant.now().plusSeconds(15)
        while (!ready()) {
            check(Instant.now().isBefore(deadline)) { "never accepted the certificate" }
            Thread.sleep(250)
        }
    }

    private fun batch(site: String) = """
        {"batchId":"${UUID.randomUUID()}","events":[{"schemaVersion":1,"eventId":"${UUID.randomUUID()}","siteId":"$site",
         "siteSeq":1,"sku":"SKU-1","type":"COUNTED","quantity":3,"occurredAt":"${Instant.now()}"}]}
    """.trimIndent()

    private fun heartbeat(site: String) =
        """{"schemaVersion":1,"siteId":"$site","sentAt":"${Instant.now()}","highestSiteSeq":0,"unsent":0}"""

    /** Offers the one certificate whatever CAs the server asks for. */
    private class AlwaysOffer(private val keys: X509KeyManager) : X509ExtendedKeyManager(), X509KeyManager by keys {
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = "site"
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = "site"
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }
}
