package sitesync.edge

import eu.rekawek.toxiproxy.Proxy
import eu.rekawek.toxiproxy.ToxiproxyClient
import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.json.JsonMapper
import io.micronaut.serde.annotation.Serdeable
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.output.Slf4jLogConsumer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.toxiproxy.ToxiproxyContainer
import org.testcontainers.utility.MountableFile
import sitesync.common.EventType
import sitesync.common.InventoryEvent
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.QueueAttributeName
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

/**
 * The whole pipeline: this edge-agent (in the test JVM) -> Toxiproxy -> ingest-api -> SQS (LocalStack)
 * -> event-processor -> Postgres. ingest-api and event-processor run in containers from their
 * shadow jars. Cutting the Toxiproxy link takes Site A offline. The edge syncs over HTTPS with its
 * site certificate, from a step-ca on the same network, as in compose (ADR 0013).
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncEndToEndTest : TestPropertyProvider {

    private val network = Network.newNetwork()
    private val postgres = PostgreSQLContainer("postgres:16-alpine").withNetwork(network).withNetworkAliases("postgres")
    private val localstack = LocalStackContainer("localstack/localstack:4.14.0")
        .withServices("sqs").withNetwork(network).withNetworkAliases("localstack")
    private val toxiproxy = ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.13.0")
        .withNetwork(network).withExposedPorts(8474, PROXY_PORT)
    private val jaeger = GenericContainer("jaegertracing/jaeger:2.22.0")
        .withNetwork(network).withNetworkAliases("jaeger").withExposedPorts(JAEGER_UI, 4318)
        .waitingFor(Wait.forHttp("/").forPort(JAEGER_UI))
    private val stepCa = stepCaContainer("localhost,step-ca").withNetwork(network).withNetworkAliases("step-ca")
    private val identities: java.nio.file.Path = java.nio.file.Files.createTempDirectory("sync-e2e-identity")
    private lateinit var ingestApi: GenericContainer<*>
    private lateinit var eventProcessor: GenericContainer<*>
    private lateinit var ingestLink: Proxy

    // Field injection: with TestPropertyProvider, JUnit creates this instance before the context exists.
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var sequences: SiteSequenceRepository

    @Inject
    lateinit var json: JsonMapper

    override fun getProperties(): Map<String, String> {
        postgres.start()
        localstack.start()
        toxiproxy.start()
        jaeger.start()
        stepCa.start()
        createQueues()
        val server = stepCa.enrolInto(identities, "ingest-api", "server", provisioner = "servers", sans = "ingest-api toxiproxy localhost")
        val siteA = stepCa.enrolInto(identities, "site-a", "site-a")

        val aws = mapOf(
            "SQS_ENDPOINT" to "http://localstack:4566",
            "AWS_REGION" to localstack.region,
            "AWS_ACCESS_KEY_ID" to localstack.accessKey,
            "AWS_SECRET_ACCESS_KEY" to localstack.secretKey,
        )
        eventProcessor = service("event-processor", System.getProperty("sitesync.event-processor.jar"))
            .withEnv(aws)
            .withEnv("DATABASE_URL", "jdbc:postgresql://postgres:5432/${postgres.databaseName}")
            .withEnv("DATABASE_USER", postgres.username)
            .withEnv("DATABASE_PASSWORD", postgres.password)
        ingestApi = service("ingest-api", System.getProperty("sitesync.ingest-api.jar"))
            .withEnv(aws)
            .withCopyFileToContainer(MountableFile.forHostPath(server), "/identity")
            .withEnv("INGEST_TLS_ENABLED", "true")
            .withEnv("INGEST_TLS_DIR", "/identity")
            .withEnv("STEP_CA_URL", "https://step-ca:9000")
        eventProcessor.start()
        ingestApi.start()

        ingestLink = ToxiproxyClient(toxiproxy.host, toxiproxy.controlPort)
            .createProxy("ingest", "0.0.0.0:$PROXY_PORT", "ingest-api:8443")

        return mapOf(
            "edge.sync.enabled" to "true",
            "micronaut.http.services.ingest.url" to "https://${toxiproxy.host}:${toxiproxy.getMappedPort(PROXY_PORT)}",
            "edge.identity.enabled" to "true",
            "edge.identity.dir" to siteA.toString(),
            "edge.identity.ca-url" to "https://localhost:${stepCa.getMappedPort(9000)}",
            // Scaled down from 1s/60s/10s so the test takes seconds, not minutes.
            "edge.sync.backoff-base" to "100ms",
            "edge.sync.backoff-cap" to "2s",
            "edge.sync.startup-delay-max" to "500ms",
            "edge.sync.idle-interval" to "200ms",
            "edge.heartbeat.enabled" to "true",
            "edge.heartbeat.interval" to "300ms",
            // SPEC 6.7: this edge exports to the same Jaeger as the containers.
            "otel.traces.exporter" to "otlp",
            "otel.exporter.otlp.protocol" to "http/protobuf",
            "otel.exporter.otlp.endpoint" to "http://${jaeger.host}:${jaeger.getMappedPort(4318)}",
            "otel.bsp.schedule.delay" to "200",
        )
    }

    /** A test that fails mid-outage mustn't leave the next one cut off. */
    @AfterEach
    fun reconnect() {
        ingestLink.enable()
    }

    @AfterAll
    fun stopContainers() {
        listOf(ingestApi, eventProcessor, toxiproxy, jaeger, stepCa, localstack, postgres).forEach { it.stop() }
        network.close()
    }

    @Test
    fun `one scan is one connected trace across edge-agent, ingest-api, and event-processor`() {
        val event = client.toBlocking().retrieve(HttpRequest.POST("/scans", ScanRequest("SKU-TRACE", EventType.RECEIVED, 1)), InventoryEvent::class.java)
        val traceId = event.traceparent!!.split("-")[1]
        awaitTrue("scan synced") { status().unsent == 0L }
        awaitCloudCaughtUp()

        val expected = setOf(
            "edge-agent" to "POST /scans",
            "ingest-api" to "inventory-events publish",
            "event-processor" to "inventory-events process",
            "event-processor" to "postgres apply",
        )
        awaitTrue("trace $traceId in Jaeger with $expected", timeoutSeconds = 60) { jaegerSpans(traceId).toSet().containsAll(expected) }
    }

    @Test
    fun `events pile up while ingest is cut off, then drain, and cloud levels match local`() {
        val start = sequences.nextSeq() - 1 // other tests in this class may have scanned already
        val random = Random(2026)

        // Online: scans flow straight through to the cloud.
        repeat(50) { scan(random) }
        awaitTrue("online scans synced") { status().unsent == 0L }
        awaitCloudCaughtUp()
        assertCloudMatchesLocal()
        val lastSyncBeforeOutage = status().lastSuccessfulSync

        // Outage: the site keeps scanning; nothing reaches the cloud.
        ingestLink.disable()
        repeat(250) { scan(random) } // more than two batches of 100
        awaitTrue("sync backing off") { status().currentBackoffMillis > 0 }
        Thread.sleep(3_000) // several failed attempts
        val during = status()
        assertEquals(250L, during.unsent, "every scan since the cut is waiting in the outbox")
        assertEquals(lastSyncBeforeOutage, during.lastSuccessfulSync)
        assertEquals(start + 50, cloudCompleteThrough(), "cloud unchanged during the outage")

        // Reconnect: the backlog drains and the cloud catches up.
        ingestLink.enable()
        awaitTrue("backlog drained", timeoutSeconds = 60) { status().unsent == 0L }
        val after = status()
        assertEquals(0L, after.currentBackoffMillis)
        assertTrue(after.lastSuccessfulSync!! > lastSyncBeforeOutage, "lastSuccessfulSync moved forward")
        awaitCloudCaughtUp()
        assertEquals(start + 300, cloudCompleteThrough())
        assertCloudMatchesLocal()
        assertEquals(
            listOf("scanner-1" to 300),
            query("SELECT device_id, count(*) FROM inventory_event WHERE site_id = 'site-a' AND site_seq > $start GROUP BY device_id") { it.getString(1) to it.getInt(2) },
            "every event in the cloud records the scanner that sent it",
        )
    }

    @Test
    fun `an idle site keeps a fresh heartbeat, and a cut-off site goes stale on both counts`() {
        awaitTrue("first heartbeat") { lastHeartbeatAt() != null }

        // Idle: nothing is scanned, but heartbeats keep arriving.
        val lastEvent = lastEventAt()
        val firstBeat = lastHeartbeatAt()!!
        awaitTrue("heartbeat moves while idle") { lastHeartbeatAt()!! > firstBeat }
        assertEquals(lastEvent, lastEventAt(), "no scans, so last_event_at stays put")
        awaitTrue("cloud knows the edge's highest siteSeq") { edgeHighestSeq() == sequences.nextSeq() - 1 }

        // Offline: once the link is cut, neither moves.
        ingestLink.disable()
        val frozen = try {
            Thread.sleep(1_500) // let a heartbeat already on the queue land
            val frozen = lastHeartbeatAt()!!
            Thread.sleep(2_000) // several intervals
            assertEquals(frozen, lastHeartbeatAt(), "no heartbeat gets through while cut off")
            assertEquals(lastEvent, lastEventAt())
            frozen
        } finally {
            ingestLink.enable()
        }
        awaitTrue("heartbeat resumes after reconnect") { lastHeartbeatAt()!! > frozen }
    }

    // --- helpers --------------------------------------------------------------------------------

    private fun freshnessColumn(column: String): java.sql.Timestamp? =
        query("SELECT $column FROM v_site_freshness WHERE site_id = 'site-a'") { it.getTimestamp(1) }.singleOrNull()

    private fun lastHeartbeatAt(): Instant? = freshnessColumn("last_heartbeat_at")?.toInstant()

    private fun lastEventAt(): Instant? = freshnessColumn("last_event_at")?.toInstant()

    private fun edgeHighestSeq(): Long? =
        query("SELECT edge_highest_seq FROM v_site_freshness WHERE site_id = 'site-a'") { it.getLong(1) }.singleOrNull()

    private fun service(name: String, jar: String): GenericContainer<*> =
        GenericContainer("eclipse-temurin:25-jre")
            .withNetwork(network)
            .withNetworkAliases(name)
            .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app/app.jar")
            .withCommand("java", "-jar", "/app/app.jar")
            .withEnv("OTEL_TRACES_EXPORTER", "otlp")
            .withEnv("OTEL_EXPORTER_OTLP_PROTOCOL", "http/protobuf")
            .withEnv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://jaeger:4318")
            .withEnv("OTEL_BSP_SCHEDULE_DELAY", "200")
            .withLogConsumer(Slf4jLogConsumer(LoggerFactory.getLogger(name)).withPrefix(name))
            .waitingFor(Wait.forLogMessage(".*Startup completed.*", 1).withStartupTimeout(Duration.ofMinutes(2)))

    private fun createQueues() {
        SqsClient.builder()
            .endpointOverride(localstack.endpoint)
            .region(Region.of(localstack.region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(localstack.accessKey, localstack.secretKey)))
            .build().use { sqs ->
                val dlqUrl = sqs.createQueue { it.queueName("inventory-events-dlq") }.queueUrl()
                val dlqArn = sqs.getQueueAttributes { it.queueUrl(dlqUrl).attributeNames(QueueAttributeName.QUEUE_ARN) }
                    .attributes()[QueueAttributeName.QUEUE_ARN]
                sqs.createQueue {
                    it.queueName("inventory-events").attributes(
                        mapOf(QueueAttributeName.REDRIVE_POLICY to """{"deadLetterTargetArn":"$dlqArn","maxReceiveCount":"5"}"""),
                    )
                }
            }
    }

    private fun scan(random: Random) {
        val type = when (random.nextInt(10)) {
            in 0..4 -> EventType.RECEIVED
            in 5..8 -> EventType.SOLD
            else -> EventType.COUNTED
        }
        val request = ScanRequest("SKU-${random.nextInt(8)}", type, random.nextInt(0, 30))
        client.toBlocking().exchange(HttpRequest.POST("/scans", request), String::class.java)
    }

    /** (service, span name) for every span Jaeger holds for [traceId]; empty until it has any. */
    private fun jaegerSpans(traceId: String): List<Pair<String, String>> {
        val request = java.net.http.HttpRequest.newBuilder(
            java.net.URI.create("http://${jaeger.host}:${jaeger.getMappedPort(JAEGER_UI)}/api/traces/$traceId"),
        ).build()
        val response = java.net.http.HttpClient.newHttpClient().send(request, java.net.http.HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) return emptyList()
        val traces = json.readValue(response.body(), JaegerTraces::class.java)?.data.orEmpty()
        return traces.flatMap { trace -> trace.spans.map { trace.processes.getValue(it.processID).serviceName to it.operationName } }
    }

    private fun status(): SyncStatus = client.toBlocking().retrieve("/sync/status", SyncStatus::class.java)

    private fun localLevels(): Map<String, Int> =
        client.toBlocking().retrieve(HttpRequest.GET<Any>("/inventory"), Argument.listOf(OnHand::class.java))
            .associate { it.sku to it.onHand }

    private fun cloudLevels(): Map<String, Int> =
        query("SELECT sku, on_hand FROM inventory_level WHERE site_id = 'site-a'") { it.getString(1) to it.getInt(2) }.toMap()

    private fun cloudCompleteThrough(): Long =
        query("SELECT complete_through_seq FROM site_sync_state WHERE site_id = 'site-a'") { it.getLong(1) }.singleOrNull() ?: 0

    /** The cloud has every event up to the last siteSeq this edge handed out. */
    private fun awaitCloudCaughtUp() {
        val lastSeq = sequences.nextSeq() - 1
        awaitTrue("cloud complete through $lastSeq", timeoutSeconds = 60) { cloudCompleteThrough() == lastSeq }
    }

    private fun assertCloudMatchesLocal() {
        val local = localLevels()
        assertTrue(local.isNotEmpty())
        assertEquals(local, cloudLevels(), "cloud inventory_level vs local on-hand, per SKU")
    }

    private fun <T> query(sql: String, row: (java.sql.ResultSet) -> T): List<T> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(row(rs)) } } }
        }

    private fun awaitTrue(what: String, timeoutSeconds: Long = 30, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(200)
        }
        throw AssertionError("timed out after ${timeoutSeconds}s waiting for: $what")
    }

    private companion object {
        const val PROXY_PORT = 8666
        const val JAEGER_UI = 16686
    }
}

/** The parts of Jaeger's `GET /api/traces/{id}` response the test reads. */
@Serdeable
data class JaegerTraces(val data: List<JaegerTrace>? = null)

@Serdeable
data class JaegerTrace(val spans: List<JaegerSpan>, val processes: Map<String, JaegerProcess>)

@Serdeable
data class JaegerSpan(val operationName: String, val processID: String)

@Serdeable
data class JaegerProcess(val serviceName: String)
