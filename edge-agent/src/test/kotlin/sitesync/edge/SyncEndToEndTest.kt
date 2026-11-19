package sitesync.edge

import eu.rekawek.toxiproxy.Proxy
import eu.rekawek.toxiproxy.ToxiproxyClient
import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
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
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.toxiproxy.ToxiproxyContainer
import org.testcontainers.utility.MountableFile
import sitesync.common.EventType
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
 * shadow jars. Cutting the Toxiproxy link takes Site A offline.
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
    private lateinit var ingestApi: GenericContainer<*>
    private lateinit var eventProcessor: GenericContainer<*>
    private lateinit var ingestLink: Proxy

    // Field injection: with TestPropertyProvider, JUnit creates this instance before the context exists.
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var sequences: SiteSequenceRepository

    override fun getProperties(): Map<String, String> {
        postgres.start()
        localstack.start()
        toxiproxy.start()
        createQueues()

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
            .withEnv("SITE_A_TOKEN", "test-token-site-a")
            .withEnv("SITE_B_TOKEN", "test-token-site-b")
        eventProcessor.start()
        ingestApi.start()

        ingestLink = ToxiproxyClient(toxiproxy.host, toxiproxy.controlPort)
            .createProxy("ingest", "0.0.0.0:$PROXY_PORT", "ingest-api:8080")

        return mapOf(
            "edge.sync.enabled" to "true",
            "micronaut.http.services.ingest.url" to "http://${toxiproxy.host}:${toxiproxy.getMappedPort(PROXY_PORT)}",
            // Scaled down from 1s/60s/10s so the test takes seconds, not minutes.
            "edge.sync.backoff-base" to "100ms",
            "edge.sync.backoff-cap" to "2s",
            "edge.sync.startup-delay-max" to "500ms",
            "edge.sync.idle-interval" to "200ms",
            "edge.heartbeat.enabled" to "true",
            "edge.heartbeat.interval" to "300ms",
        )
    }

    @AfterAll
    fun stopContainers() {
        listOf(ingestApi, eventProcessor, toxiproxy, localstack, postgres).forEach { it.stop() }
        network.close()
    }

    @Test
    fun `events pile up while ingest is cut off, then drain, and cloud levels match local`() {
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
        assertEquals(50L, cloudCompleteThrough(), "cloud unchanged during the outage")

        // Reconnect: the backlog drains and the cloud catches up.
        ingestLink.enable()
        awaitTrue("backlog drained", timeoutSeconds = 60) { status().unsent == 0L }
        val after = status()
        assertEquals(0L, after.currentBackoffMillis)
        assertTrue(after.lastSuccessfulSync!! > lastSyncBeforeOutage, "lastSuccessfulSync moved forward")
        awaitCloudCaughtUp()
        assertEquals(300L, cloudCompleteThrough())
        assertCloudMatchesLocal()
        assertEquals(
            listOf("scanner-1" to 300),
            query("SELECT device_id, count(*) FROM inventory_event WHERE site_id = 'site-a' GROUP BY device_id") { it.getString(1) to it.getInt(2) },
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
    }
}
