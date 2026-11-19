package sitesync.processor

import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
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
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/** SPEC 6.6 against real Postgres: the JSON endpoint over the views, and the static page. */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DashboardTest : TestPropertyProvider {

    private val postgres = PostgreSQLContainer("postgres:16-alpine")
    private val localstack = LocalStackContainer("localstack/localstack:4.14.0").withServices("sqs")

    @Inject
    lateinit var store: EventStore

    @Inject
    lateinit var json: JsonMapper

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    override fun getProperties(): Map<String, String> {
        postgres.start()
        localstack.start()
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
            "aws.services.sqs.endpoint-override" to localstack.endpoint.toString(),
            "aws.region" to localstack.region,
            "aws.access-key-id" to localstack.accessKey,
            "aws.secret-key" to localstack.secretKey,
            "processor.queue-name" to "not-created", // no pollers needed; failing polls only log
            "alerts.enabled" to "false",
            "alerts.offline-after" to "5m",
            "dashboard.max-skus" to "2",
        )
    }

    @AfterAll
    fun stopContainers() {
        localstack.stop()
        postgres.stop()
    }

    @Test
    fun `the endpoint reports each site's status, the firing alerts, and on-hand by SKU`() {
        // ok-site: events and heartbeat now, nothing missing.
        store.apply(event("ok-site", 1, "SKU-1", 5))
        heartbeat("ok-site", Instant.now(), highestSeq = 1)
        // gap-site: 1 and 3 arrived, 2 didn't.
        store.apply(event("gap-site", 1, "SKU-2", 2))
        store.apply(event("gap-site", 3, "SKU-2", 2))
        heartbeat("gap-site", Instant.now(), highestSeq = 3)
        // backlog-site: the edge has handed out 10, the cloud has 1.
        store.apply(event("backlog-site", 1, "SKU-3", 1))
        heartbeat("backlog-site", Instant.now(), highestSeq = 10)
        // offline-site: last heard from an hour ago.
        store.apply(event("offline-site", 1, "SKU-1", 1))
        heartbeat("offline-site", Instant.now().minusSeconds(3600), highestSeq = 1)
        update("UPDATE site_sync_state SET last_event_at = now() - interval '1 hour' WHERE site_id = 'offline-site'")
        // idle-site: heartbeats, but no events for an hour.
        store.apply(event("idle-site", 1, "SKU-1", 1))
        heartbeat("idle-site", Instant.now(), highestSeq = 1)
        update("UPDATE site_sync_state SET last_event_at = now() - interval '1 hour' WHERE site_id = 'idle-site'")
        // One firing alert, one still pending (not shown).
        update("INSERT INTO alert (kind, site_id, detail, condition_since, fired_at) VALUES ('SITE_OFFLINE', 'offline-site', 'last heartbeat at then', now(), now())")
        update("INSERT INTO alert (kind, site_id, detail, condition_since) VALUES ('SITE_GAP', 'gap-site', 'pending', now())")

        val body = client.toBlocking().retrieve(HttpRequest.GET<Any>("/api/dashboard"), String::class.java)
        val d = json.readValue(body, Dashboard::class.java)!!

        val statuses = d.sites.associate { it.siteId to it.status }
        assertEquals(
            mapOf(
                "backlog-site" to SiteStatus.BACKLOG,
                "gap-site" to SiteStatus.GAP,
                "idle-site" to SiteStatus.IDLE,
                "offline-site" to SiteStatus.OFFLINE,
                "ok-site" to SiteStatus.OK,
            ),
            statuses,
        )
        assertEquals(listOf("backlog-site", "gap-site", "idle-site", "offline-site", "ok-site"), d.sites.map { it.siteId }, "ordered by site")

        val gapSite = d.sites.single { it.siteId == "gap-site" }
        assertEquals(Triple(1L, 3L, 2L), Triple(gapSite.completeThroughSeq, gapSite.highestSeqReceived, gapSite.gap))
        assertEquals(9, d.sites.single { it.siteId == "backlog-site" }.notYetReceived)
        assertTrue(Regex("\"lastSeenAt\":\"\\d{4}-\\d{2}-\\d{2}T").containsMatchIn(body), "instants are ISO strings: $body")

        assertEquals(listOf(AlertKind.SITE_OFFLINE.name to "offline-site"), d.alerts.map { it.kind to it.siteId }, "pending alerts aren't shown")

        // Three SKUs, but max-skus is 2.
        assertEquals(listOf(SkuOnHand("SKU-1", 7), SkuOnHand("SKU-2", 4)), d.onHand)
        assertTrue(d.onHandTruncated)
    }

    @Test
    fun `empty lists and null instants are still in the JSON, because the page reads every field`() {
        val site = SiteView("s", SiteStatus.OFFLINE, 0, 0, 0, 0, null, null, null, null)
        val body = json.writeValueAsString(Dashboard(Instant.EPOCH, listOf(site), emptyList(), emptyList(), false))
        for (field in listOf("\"alerts\":[]", "\"onHand\":[]", "\"lastEventAt\":null", "\"lastSeenAt\":null", "\"edgeHighestSeq\":null")) {
            assertTrue(body.contains(field), "$field missing from $body")
        }
    }

    @Test
    fun `the page is served at dashboard, with or without the slash`() {
        val blocking = client.toBlocking()
        val page = blocking.exchange(HttpRequest.GET<Any>("/dashboard/"), String::class.java)
        assertEquals(HttpStatus.OK, page.status)
        assertTrue(page.contentType.get().toString().startsWith("text/html"), page.contentType.toString())
        assertTrue(page.body()!!.contains("fetch(\"/api/dashboard\""))

        val bare = blocking.retrieve(HttpRequest.GET<Any>("/dashboard"), String::class.java)
        assertEquals(page.body(), bare, "same page without the slash")
    }

    private fun event(site: String, seq: Long, sku: String, quantity: Int) = InventoryEvent(
        eventId = UUID.randomUUID(),
        siteId = SiteId(site),
        siteSeq = seq,
        sku = Sku(sku),
        type = EventType.RECEIVED,
        quantity = quantity,
        occurredAt = Instant.now(),
    )

    private fun heartbeat(site: String, receivedAt: Instant, highestSeq: Long) {
        store.apply(HeartbeatReceived(Heartbeat(SiteId(site), highestSeq, 0, Instant.now()), receivedAt))
    }

    private fun update(sql: String) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { it.executeUpdate(sql) }
        }
    }
}
