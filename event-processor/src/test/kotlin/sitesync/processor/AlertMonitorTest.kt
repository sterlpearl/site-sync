package sitesync.processor

import io.micronaut.json.JsonMapper
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.postgresql.PostgreSQLContainer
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
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/**
 * SPEC 6.5 against real Postgres and SQS. The monitor's own loop is off; each test calls
 * [AlertMonitor.check] itself, so firing and resolving happen at known moments. The queue pollers
 * run as usual, so events sent here are stored the normal way.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AlertMonitorTest : TestPropertyProvider {

    private val postgres = PostgreSQLContainer("postgres:16-alpine")
    private val localstack = LocalStackContainer("localstack/localstack:4.14.0").withServices("sqs")

    private lateinit var sqs: SqsClient
    private lateinit var queueUrl: String
    private lateinit var dlqUrl: String

    @Inject
    lateinit var monitor: AlertMonitor

    @Inject
    lateinit var store: EventStore

    @Inject
    lateinit var json: JsonMapper

    override fun getProperties(): Map<String, String> {
        postgres.start()
        localstack.start()
        sqs = SqsClient.builder()
            .endpointOverride(localstack.endpoint)
            .region(Region.of(localstack.region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(localstack.accessKey, localstack.secretKey)))
            .build()
        dlqUrl = sqs.createQueue { it.queueName("inventory-events-dlq") }.queueUrl()
        queueUrl = sqs.createQueue { it.queueName("inventory-events") }.queueUrl()

        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
            "aws.services.sqs.endpoint-override" to localstack.endpoint.toString(),
            "aws.region" to localstack.region,
            "aws.access-key-id" to localstack.accessKey,
            "aws.secret-key" to localstack.secretKey,
            "alerts.enabled" to "false",
            "alerts.offline-after" to "3s",
            "alerts.gap-for" to "1s",
        )
    }

    @AfterAll
    fun stopContainers() {
        sqs.close()
        localstack.stop()
        postgres.stop()
    }

    @Test
    fun `a gap is pending first, fires once it has held for gap-for, fires only once, and resolves when filled`() {
        val site = "gap-alert-site"
        heartbeat(site, Instant.now()) // keep SITE_OFFLINE out of this test
        store.apply(event(site, 1))
        store.apply(event(site, 3))

        assertEquals(emptyList<AlertChange>(), changesFor(site), "pending, not fired yet")
        assertEquals(listOf("SITE_GAP" to null), openAlerts(site), "a pending row exists")

        Thread.sleep(1_200)
        heartbeat(site, Instant.now())
        val fired = changesFor(site).single()
        assertEquals(AlertKind.SITE_GAP to true, fired.kind to fired.fired)
        assertEquals("complete through siteSeq 1, but received up to 3", fired.detail)
        assertEquals(listOf(AlertKind.SITE_GAP.name), activeAlerts(site))
        assertEquals(emptyList<AlertChange>(), changesFor(site), "still firing, but not again")

        store.apply(event(site, 2))
        val resolved = changesFor(site).single()
        assertEquals(AlertKind.SITE_GAP to false, resolved.kind to resolved.fired)
        assertEquals(emptyList<String>(), activeAlerts(site))
        assertEquals(1, alertHistory(site, AlertKind.SITE_GAP), "one fired-and-resolved row kept as history")
    }

    @Test
    fun `a gap that fills before gap-for never fires and leaves no row`() {
        val site = "brief-gap-site"
        heartbeat(site, Instant.now())
        store.apply(event(site, 2))
        assertEquals(emptyList<AlertChange>(), changesFor(site))

        store.apply(event(site, 1))
        assertEquals(emptyList<AlertChange>(), changesFor(site))
        assertEquals(0, alertHistory(site, AlertKind.SITE_GAP))
    }

    @Test
    fun `an old heartbeat fires SITE_OFFLINE straight away, and a fresh one resolves it`() {
        val site = "offline-site"
        heartbeat(site, Instant.now().minusSeconds(60))

        val fired = changesFor(site).single()
        assertEquals(AlertKind.SITE_OFFLINE to true, fired.kind to fired.fired)
        assertTrue(fired.detail.startsWith("last heartbeat at "), fired.detail)

        heartbeat(site, Instant.now())
        val resolved = changesFor(site).single()
        assertEquals(AlertKind.SITE_OFFLINE to false, resolved.kind to resolved.fired)
        assertEquals(0, select("SELECT count(*) FROM alert_notification") { it.getInt(1) }.single(), "no webhook URL, no notifications")
    }

    @Test
    fun `an idle site with a fresh heartbeat but old events is not offline`() {
        val site = "idle-site"
        store.apply(event(site, 1))
        Thread.sleep(3_200) // last_event_at is now older than offline-after
        heartbeat(site, Instant.now())
        assertEquals(emptyList<AlertChange>(), changesFor(site))
    }

    @Test
    fun `a message in the DLQ fires DLQ_NOT_EMPTY, and an empty DLQ resolves it`() {
        sqs.sendMessage { it.queueUrl(dlqUrl).messageBody("dead-lettered") }

        val fired = monitor.check().single { it.kind == AlertKind.DLQ_NOT_EMPTY }
        assertTrue(fired.fired)
        assertEquals("inventory-events-dlq holds 1 messages", fired.detail)

        sqs.receiveMessage { it.queueUrl(dlqUrl).waitTimeSeconds(5) }.messages()
            .forEach { m -> sqs.deleteMessage { it.queueUrl(dlqUrl).receiptHandle(m.receiptHandle()) } }
        val resolved = monitor.check().single { it.kind == AlertKind.DLQ_NOT_EMPTY }
        assertEquals(false, resolved.fired)
    }

    // --- helpers --------------------------------------------------------------------------------

    private fun changesFor(site: String) = monitor.check().filter { it.siteId == site }

    private fun event(site: String, seq: Long) = InventoryEvent(
        eventId = UUID.randomUUID(),
        siteId = SiteId(site),
        siteSeq = seq,
        sku = Sku("SKU-A"),
        type = EventType.RECEIVED,
        quantity = 1,
        occurredAt = Instant.now(),
    )

    private fun heartbeat(site: String, receivedAt: Instant) {
        store.apply(HeartbeatReceived(Heartbeat(SiteId(site), 0, 0, Instant.now()), receivedAt))
        // GREATEST keeps the newest; to move a site back in time, set it directly.
        query("UPDATE site_sync_state SET last_heartbeat_at = ? WHERE site_id = ?", java.sql.Timestamp.from(receivedAt), site)
    }

    private fun openAlerts(site: String): List<Pair<String, java.sql.Timestamp?>> =
        select("SELECT kind, fired_at FROM alert WHERE site_id = ? AND resolved_at IS NULL", site) { it.getString(1) to it.getTimestamp(2) }

    private fun activeAlerts(site: String): List<String> =
        select("SELECT kind FROM v_active_alerts WHERE site_id = ?", site) { it.getString(1) }

    private fun alertHistory(site: String, kind: AlertKind): Int =
        select("SELECT count(*) FROM alert WHERE site_id = ? AND kind = ?", site, kind.name) { it.getInt(1) }.single()

    private fun query(sql: String, vararg params: Any) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.prepareStatement(sql).use { st -> params.forEachIndexed { i, p -> st.setObject(i + 1, p) }; st.executeUpdate() }
        }
    }

    private fun <T> select(sql: String, vararg params: String, row: (java.sql.ResultSet) -> T): List<T> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.prepareStatement(sql).use { st ->
                params.forEachIndexed { i, p -> st.setString(i + 1, p) }
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(row(rs)) } }
            }
        }
}
