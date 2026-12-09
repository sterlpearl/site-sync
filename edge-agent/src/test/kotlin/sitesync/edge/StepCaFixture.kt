package sitesync.edge

import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * The pinned step-ca, configured by docker/step-ca/start.sh as compose configures it (ADR 0013).
 * [dnsNames]: the names its own certificate is valid for, e.g. `localhost,step-ca` when containers
 * on a network reach it as `step-ca`.
 */
fun stepCaContainer(dnsNames: String = "localhost"): GenericContainer<*> = GenericContainer("smallstep/step-ca:0.30.2")
    .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/start.sh"), "/site-sync/start.sh")
    .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/site.tpl"), "/site-sync/site.tpl")
    .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/server.tpl"), "/site-sync/server.tpl")
    .withCopyFileToContainer(MountableFile.forHostPath("../docker/step-ca/enrol.sh"), "/site-sync/enrol.sh")
    .withEnv("DOCKER_STEPCA_INIT_NAME", "Site Sync Test CA")
    .withEnv("DOCKER_STEPCA_INIT_DNS_NAMES", dnsNames)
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

/**
 * docker/step-ca/enrol.sh in the CA's container, then site.crt, site.key and ca-root.crt copied
 * into [dir]/[label]. PROVISIONER=servers with [sans] enrols a server certificate instead.
 */
fun GenericContainer<*>.enrolInto(dir: Path, name: String, label: String, provisioner: String = "enrol", sans: String = ""): Path {
    val remote = "/tmp/identity-$label"
    val result = execInContainer("bash", "-c", "PROVISIONER=$provisioner SANS='$sans' bash /site-sync/enrol.sh $name $remote")
    check(result.exitCode == 0) { "enrol.sh $name failed (${result.exitCode}): ${result.stderr.take(500)}" }
    val target = dir.resolve(label).also { Files.createDirectories(it) }
    listOf("site.crt", "site.key", "ca-root.crt").forEach { copyFileFromContainer("$remote/$it", target.resolve(it).toString()) }
    return target
}
