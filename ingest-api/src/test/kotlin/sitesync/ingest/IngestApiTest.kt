package sitesync.ingest

import eu.rekawek.toxiproxy.Proxy
import eu.rekawek.toxiproxy.ToxiproxyClient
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
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.Network
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.toxiproxy.ToxiproxyContainer
import sitesync.common.EventBatch
import sitesync.common.EventType
import sitesync.common.Heartbeat
import sitesync.common.HeartbeatReceived
import sitesync.common.InventoryEvent
import sitesync.common.SiteId
import sitesync.common.Sku
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.Message
import java.time.Instant
import java.util.UUID

/**
 * ingest-api against real SQS (LocalStack), reached through Toxiproxy so a test can cut the connection.
 * The test reads the queue directly from LocalStack, bypassing the proxy.
 */
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IngestApiTest : TestPropertyProvider {

    private val network = Network.newNetwork()
    private val localstack = LocalStackContainer("localstack/localstack:4.14.0")
        .withServices("sqs")
        .withNetwork(network)
        .withNetworkAliases("localstack")
    private val toxiproxy = ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.13.0")
        .withNetwork(network)
        .withExposedPorts(8474, PROXY_PORT)

    private lateinit var sqsProxy: Proxy
    private lateinit var sqs: SqsClient
    private lateinit var queueUrl: String

    // Field injection: with TestPropertyProvider, JUnit creates this instance before the context exists.
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var json: JsonMapper

    @Inject
    lateinit var spans: InMemorySpanExporter

    /** Called before the application context starts, so the containers and the queue exist first. */
    override fun getProperties(): Map<String, String> {
        localstack.start()
        toxiproxy.start()
        sqsProxy = ToxiproxyClient(toxiproxy.host, toxiproxy.controlPort)
            .createProxy("sqs", "0.0.0.0:$PROXY_PORT", "localstack:4566")
        sqs = SqsClient.builder()
            .endpointOverride(localstack.endpoint)
            .region(Region.of(localstack.region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(localstack.accessKey, localstack.secretKey)))
            .build()
        queueUrl = sqs.createQueue { it.queueName("inventory-events") }.queueUrl()

        return mapOf(
            "aws.services.sqs.endpoint-override" to "http://${toxiproxy.host}:${toxiproxy.getMappedPort(PROXY_PORT)}",
            "aws.region" to localstack.region,
            "aws.access-key-id" to localstack.accessKey,
            "aws.secret-key" to localstack.secretKey,
            // IngestRateLimitTest covers the limit; keep it out of the way here.
            "ingest.rate-limit.events-per-second" to "1000000",
            "ingest.rate-limit.burst" to "1000000",
        )
    }

    @AfterEach
    fun reconnect() {
        if (!sqsProxy.isEnabled) sqsProxy.enable()
    }

    @AfterAll
    fun stopContainers() {
        sqs.close()
        toxiproxy.stop()
        localstack.stop()
        network.close()
    }

    // --- 202 ---------------------------------------------------------------------------------

    @Test
    fun `202 publishes one message per event, across SendMessageBatch chunks, with attributes`() {
        val batch = batchOf(23) // 3 chunks: 10 + 10 + 3

        val response = post("site-a", SITE_A, batch)

        assertEquals(HttpStatus.ACCEPTED, response.status)
        assertEquals(BatchAccepted(batch.batchId, 23), json.readValue(requireNotNull(response.body()), BatchAccepted::class.java))

        val messages = drain(expected = 23)
        assertEquals(batch.events.toSet(), messages.map { json.readValue(it.body(), InventoryEvent::class.java) }.toSet())
        for (message in messages) {
            val event = json.readValue(message.body(), InventoryEvent::class.java)!!
            val attributes = message.messageAttributes().mapValues { it.value.stringValue() }
            assertEquals(
                mapOf("kind" to "event", "siteId" to "site-a", "eventId" to event.eventId.toString(), "batchId" to batch.batchId.toString()),
                attributes - "traceparent",
            )
            assertTrue(TRACEPARENT.matches(attributes.getValue("traceparent")), attributes.getValue("traceparent"))
        }
    }

    @Test
    fun `each event continues its scan's trace in a publish span, linked to the batch request, and the context moves to an attribute`() {
        spans.reset()
        val scanTrace = "4bf92f3577b34da6a3ce929d0e0e4736"
        val scanSpan = "00f067aa0ba902b7"
        val traced = batchOf(2).let { b ->
            b.copy(events = listOf(b.events[0].copy(traceparent = "00-$scanTrace-$scanSpan-01"), b.events[1].copy(traceparent = "garbage")))
        }

        assertEquals(HttpStatus.ACCEPTED, post("site-a", SITE_A, traced).status)
        val messages = drain(expected = 2).associateBy { it.messageAttributes().getValue("eventId").stringValue() }

        val publishes = spans.finishedSpanItems.filter { it.name == "inventory-events publish" }
        assertEquals(2, publishes.size)
        val server = spans.finishedSpanItems.single { it.kind == SpanKind.SERVER }
        for (publish in publishes) {
            assertEquals(SpanKind.PRODUCER, publish.kind)
            assertEquals(listOf(server.spanContext), publish.links.map { it.spanContext }, "linked to the batch request")
        }

        val first = traced.events[0]
        val continued = publishes.single { it.attributes.get(AttributeKey.stringKey("event.id")) == first.eventId.toString() }
        assertEquals(scanTrace, continued.traceId, "same trace as the scan")
        assertEquals(scanSpan, continued.parentSpanId)
        assertEquals("00-$scanTrace-${continued.spanId}-01", messages.getValue(first.eventId.toString()).messageAttributes().getValue("traceparent").stringValue())
        assertEquals(null, json.readValue(messages.getValue(first.eventId.toString()).body(), InventoryEvent::class.java)!!.traceparent, "not in the body")

        val second = traced.events[1]
        val fresh = publishes.single { it.attributes.get(AttributeKey.stringKey("event.id")) == second.eventId.toString() }
        assertTrue(fresh.traceId != scanTrace && !fresh.parentSpanContext.isValid, "a malformed traceparent starts a new trace")
    }

    @Test
    fun `health answers 200 without a token`() {
        val response = client.toBlocking().exchange(HttpRequest.GET<Any>("/health"), String::class.java)
        assertEquals(HttpStatus.OK, response.status)
        assertEquals("ok", response.body())
    }

    @Test
    fun `202 at the 500-event limit`() {
        val response = post("site-a", SITE_A, batchOf(500))

        assertEquals(HttpStatus.ACCEPTED, response.status)
        assertEquals(500, drain(expected = 500).size)
    }

    // --- 400 ---------------------------------------------------------------------------------

    @Test
    fun `400 for an empty batch`() {
        assertRejected(HttpStatus.BAD_REQUEST, "events: must contain 1-500 events, got 0") { post("site-a", SITE_A, batchOf(0)) }
    }

    @Test
    fun `400 for more than 500 events`() {
        assertRejected(HttpStatus.BAD_REQUEST, "events: must contain 1-500 events, got 501") { post("site-a", SITE_A, batchOf(501)) }
    }

    @Test
    fun `400 lists every invalid event, with its index`() {
        val events = batchOf(4).events.toMutableList()
        events[1] = events[1].copy(schemaVersion = 2)
        events[3] = events[3].copy(quantity = -1)

        val error = assertRejected(HttpStatus.BAD_REQUEST) { post("site-a", SITE_A, EventBatch(UUID.randomUUID(), events)) }

        assertEquals(
            listOf(
                "events[1].schemaVersion: unsupported version 2, supported [1]",
                "events[3].quantity: must be >= 0, got -1",
            ),
            error.errors,
        )
    }

    @Test
    fun `400 for a body that isn't an EventBatch`() {
        val error = assertRejected(HttpStatus.BAD_REQUEST) { postRaw("site-a", SITE_A, """{"batchId": "not-a-uuid", "events": [""") }
        assertTrue(error.errors.single().startsWith("body is not a valid EventBatch"), error.errors.toString())
    }

    // --- 401 / 403 ---------------------------------------------------------------------------

    @Test
    fun `403 when the token belongs to another site`() {
        assertRejected(HttpStatus.FORBIDDEN, "credentials are not valid for site site-a") { post("site-a", SITE_B, batchOf(1)) }
    }

    @Test
    fun `403 when any event belongs to another site`() {
        val events = batchOf(3).events.toMutableList()
        events[2] = events[2].copy(siteId = SiteId("site-b"))

        assertRejected(HttpStatus.FORBIDDEN, "events for another site: events[2].siteId=site-b") {
            post("site-a", SITE_A, EventBatch(UUID.randomUUID(), events))
        }
    }

    @Test
    fun `401 without a certificate, for an unknown site's, or with a bearer token instead`() {
        val body = json.writeValueAsString(batchOf(1))
        for (credential in listOf(null, "site-z")) {
            val error = assertThrows<HttpClientResponseException>("credential=$credential") { postRaw("site-a", credential, body) }
            assertEquals(HttpStatus.UNAUTHORIZED, error.status, "credential=$credential")
        }
        // A bearer token is no credential any more (ADR 0013 amendment 4).
        val request = HttpRequest.POST("/v1/sites/site-a/events:batch", body).contentType(MediaType.APPLICATION_JSON_TYPE)
            .bearerAuth("test-token-site-a")
        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows<HttpClientResponseException> { client.toBlocking().exchange(request, String::class.java) }.status)
        assertNothingPublished()
    }

    // --- 503 ---------------------------------------------------------------------------------

    @Test
    fun `503 while SQS is unreachable, then 202 for the same batch once it's back`() {
        val batch = batchOf(12)

        sqsProxy.disable()
        val error = assertThrows<HttpClientResponseException> { post("site-a", SITE_A, batch) }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.status)
        assertEquals("10", error.response.headers.get("Retry-After"), "the configured ingest.retry-after, in seconds")

        sqsProxy.enable()
        assertEquals(HttpStatus.ACCEPTED, post("site-a", SITE_A, batch).status)
        assertEquals(batch.events.map { it.eventId }.toSet(), drain(expected = 12).map { it.messageAttributes()["eventId"]!!.stringValue() }.map(UUID::fromString).toSet())
    }

    // --- heartbeat ---------------------------------------------------------------------------

    @Test
    fun `heartbeat 202 publishes one kind=heartbeat message stamped with the server's receive time`() {
        val heartbeat = Heartbeat(SiteId("site-a"), highestSiteSeq = 41, unsent = 2, sentAt = Instant.parse("2001-01-01T00:00:00Z"))
        val before = Instant.now()

        val response = postHeartbeat("site-a", SITE_A, json.writeValueAsString(heartbeat))

        assertEquals(HttpStatus.ACCEPTED, response.status)
        val message = drain(expected = 1).single()
        assertEquals(mapOf("kind" to "heartbeat", "siteId" to "site-a"), message.messageAttributes().mapValues { it.value.stringValue() })
        val received = json.readValue(message.body(), HeartbeatReceived::class.java)!!
        assertEquals(heartbeat, received.heartbeat)
        assertTrue(received.receivedAt >= before && received.receivedAt <= Instant.now(), "receivedAt ${received.receivedAt} is the server's clock, not the site's")
    }

    @Test
    fun `heartbeat is refused for a bad token, another site, or negative counts`() {
        val good = Heartbeat(SiteId("site-a"), 1, 0, Instant.now())
        val body = json.writeValueAsString(good)

        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows<HttpClientResponseException> { postHeartbeat("site-a", null, body) }.status)
        assertRejected(HttpStatus.FORBIDDEN, "credentials are not valid for site site-a") { postHeartbeat("site-a", SITE_B, body) }
        assertRejected(HttpStatus.FORBIDDEN, "heartbeat for another site: siteId=site-b") {
            postHeartbeat("site-a", SITE_A, json.writeValueAsString(good.copy(siteId = SiteId("site-b"))))
        }
        val rejected = assertRejected(HttpStatus.BAD_REQUEST) {
            postHeartbeat("site-a", SITE_A, json.writeValueAsString(good.copy(highestSiteSeq = -1, unsent = -2)))
        }
        assertEquals(listOf("highestSiteSeq: must be >= 0, got -1", "unsent: must be >= 0, got -2"), rejected.errors)
        assertRejected(HttpStatus.BAD_REQUEST) { postHeartbeat("site-a", SITE_A, "{\"not\":\"a heartbeat\"}") }
    }

    @Test
    fun `heartbeat 503 while SQS is unreachable`() {
        sqsProxy.disable()
        val error = assertThrows<HttpClientResponseException> {
            postHeartbeat("site-a", SITE_A, json.writeValueAsString(Heartbeat(SiteId("site-a"), 1, 0, Instant.now())))
        }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.status)
        assertEquals("10", error.response.headers.get("Retry-After"))
    }

    // --- helpers -----------------------------------------------------------------------------

    /** [credential]: the site whose certificate the request presents, or null for none. */
    private fun postHeartbeat(site: String, credential: String?, body: String): HttpResponse<String> {
        val request = HttpRequest.POST("/v1/sites/$site/heartbeat", body).contentType(MediaType.APPLICATION_JSON_TYPE)
        credential?.let { TestSites.albHeaders(it).forEach { (name, value) -> request.header(name, value) } }
        return client.toBlocking().exchange(request, String::class.java)
    }

    private fun batchOf(count: Int, site: String = "site-a") = EventBatch(
        batchId = UUID.randomUUID(),
        events = (1..count).map { seq ->
            InventoryEvent(
                eventId = UUID.randomUUID(),
                siteId = SiteId(site),
                siteSeq = seq.toLong(),
                sku = Sku("SKU-${seq % 7}"),
                type = EventType.entries[seq % EventType.entries.size],
                quantity = seq % 9,
                occurredAt = Instant.parse("2026-01-02T03:04:05Z").plusSeconds(seq.toLong()),
            )
        },
    )

    private fun post(site: String, credential: String, batch: EventBatch): HttpResponse<String> =
        postRaw(site, credential, json.writeValueAsString(batch))

    /** [credential]: the site whose certificate the request presents, or null for none. */
    private fun postRaw(site: String, credential: String?, body: String): HttpResponse<String> {
        val request = HttpRequest.POST("/v1/sites/$site/events:batch", body).contentType(MediaType.APPLICATION_JSON_TYPE)
        credential?.let { TestSites.albHeaders(it).forEach { (name, value) -> request.header(name, value) } }
        return client.toBlocking().exchange(request, String::class.java)
    }

    /** Asserts the call fails with [status] (and [message] among the errors, if given) and that nothing reached the queue. */
    private fun assertRejected(status: HttpStatus, message: String? = null, call: () -> Unit): BatchRejected {
        val error = assertThrows<HttpClientResponseException> { call() }
        assertEquals(status, error.status)
        val body = json.readValue(error.response.getBody(String::class.java).orElseThrow(), BatchRejected::class.java)!!
        message?.let { assertEquals(listOf(it), body.errors) }
        if (status != HttpStatus.SERVICE_UNAVAILABLE) assertNothingPublished()
        return body
    }

    private fun assertNothingPublished() {
        val messages = sqs.receiveMessage { it.queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(1) }.messages()
        assertEquals(emptyList<Message>(), messages)
    }

    /** Receives and deletes exactly [expected] messages, failing if more arrive. */
    private fun drain(expected: Int): List<Message> {
        val received = mutableListOf<Message>()
        val deadline = System.nanoTime() + 30_000_000_000
        while (received.size < expected && System.nanoTime() < deadline) {
            val batch = sqs.receiveMessage {
                it.queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(1).messageAttributeNames("All")
            }.messages()
            batch.forEach { m -> sqs.deleteMessage { it.queueUrl(queueUrl).receiptHandle(m.receiptHandle()) } }
            received += batch
        }
        assertEquals(expected, received.size, "messages on the queue")
        assertNothingPublished()
        return received
    }

    private companion object {
        const val PROXY_PORT = 8666
        const val SITE_A = "site-a"
        const val SITE_B = "site-b"
        val TRACEPARENT = Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")
    }
}
