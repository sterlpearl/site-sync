package sitesync.ingest

import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.json.JsonMapper
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.localstack.LocalStackContainer
import sitesync.common.EventBatch
import sitesync.common.EventType
import sitesync.common.InventoryEvent
import sitesync.common.SiteId
import sitesync.common.Sku
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sqs.SqsClient
import java.time.Instant
import java.util.UUID

/** SPEC 6.2: one site over its limit gets 429 with Retry-After; another site is unaffected. */
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IngestRateLimitTest : TestPropertyProvider {

    private val localstack = LocalStackContainer("localstack/localstack:4.14.0").withServices("sqs")

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var json: JsonMapper

    override fun getProperties(): Map<String, String> {
        localstack.start()
        SqsClient.builder()
            .endpointOverride(localstack.endpoint)
            .region(Region.of(localstack.region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(localstack.accessKey, localstack.secretKey)))
            .build().use { it.createQueue { q -> q.queueName("inventory-events") } }
        return mapOf(
            "aws.services.sqs.endpoint-override" to localstack.endpoint.toString(),
            "aws.region" to localstack.region,
            "aws.access-key-id" to localstack.accessKey,
            "aws.secret-key" to localstack.secretKey,
            // A full batch, then 50 events a second.
            "ingest.rate-limit.events-per-second" to "50",
            "ingest.rate-limit.burst" to "500",
        )
    }

    @AfterAll
    fun stop() = localstack.stop()

    @Test
    fun `a site over its limit gets 429 with Retry-After while another site is unaffected`() {
        assertEquals(HttpStatus.ACCEPTED, post("site-a", SITE_A, batchOf("site-a", 500)).status)

        val throttled = assertThrows<HttpClientResponseException> { post("site-a", SITE_A, batchOf("site-a", 100)) }
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, throttled.status)
        // 100 events at 50/s: about 2s, rounded up to whole seconds.
        assertEquals("2", throttled.response.headers.get("Retry-After"))

        // Site B has its own bucket.
        assertEquals(HttpStatus.ACCEPTED, post("site-b", SITE_B, batchOf("site-b", 500)).status)

        // Waiting out the Retry-After is enough.
        Thread.sleep(2_000)
        assertEquals(HttpStatus.ACCEPTED, post("site-a", SITE_A, batchOf("site-a", 100)).status)
    }

    private fun batchOf(site: String, count: Int) = EventBatch(
        batchId = UUID.randomUUID(),
        events = (1..count).map { seq ->
            InventoryEvent(UUID.randomUUID(), SiteId(site), seq.toLong(), Sku("SKU-1"), EventType.RECEIVED, 1, Instant.now())
        },
    )

    /** Presents [credential]'s site certificate, as the load balancer forwards it (TestSites). */
    private fun post(site: String, credential: String, batch: EventBatch): HttpResponse<String> {
        val request = HttpRequest.POST("/v1/sites/$site/events:batch", json.writeValueAsString(batch)).contentType(MediaType.APPLICATION_JSON_TYPE)
        TestSites.albHeaders(credential).forEach { (name, value) -> request.header(name, value) }
        return client.toBlocking().exchange(request, String::class.java)
    }

    private companion object {
        const val SITE_A = "site-a"
        const val SITE_B = "site-b"
    }
}
