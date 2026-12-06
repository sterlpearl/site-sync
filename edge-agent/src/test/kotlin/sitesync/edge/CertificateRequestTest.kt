package sitesync.edge

import io.micronaut.json.JsonMapper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import sitesync.common.identity.CertificateRequest
import sitesync.common.identity.Pem
import sitesync.common.identity.RenewalRefusedException
import sitesync.common.identity.StepCaClient
import org.junit.jupiter.api.assertThrows
import java.net.URI
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * TPM enrolment's certificate request and step-ca's sign call (ADR 0013 amendment 5), with a
 * software key: the same code TpmIdentityTest runs with the key in a TPM.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CertificateRequestTest {
    private val stepCa = stepCaContainer().also { it.start() }
    private val root = Files.createTempFile("root", ".crt").also { stepCa.copyFileFromContainer("/home/step/certs/root_ca.crt", it.toString()) }
    private val ca = StepCaClient(
        URI.create("https://localhost:${stepCa.getMappedPort(9000)}"),
        Pem.certificates(Files.readString(root)).first(),
        JsonMapper.createDefault(),
        Clock.systemUTC(),
    )

    @AfterAll
    fun stop() = stepCa.stop()

    private fun key() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun token(site: String): String {
        val result = stepCa.execInContainer(
            "step", "ca", "token", site, "--provisioner", "enrol", "--provisioner-password-file", "/tmp/stepca-password",
            "--not-after", "1h", "--ca-url", "https://localhost:9000", "--root", "/home/step/certs/root_ca.crt",
        )
        check(result.exitCode == 0) { result.stderr }
        return result.stdout.trim()
    }

    @Test
    fun `step-ca signs the request as a site certificate for the request's key`() {
        val pair = key()
        val chain = ca.sign(CertificateRequest.pem("site-a", pair.public, pair.private), token("site-a"), "1m")
        val leaf = chain.first()
        assertEquals(pair.public, leaf.publicKey)
        assertEquals("site-a", StepCaClient.commonName(leaf))
        assertEquals(listOf("spiffe://site-sync/site/site-a"), leaf.subjectAlternativeNames.map { it[1] }, "the site template's URI only")
        // step-ca backdates notBefore by a minute, so the lifetime counts from now.
        val left = Duration.between(Instant.now(), leaf.notAfter.toInstant())
        assertTrue(left > Duration.ofSeconds(50) && left <= Duration.ofMinutes(1), "expires in about a minute: $left")
        assertEquals(2, chain.size, "leaf and intermediate")
    }

    @Test
    fun `a request for another site than the token's is refused`() {
        val pair = key()
        val refused = assertThrows<RenewalRefusedException> {
            ca.sign(CertificateRequest.pem("site-b", pair.public, pair.private), token("site-a"))
        }
        assertTrue("40" in refused.message!!, refused.message)
    }
}
