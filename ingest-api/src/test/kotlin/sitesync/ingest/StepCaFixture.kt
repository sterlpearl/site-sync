package sitesync.ingest

import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** The pinned step-ca, configured by docker/step-ca/start.sh as compose configures it (ADR 0013). */
fun stepCaContainer(): GenericContainer<*> = GenericContainer("smallstep/step-ca:0.30.2")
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
        // The password file has to exist before the image's init runs.
        it.withEntrypoint("/bin/bash", "-c", "echo test-only-password > /tmp/stepca-password && exec /bin/bash /site-sync/start.sh")
    }
    .withExposedPorts(9000)
    .waitingFor(Wait.forLogMessage(".*Serving HTTPS on :9000.*", 1).withStartupTimeout(Duration.ofSeconds(60)))

fun GenericContainer<*>.execOk(command: String) {
    val result = execInContainer("bash", "-c", command)
    check(result.exitCode == 0) { "`$command` failed (${result.exitCode}): ${result.stderr.take(500)}" }
}

/**
 * docker/step-ca/enrol.sh in the CA's container, then site.crt, site.key and ca-root.crt copied
 * into [dir]/[label].
 */
fun GenericContainer<*>.enrolInto(dir: Path, name: String, label: String, provisioner: String = "enrol", sans: String = ""): Path {
    val remote = "/tmp/identity-$label"
    execOk("PROVISIONER=$provisioner SANS='$sans' bash /site-sync/enrol.sh $name $remote")
    val target = dir.resolve(label).also { Files.createDirectories(it) }
    listOf("site.crt", "site.key", "ca-root.crt").forEach { copyFileFromContainer("$remote/$it", target.resolve(it).toString()) }
    return target
}

/**
 * Site certificates for tests that aren't about TLS: one step-ca for the whole test JVM, and one
 * leaf per site, sent the way the load balancer forwards it (`ingest.auth.client-certificate:
 * alb`, the test default in application-test.yml). IngestCertificateTest and
 * IngestAlbCertificateTest cover the certificate checks themselves.
 */
object TestSites {
    private val ca by lazy { stepCaContainer().also { it.start() } }
    private val dir by lazy { Files.createTempDirectory("test-sites") }
    private val leaves = java.util.concurrent.ConcurrentHashMap<String, java.security.cert.X509Certificate>()

    fun leaf(site: String): java.security.cert.X509Certificate = leaves.computeIfAbsent(site) {
        sitesync.common.identity.Pem.certificates(Files.readString(ca.enrolInto(dir, site, site).resolve("site.crt"))).first()
    }

    /** What the load balancer adds in verify mode: the leaf as URL-encoded PEM with `+=/` left as is, and its serial in hex. */
    fun albHeaders(leaf: java.security.cert.X509Certificate): List<Pair<String, String>> {
        // URLEncoder is form encoding (a space becomes +); the load balancer's is percent encoding.
        val encoded = java.net.URLEncoder.encode(sitesync.common.identity.Pem.encode(leaf), Charsets.UTF_8).replace("+", "%20")
            .replace("%2B", "+").replace("%2F", "/").replace("%3D", "=")
        return listOf(
            AlbCertificate.LEAF to encoded,
            AlbCertificate.SERIAL to leaf.serialNumber.toString(16).uppercase(),
            "X-Amzn-Mtls-Clientcert-Subject" to leaf.subjectX500Principal.name,
        )
    }

    fun albHeaders(site: String) = albHeaders(leaf(site))
}
