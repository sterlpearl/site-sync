package sitesync.ingest

import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.localstack.LocalStackContainer
import sitesync.common.identity.Pem
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * SPEC 7.1 / ADR 0013 amendment 3: in AWS the load balancer does mutual TLS and forwards the
 * verified leaf in `X-Amzn-Mtls-Clientcert-Leaf`; ingest-api (`ingest.auth.client-certificate:
 * alb`) takes the site from it. The certificates are real ones from step-ca, sent over plain HTTP
 * in the headers as the load balancer sends them.
 */
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IngestAlbCertificateTest : TestPropertyProvider {

    private val stepCa = stepCaContainer()
    private val localstack = LocalStackContainer("localstack/localstack:4.14.0").withServices("sqs")
    private val work: Path = Files.createTempDirectory("ingest-alb")

    @Inject
    lateinit var server: EmbeddedServer

    override fun getProperties(): Map<String, String> {
        stepCa.start()
        localstack.start()
        localstack.execInContainer("awslocal", "sqs", "create-queue", "--queue-name", "inventory-events")
        return mapOf(
            "aws.services.sqs.endpoint-override" to localstack.endpoint.toString(),
            "aws.region" to localstack.region,
            "aws.access-key-id" to localstack.accessKey,
            "aws.secret-key" to localstack.secretKey,
            "ingest.auth.mode" to "certificate",
            "ingest.auth.client-certificate" to "alb",
        )
    }

    @AfterAll
    fun stop() {
        localstack.stop()
        stepCa.stop()
    }

    @Test
    fun `the load balancer's leaf header authenticates a site's batches and heartbeats`() {
        val siteA = leaf("site-a", "a")
        assertEquals(202, post("site-a", batch("site-a"), albHeaders(siteA)).statusCode())
        assertEquals(202, post("site-a", heartbeat("site-a"), albHeaders(siteA), path = "heartbeat").statusCode())
    }

    @Test
    fun `a leaf for another site's path is 403`() {
        assertEquals(403, post("site-b", batch("site-b"), albHeaders(leaf("site-a", "a-403"))).statusCode())
    }

    @Test
    fun `no certificate headers is 401 in certificate mode`() {
        assertEquals(401, post("site-a", batch("site-a"), emptyList()).statusCode())
    }

    @Test
    fun `a second value for any of the load balancer's headers is 401`() {
        val siteA = albHeaders(leaf("site-a", "a-dup"))
        val siteB = albHeaders(leaf("site-b", "b-dup"))
        // A client adding its own leaf header next to the load balancer's, in either order.
        assertEquals(401, post("site-b", batch("site-b"), siteA + siteB).statusCode())
        assertEquals(401, post("site-b", batch("site-b"), siteB + siteA).statusCode())
        assertEquals(401, post("site-a", batch("site-a"), siteA + ("X-Amzn-Mtls-Clientcert-Subject" to "CN=site-b") + ("X-Amzn-Mtls-Clientcert-Subject" to "CN=site-a")).statusCode())
    }

    @Test
    fun `a serial header that is missing or doesn't match the leaf is 401`() {
        val a = leaf("site-a", "a-serial")
        val b = leaf("site-a", "a-serial-other")
        assertEquals(401, post("site-a", batch("site-a"), albHeaders(a).filterNot { it.first == AlbCertificate.SERIAL }).statusCode())
        val mismatched = albHeaders(a).map { if (it.first == AlbCertificate.SERIAL) it.first to b.serialNumber.toString(16) else it }
        assertEquals(401, post("site-a", batch("site-a"), mismatched).statusCode())
    }

    @Test
    fun `a leaf for a site that isn't known, or without the site URI, is 401`() {
        assertEquals(401, post("site-z", batch("site-z"), albHeaders(leaf("site-z", "z"))).statusCode())
        assertEquals(401, post("site-a", batch("site-a"), albHeaders(leaf("site-a", "impostor", provisioner = "servers", sans = "site-a"))).statusCode())
    }

    @Test
    fun `URL decoding keeps base64's plus signs, which the load balancer doesn't encode`() {
        assertEquals("ab+c/d=\n", AlbCertificate.urlDecode("ab+c/d=%0A"))
    }

    // --- Helpers ---------------------------------------------------------------------------------

    private fun leaf(name: String, label: String, provisioner: String = "enrol", sans: String = "") =
        Pem.certificates(Files.readString(stepCa.enrolInto(work, name, label, provisioner, sans).resolve("site.crt"))).first()

    /** What the load balancer adds in verify mode: the leaf as URL-encoded PEM with `+=/` left as is, and its serial in hex. */
    private fun albHeaders(leaf: java.security.cert.X509Certificate): List<Pair<String, String>> {
        // URLEncoder is form encoding (a space becomes +); the load balancer's is percent encoding.
        val encoded = URLEncoder.encode(Pem.encode(leaf), Charsets.UTF_8).replace("+", "%20")
            .replace("%2B", "+").replace("%2F", "/").replace("%3D", "=")
        return listOf(
            AlbCertificate.LEAF to encoded,
            AlbCertificate.SERIAL to leaf.serialNumber.toString(16).uppercase(),
            "X-Amzn-Mtls-Clientcert-Subject" to leaf.subjectX500Principal.name,
        )
    }

    private fun post(site: String, body: String, headers: List<Pair<String, String>>, path: String = "events:batch"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://localhost:${server.port}/v1/sites/$site/$path"))
            .header("Content-Type", "application/json")
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
    }

    private fun batch(site: String) = """
        {"batchId":"${UUID.randomUUID()}","events":[{"schemaVersion":1,"eventId":"${UUID.randomUUID()}","siteId":"$site",
         "siteSeq":1,"sku":"SKU-1","type":"COUNTED","quantity":3,"occurredAt":"${Instant.now()}"}]}
    """.trimIndent()

    private fun heartbeat(site: String) =
        """{"schemaVersion":1,"siteId":"$site","sentAt":"${Instant.now()}","highestSiteSeq":0,"unsent":0}"""
}
