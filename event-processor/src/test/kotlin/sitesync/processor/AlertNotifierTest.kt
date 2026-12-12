package sitesync.processor

import com.sun.net.httpserver.HttpServer
import io.micronaut.json.JsonMapper
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import sitesync.common.Heartbeat
import sitesync.common.HeartbeatReceived
import sitesync.common.SiteId
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sqs.SqsClient
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * SPEC 6.5 notifications against real Postgres and SQS, with a fake Teams webhook (the JDK's HTTP
 * server) that records what it receives and answers with statuses a test queues up. The monitor's
 * and notifier's own loops are off; tests call [AlertMonitor.check] and [AlertNotifier.sendDue].
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AlertNotifierTest : TestPropertyProvider {

    private val postgres = PostgreSQLContainer("postgres:16-alpine")
    private val localstack = LocalStackContainer("localstack/localstack:4.14.0").withServices("sqs")
    private lateinit var sqs: SqsClient

    /** Bodies the fake webhook received, in order. */
    private val received = CopyOnWriteArrayList<String>()

    /** Statuses to answer with, first in first out; 202 once it's empty. */
    private val statuses = ConcurrentLinkedDeque<Int>()
    private val webhook: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/hook") { exchange ->
            received += exchange.requestBody.readAllBytes().decodeToString()
            Thread.sleep(30) // slow enough that two senders really overlap
            exchange.sendResponseHeaders(statuses.pollFirst() ?: 202, -1)
            exchange.close()
        }
        executor = Executors.newFixedThreadPool(4)
    }

    @Inject
    lateinit var monitor: AlertMonitor

    @Inject
    lateinit var notifier: AlertNotifier

    @Inject
    lateinit var store: EventStore

    @Inject
    lateinit var json: JsonMapper

    override fun getProperties(): Map<String, String> {
        postgres.start()
        localstack.start()
        webhook.start()
        sqs = SqsClient.builder()
            .endpointOverride(localstack.endpoint)
            .region(Region.of(localstack.region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(localstack.accessKey, localstack.secretKey)))
            .build()
        sqs.createQueue { it.queueName("inventory-events-dlq") }
        sqs.createQueue { it.queueName("inventory-events") }

        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
            "aws.services.sqs.endpoint-override" to localstack.endpoint.toString(),
            "aws.region" to localstack.region,
            "aws.access-key-id" to localstack.accessKey,
            "aws.secret-key" to localstack.secretKey,
            "alerts.enabled" to "false",
            // Long, so only the sites a test sends back in time go offline.
            "alerts.offline-after" to "1h",
            "alerts.webhook.url" to "http://127.0.0.1:${webhook.address.port}/hook",
            "alerts.webhook.min-gap" to "10ms",
            "alerts.webhook.retry-base" to "200ms",
            "alerts.webhook.retry-cap" to "400ms",
            "alerts.webhook.give-up-after" to "1h",
        )
    }

    @AfterAll
    fun stopAll() {
        webhook.stop(0)
        sqs.close()
        localstack.stop()
        postgres.stop()
    }

    /** Each test starts with nothing due and nothing received. */
    @BeforeEach
    fun reset() {
        query("UPDATE alert_notification SET given_up_at = now() WHERE sent_at IS NULL AND given_up_at IS NULL")
        received.clear()
        statuses.clear()
    }

    @Test
    fun `a fired and a resolved alert each send one card, in order, and only once`() {
        val site = "notify-site"
        offline(site)
        monitor.check()
        online(site)
        monitor.check()

        assertEquals(SendResult(sent = 2, failed = 0, gaveUp = 0), notifier.sendDue())
        assertEquals(listOf("FIRING SITE_OFFLINE $site", "RESOLVED SITE_OFFLINE $site"), titles())
        assertEquals(SendResult(0, 0, 0), notifier.sendDue(), "nothing is sent twice")

        val message = parse(received.first())
        assertEquals("message", message["type"])
        val attachment = (message["attachments"] as List<*>).single() as Map<*, *>
        assertEquals("application/vnd.microsoft.card.adaptive", attachment["contentType"])
        val card = attachment["content"] as Map<*, *>
        assertEquals("AdaptiveCard" to "1.2", card["type"] to card["version"])
        val facts = ((card["body"] as List<*>).last() as Map<*, *>)["facts"] as List<*>
        assertEquals(listOf("Alert", "Site", "Fired"), facts.map { (it as Map<*, *>)["title"] })
    }

    @Test
    fun `a failed post is retried after a backoff and then marked sent`() {
        val site = "retry-site"
        statuses += 500
        offline(site)
        monitor.check()

        assertEquals(SendResult(sent = 0, failed = 1, gaveUp = 0), notifier.sendDue())
        assertEquals("HTTP 500" to 1, notification(site, "FIRED") { it.getString("last_error") to it.getInt("attempts") })

        Thread.sleep(500) // past the 400ms cap
        assertEquals(SendResult(sent = 1, failed = 0, gaveUp = 0), notifier.sendDue())
        assertEquals(listOf("FIRING SITE_OFFLINE $site", "FIRING SITE_OFFLINE $site"), titles(), "one failed post, one that worked")
        assertNotNull(notification(site, "FIRED") { it.getTimestamp("sent_at") })
    }

    @Test
    fun `a resolve waits for its fire to go first, even when the fire is failing`() {
        val site = "order-site"
        statuses += 503
        offline(site)
        monitor.check()
        assertEquals(1, notifier.sendDue().failed)
        online(site)
        monitor.check()
        // The backoff is random and can be near zero; hold the fire back explicitly.
        query(
            "UPDATE alert_notification SET next_attempt_at = now() + interval '1 hour' WHERE event = 'FIRED' AND alert_id IN (SELECT id FROM alert WHERE site_id = ?)",
            site,
        )

        assertEquals(SendResult(0, 0, 0), notifier.sendDue(), "the fire is backing off, and the resolve waits behind it")

        query("UPDATE alert_notification SET next_attempt_at = now() WHERE alert_id IN (SELECT id FROM alert WHERE site_id = ?)", site)
        assertEquals(2, notifier.sendDue().sent)
        assertEquals(listOf("FIRING SITE_OFFLINE $site", "RESOLVED SITE_OFFLINE $site"), titles().drop(1))
    }

    @Test
    fun `two notifiers sending at once post each card exactly once`() {
        val sites = (1..8).map { "busy-site-$it" }
        sites.forEach(::offline)
        monitor.check()

        val pool = Executors.newFixedThreadPool(2)
        val results = List(2) { pool.submit<SendResult> { notifier.sendDue() } }.map { it.get() }
        pool.shutdown()

        assertEquals(8, results.sumOf { it.sent })
        assertEquals(sites.map { "FIRING SITE_OFFLINE $it" }.sorted(), titles().sorted())
    }

    @Test
    fun `a notification still unsent after give-up-after is given up, not sent`() {
        val site = "stale-site"
        offline(site)
        monitor.check()
        query(
            "UPDATE alert_notification SET created_at = now() - interval '2 hours' WHERE alert_id IN (SELECT id FROM alert WHERE site_id = ?)",
            site,
        )

        assertEquals(SendResult(sent = 0, failed = 0, gaveUp = 1), notifier.sendDue())
        assertEquals(emptyList<String>(), titles())
        assertNotNull(notification(site, "FIRED") { it.getTimestamp("given_up_at") })
    }

    // --- helpers --------------------------------------------------------------------------------

    private fun titles(): List<String> = received.map { body ->
        val card = ((parse(body)["attachments"] as List<*>).single() as Map<*, *>)["content"] as Map<*, *>
        ((card["body"] as List<*>).first() as Map<*, *>)["text"] as String
    }

    private fun parse(body: String): Map<*, *> = checkNotNull(json.readValue(body, Map::class.java))

    private fun offline(site: String) = heartbeat(site, Instant.now().minusSeconds(7_200))

    private fun online(site: String) = heartbeat(site, Instant.now())

    private fun heartbeat(site: String, receivedAt: Instant) {
        store.apply(HeartbeatReceived(Heartbeat(SiteId(site), 0, 0, Instant.now()), receivedAt))
        // GREATEST keeps the newest; to move a site back in time, set it directly.
        query("UPDATE site_sync_state SET last_heartbeat_at = ? WHERE site_id = ?", java.sql.Timestamp.from(receivedAt), site)
    }

    private fun <T> notification(site: String, event: String, read: (java.sql.ResultSet) -> T): T =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.prepareStatement(
                "SELECT n.* FROM alert_notification n JOIN alert a ON a.id = n.alert_id WHERE a.site_id = ? AND n.event = ?",
            ).use { st ->
                st.setString(1, site)
                st.setString(2, event)
                st.executeQuery().use { rs -> check(rs.next()) { "no $event notification for $site" }; read(rs) }
            }
        }

    private fun query(sql: String, vararg params: Any) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.prepareStatement(sql).use { st -> params.forEachIndexed { i, p -> st.setObject(i + 1, p) }; st.executeUpdate() }
        }
    }
}
