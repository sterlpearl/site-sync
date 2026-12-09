package sitesync.edge

import io.micronaut.serde.ObjectMapper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import sitesync.common.identity.CertificateRenewer.Outcome
import sitesync.common.identity.Jose
import sitesync.common.identity.Pem
import sitesync.common.identity.RenewalRefusedException
import sitesync.common.identity.StepCaClient
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509CRL
import java.time.Clock
import java.time.Duration
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * ADR 0013 / SPEC 6.1 against a real step-ca, the pinned image configured by
 * docker/step-ca/start.sh: enrolment, renewal over mutual TLS, renewal after expiry, and refusal
 * once revoked. step-ca 0.30.2 is pinned because renewal after expiry has broken in another
 * version (smallstep/certificates#1843); this is the test that has to pass to change it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SiteIdentityTest {

    private val stepCa: GenericContainer<*> = GenericContainer("smallstep/step-ca:0.30.2")
        .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/start.sh"), "/site-sync/start.sh")
        .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/site.tpl"), "/site-sync/site.tpl")
        .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/enrol.sh"), "/site-sync/enrol.sh")
        .withEnv("DOCKER_STEPCA_INIT_NAME", "Site Sync Test CA")
        .withEnv("DOCKER_STEPCA_INIT_DNS_NAMES", "localhost")
        .withEnv("DOCKER_STEPCA_INIT_PROVISIONER_NAME", "enrol")
        .withEnv("DOCKER_STEPCA_INIT_PASSWORD_FILE", "/tmp/stepca-password")
        .withEnv("PROVISIONER_PASSWORD_FILE", "/tmp/stepca-password")
        .withEnv("CA_URL", "https://localhost:9000")
        .withCreateContainerCmdModifier {
            // The password file has to exist before the image's init runs.
            it.withEntrypoint("/bin/bash", "-c", "echo test-only-password > /tmp/stepca-password && exec /bin/bash /site-sync/start.sh")
        }
        .withExposedPorts(9000)
        .waitingFor(Wait.forLogMessage(".*Serving HTTPS on :9000.*", 1).withStartupTimeout(Duration.ofSeconds(60)))
        .also { it.start() }

    private val caUrl = URI("https://localhost:${stepCa.getMappedPort(9000)}")
    private val json = ObjectMapper.getDefault()

    @AfterAll
    fun stop() = stepCa.stop()

    @Test
    fun `enrolment writes the site certificate, its PKCS#8 key and the root, with ADR 0013's profile`(@TempDir dir: Path) {
        enrol("site-a", dir)
        val chain = Pem.certificates(Files.readString(dir.resolve("site.crt")))
        assertEquals(2, chain.size, "site certificate + intermediate")
        val leaf = chain.first()
        assertEquals("site-a", StepCaClient.commonName(leaf))
        assertEquals(listOf("1.3.6.1.5.5.7.3.2"), leaf.extendedKeyUsage, "clientAuth only")
        assertEquals(listOf("spiffe://site-sync/site/site-a"), leaf.subjectAlternativeNames.filter { it[0] == 6 }.map { it[1] })
        // 24 hours; step-ca backdates notBefore by a minute for clock skew.
        val lifetime = Duration.between(leaf.notBefore.toInstant(), leaf.notAfter.toInstant())
        assertTrue(lifetime >= Duration.ofHours(24) && lifetime <= Duration.ofHours(24).plusMinutes(2), "lifetime $lifetime")
        Pem.privateKey(Files.readString(dir.resolve("site.key"))) // PKCS#8, loadable by the JDK alone
        Pem.certificates(Files.readString(dir.resolve("ca-root.crt")))

        // Enrolling again leaves the existing key alone.
        val key = Files.readString(dir.resolve("site.key"))
        enrol("site-a", dir)
        assertEquals(key, Files.readString(dir.resolve("site.key")))
    }

    @Test
    fun `a fresh certificate isn't renewed until two-thirds of its lifetime has passed`(@TempDir dir: Path) {
        enrol("site-a", dir)
        assertEquals(Outcome.NOT_DUE, worker(dir, "site-a").renewIfDue())
    }

    @Test
    fun `renewal over mutual TLS replaces the certificate, keeping the key`(@TempDir dir: Path) {
        issue("site-a", dir, lifetime = "10m")
        val before = leaf(dir)
        val outcome = worker(dir, "site-a", renewAfter = 0.0).renewIfDue()
        val after = leaf(dir)
        assertEquals(Outcome.RENEWED, outcome)
        assertNotEquals(before.serialNumber, after.serialNumber)
        assertEquals(before.publicKey, after.publicKey, "the same key")
        // The same lifetime from now: not earlier than before (it can fall in the same second).
        assertTrue(!after.notAfter.before(before.notAfter))
        assertEquals(2, Pem.certificates(Files.readString(dir.resolve("site.crt"))).size, "still certificate + intermediate")
    }

    @Test
    fun `an expired certificate is renewed with a renew token, since TLS can't use it`(@TempDir dir: Path) {
        issue("site-a", dir, lifetime = "1m")
        val before = leaf(dir)
        Thread.sleep(Duration.between(java.time.Instant.now(), before.notAfter.toInstant()).toMillis().coerceAtLeast(0) + 2_000)

        val worker = worker(dir, "site-a")
        assertEquals(Outcome.RENEWED_AFTER_EXPIRY, worker.renewIfDue())
        val after = leaf(dir)
        assertEquals(before.publicKey, after.publicKey)
        assertTrue(after.notAfter.toInstant().isAfter(java.time.Instant.now()), "valid again")
        // And it renews normally from then on.
        assertEquals(Outcome.RENEWED, worker(dir, "site-a", renewAfter = 0.0).renewIfDue())
    }

    @Test
    fun `a revoked certificate can't be renewed, and its serial is in the CRL`(@TempDir dir: Path) {
        issue("site-b", dir, lifetime = "10m")
        val serial = leaf(dir).serialNumber
        stepCa.copyFileToContainer(MountableFile.forHostPath(dir.resolve("site.crt")), "/tmp/revoke.crt")
        stepCa.copyFileToContainer(MountableFile.forHostPath(dir.resolve("site.key")), "/tmp/revoke.key")
        exec("step ca revoke --cert /tmp/revoke.crt --key /tmp/revoke.key --ca-url https://localhost:9000 --root /home/step/certs/root_ca.crt")

        assertThrows<RenewalRefusedException> { worker(dir, "site-b", renewAfter = 0.0).renewIfDue() }
        assertTrue(crl(dir).revokedCertificates.any { it.serialNumber == serial }, "serial $serial in the CRL")
    }

    @Test
    fun `a certificate for another site is refused before anything is sent`(@TempDir dir: Path) {
        enrol("site-b", dir)
        val e = assertThrows<IllegalStateException> { worker(dir, "site-a", renewAfter = 0.0).renewIfDue() }
        assertTrue(e.message!!.contains("for site-b"), e.message)
    }

    @Test
    fun `DER ECDSA signatures become JOSE's fixed-width r and s`() {
        // SEQUENCE { INTEGER 0x00ff (leading zero for sign), INTEGER 0x01 }
        val der = byteArrayOf(0x30, 0x07, 0x02, 0x02, 0x00, 0xff.toByte(), 0x02, 0x01, 0x01)
        val raw = Jose.derToRaw(der, 4)
        assertEquals(listOf(0, 0, 0, 0xff, 0, 0, 0, 1), raw.map { it.toInt() and 0xff })
    }

    // --- Helpers ----------------------------------------------------------------------------------

    private fun worker(dir: Path, site: String, renewAfter: Double = 0.67) =
        RenewalWorker(
            SiteIdentityConfig(true, dir, caUrl, Duration.ofMinutes(10), renewAfter, SiteIdentityConfig.KeyStoreKind.FILE, Path.of("unused")),
            json, Clock.systemUTC(), site, { },
        )

    private fun leaf(dir: Path) = Pem.certificates(Files.readString(dir.resolve("site.crt"))).first()

    /** docker/step-ca/enrol.sh in the CA's container, as compose's enrol service runs it. */
    private fun enrol(site: String, dir: Path) {
        val remote = "/tmp/identity-${dir.fileName}"
        exec("mkdir -p $remote")
        if (Files.exists(dir.resolve("site.key"))) {
            listOf("site.crt", "site.key", "ca-root.crt").forEach { stepCa.copyFileToContainer(MountableFile.forHostPath(dir.resolve(it)), "$remote/$it") }
        }
        exec("bash /site-sync/enrol.sh $site $remote")
        copyOut(remote, dir)
    }

    /** A certificate with a chosen lifetime, which enrol.sh doesn't offer. */
    private fun issue(site: String, dir: Path, lifetime: String) {
        val remote = "/tmp/issue-${dir.fileName}"
        exec(
            "mkdir -p $remote && cd $remote && " +
                "T=\$(step ca token $site --provisioner enrol --provisioner-password-file /tmp/stepca-password --ca-url https://localhost:9000 --root /home/step/certs/root_ca.crt) && " +
                "step ca certificate $site site.crt sec1.key --token \"\$T\" --not-after $lifetime --ca-url https://localhost:9000 --root /home/step/certs/root_ca.crt && " +
                "step crypto key format --pkcs8 --pem --no-password --insecure sec1.key > site.key && cp /home/step/certs/root_ca.crt ca-root.crt",
        )
        copyOut(remote, dir)
    }

    private fun copyOut(remote: String, dir: Path) {
        listOf("site.crt", "site.key", "ca-root.crt").forEach { stepCa.copyFileFromContainer("$remote/$it", dir.resolve(it).toString()) }
    }

    private fun exec(command: String) {
        val result = stepCa.execInContainer("bash", "-c", command)
        check(result.exitCode == 0) { "`$command` failed (${result.exitCode}): ${result.stderr.take(500)}" }
    }

    private fun crl(dir: Path): X509CRL {
        val root = Pem.certificates(Files.readString(dir.resolve("ca-root.crt"))).first()
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("root", root) }) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, SecureRandom()) }
        val body = HttpClient.newBuilder().sslContext(tls).build().use {
            it.send(HttpRequest.newBuilder(caUrl.resolve("/1.0/crl")).build(), HttpResponse.BodyHandlers.ofByteArray()).body()
        }
        return CertificateFactory.getInstance("X.509").generateCRL(body.inputStream()) as X509CRL
    }
}
