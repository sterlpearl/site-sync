package sitesync.processor

import io.micronaut.json.JsonMapper
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import io.micronaut.transaction.TransactionOperations
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import sitesync.common.EventType
import sitesync.common.EventType.COUNTED
import sitesync.common.EventType.RECEIVED
import sitesync.common.EventType.SOLD
import sitesync.common.Heartbeat
import sitesync.common.HeartbeatReceived
import sitesync.common.InventoryEvent
import sitesync.common.MessageKind
import sitesync.common.SiteId
import sitesync.common.Sku
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue
import software.amazon.awssdk.services.sqs.model.QueueAttributeName
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * The processor running for real: pollers consume LocalStack SQS and write to Postgres.
 * Tests publish messages the way ingest-api does and read Postgres directly.
 * Each test uses its own site IDs, so the tests don't see each other's data.
 */
// transactional = false: by default each test method runs in a transaction, and the lock test needs
// its writes committed for other threads to see.
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventProcessorTest : TestPropertyProvider {

    private val postgres = PostgreSQLContainer("postgres:16-alpine")
    private val localstack = LocalStackContainer("localstack/localstack:4.14.0").withServices("sqs")

    private lateinit var sqs: SqsClient
    private lateinit var queueUrl: String
    private lateinit var dlqUrl: String

    @Inject
    lateinit var json: JsonMapper

    @Inject
    lateinit var store: EventStore

    @Inject
    lateinit var spans: InMemorySpanExporter

    @Inject
    lateinit var tx: TransactionOperations<Connection>

    /** Runs before the application context starts: containers and queues exist before the pollers do. */
    override fun getProperties(): Map<String, String> {
        postgres.start()
        localstack.start()
        sqs = SqsClient.builder()
            .endpointOverride(localstack.endpoint)
            .region(Region.of(localstack.region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(localstack.accessKey, localstack.secretKey)))
            .build()
        dlqUrl = sqs.createQueue { it.queueName("inventory-events-dlq") }.queueUrl()
        val dlqArn = sqs.getQueueAttributes { it.queueUrl(dlqUrl).attributeNames(QueueAttributeName.QUEUE_ARN) }
            .attributes()[QueueAttributeName.QUEUE_ARN]
        queueUrl = sqs.createQueue {
            it.queueName("inventory-events").attributes(
                mapOf(
                    QueueAttributeName.REDRIVE_POLICY to """{"deadLetterTargetArn":"$dlqArn","maxReceiveCount":"5"}""",
                    // Short, so a poison message reaches its 5th receive in seconds rather than minutes.
                    QueueAttributeName.VISIBILITY_TIMEOUT to "2",
                ),
            )
        }.queueUrl()

        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
            "aws.services.sqs.endpoint-override" to localstack.endpoint.toString(),
            "aws.region" to localstack.region,
            "aws.access-key-id" to localstack.accessKey,
            "aws.secret-key" to localstack.secretKey,
            // AlertMonitorTest covers alerts; here they'd only add noise.
            "alerts.enabled" to "false",
        )
    }

    @AfterAll
    fun stopContainers() {
        sqs.close()
        localstack.stop()
        postgres.stop()
    }

    // --- Done-when (a) and (b) ------------------------------------------------------------------

    @Test
    fun `(a) the same batch twice gives the same levels`() {
        val events = randomStream("dup-site", count = 200)

        send(events)
        awaitComplete("dup-site", 200)
        val first = levels("dup-site")
        assertEquals(expectedLevels(events), first.mapValues { it.value.onHand to it.value.asOfSeq })

        send(events)
        awaitQueueDrained()
        assertEquals(first, levels("dup-site"), "levels, including updated_at, after the duplicate batch")
        assertEquals(200, eventCount("dup-site"))
    }

    @Test
    fun `(b) a shuffled batch gives the same levels as an ordered one`() {
        val ordered = randomStream("ordered-site", count = 300)
        val shuffled = ordered.map { it.copy(eventId = UUID.randomUUID(), siteId = SiteId("shuffled-site")) }.shuffled(Random(7))

        send(ordered)
        send(shuffled)
        awaitComplete("ordered-site", 300)
        awaitComplete("shuffled-site", 300)

        val expected = expectedLevels(ordered)
        assertEquals(expected, levels("ordered-site").mapValues { it.value.onHand to it.value.asOfSeq })
        assertEquals(expected, levels("shuffled-site").mapValues { it.value.onHand to it.value.asOfSeq })
    }

    @Test
    fun `shuffled with duplicates interleaved, through concurrent pollers, still gives the replayed levels`() {
        val events = randomStream("messy-site", count = 300)
        val deliveries = (events + events.shuffled(Random(1)).take(150)).shuffled(Random(2))

        send(deliveries)
        awaitComplete("messy-site", 300)
        awaitQueueDrained()

        assertEquals(expectedLevels(events), levels("messy-site").mapValues { it.value.onHand to it.value.asOfSeq })
        assertEquals(300, eventCount("messy-site"))
    }

    @Test
    fun `committed messages are deleted in batches, so none comes back or reaches the DLQ`() {
        val dlqBefore = dlqDepth()
        send(randomStream("delete-site", count = 95))
        awaitComplete("delete-site", 95)
        awaitQueueDrained()
        // Past the 2s visibility timeout: a message whose delete had failed would be visible again.
        Thread.sleep(3_000)
        awaitQueueDrained()
        assertEquals(dlqBefore, dlqDepth(), "no committed message was dead-lettered")
        assertEquals(95, eventCount("delete-site"))
    }

    @Test
    fun `a transaction that overlaps another on the same site and SKU waits for it, so no event is lost`() {
        val site = "lock-site"
        store.apply(event(site, 1, "SKU-L", RECEIVED, 1)) // the level and sync-state rows now exist
        val first = event(site, 2, "SKU-L", RECEIVED, 5)
        val second = event(site, 3, "SKU-L", RECEIVED, 7)

        val firstApplied = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { pool ->
            // Transaction 1 applies its event and then stays open, holding its locks.
            val t1 = pool.submit {
                tx.executeWrite {
                    store.apply(first)
                    firstApplied.countDown()
                    releaseFirst.await()
                }
            }
            try {
                assertTrue(firstApplied.await(30, TimeUnit.SECONDS), "transaction 1 applied its event")
                // Transaction 2 starts while 1 is still open; it must wait rather than recompute without 1's event.
                val t2 = pool.submit { store.apply(second) }
                awaitTrue("transaction 2 waiting on a lock", timeoutSeconds = 30) {
                    query("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()") { it.getInt(1) }.single() > 0
                }
                releaseFirst.countDown()
                t1.get(30, TimeUnit.SECONDS)
                t2.get(30, TimeUnit.SECONDS)
            } finally {
                releaseFirst.countDown() // never leave transaction 1 open, even if an assertion failed
            }
        }

        assertEquals(Level(13, 3), levels(site).getValue("SKU-L").copy(updatedAt = null))
        assertEquals(3L, freshness(site).complete)
    }

    // --- Done-when (c) --------------------------------------------------------------------------

    @Test
    fun `(c) COUNTED resets on-hand, and only the latest count by siteSeq wins, whatever the arrival order`() {
        val site = "count-site"
        val events = listOf(
            event(site, 1, "SKU-C", RECEIVED, 10),
            event(site, 2, "SKU-C", COUNTED, 20), // count resets to 20
            event(site, 3, "SKU-C", SOLD, 5),
            event(site, 4, "SKU-C", COUNTED, 7), // the latest count: reset to 7
            event(site, 5, "SKU-C", RECEIVED, 1),
        )

        send(events.reversed()) // the latest count arrives before the earlier one
        awaitComplete(site, 5)

        val level = levels(site).getValue("SKU-C")
        assertEquals(8, level.onHand) // 7 + 1; nothing before seq 4 counts
        assertEquals(5, level.asOfSeq)
    }

    @Test
    fun `COUNTED as the last event sets on-hand exactly`() {
        val site = "count-last-site"
        send(listOf(event(site, 1, "SKU-D", RECEIVED, 10), event(site, 2, "SKU-D", SOLD, 4), event(site, 3, "SKU-D", COUNTED, 0)))
        awaitComplete(site, 3)

        assertEquals(Level(0, 3), levels(site).getValue("SKU-D").copy(updatedAt = null))
    }

    // --- Done-when (d) --------------------------------------------------------------------------

    @Test
    fun `(d) poison messages end up in the DLQ and don't block the queue`() {
        val unknownVersion = json.writeValueAsString(event("poison-site", 1, "SKU-P", RECEIVED, 1).copy(schemaVersion = 99))
        sendRaw("this is not json")
        sendRaw(unknownVersion)
        sendRaw("a message of an unknown kind", kind = "bogus")
        val good = event("poison-site", 2, "SKU-P", RECEIVED, 3)
        send(listOf(good))

        // The good message right behind them is processed straight away.
        awaitTrue("good event stored") { eventCount("poison-site") == 1 }

        val deadLettered = receiveFromDlq(expected = 3)
        assertEquals(setOf("this is not json", unknownVersion, "a message of an unknown kind"), deadLettered.toSet())
        assertEquals(1, eventCount("poison-site"), "poison never reached Postgres")
    }

    @Test
    fun `a reused siteSeq with a different eventId is dead-lettered and changes nothing`() {
        val site = "reuse-site"
        send(listOf(event(site, 1, "SKU-R", RECEIVED, 5)))
        awaitComplete(site, 1)
        val before = levels(site)

        val reuse = event(site, 1, "SKU-R", RECEIVED, 500) // same siteSeq, new eventId
        send(listOf(reuse))

        val deadLettered = receiveFromDlq(expected = 1)
        assertEquals(reuse, json.readValue(deadLettered.single(), InventoryEvent::class.java))
        assertEquals(before, levels(site))
        assertEquals(1, eventCount(site))
    }

    // --- Sync state and reporting views ---------------------------------------------------------

    @Test
    fun `complete_through_seq stops at the first gap, v_site_freshness shows it, and it catches up when filled`() {
        val site = "gap-site"
        val all = (1L..6).map { event(site, it, "SKU-G", RECEIVED, 1) }

        send(all.filter { it.siteSeq != 3L && it.siteSeq != 5L })
        awaitTrue("4 events stored") { eventCount(site) == 4 }
        awaitQueueDrained()
        assertEquals(Freshness(complete = 2, highest = 6, gap = 4), freshness(site).copy(lastEventAt = null))
        assertNotNull(freshness(site).lastEventAt)

        send(all.filter { it.siteSeq == 3L })
        awaitTrue("complete through 4") { freshness(site).complete == 4L }
        assertEquals(Freshness(complete = 4, highest = 6, gap = 2), freshness(site).copy(lastEventAt = null))

        send(all.filter { it.siteSeq == 5L })
        awaitComplete(site, 6)
        assertEquals(Freshness(complete = 6, highest = 6, gap = 0), freshness(site).copy(lastEventAt = null))
    }

    @Test
    fun `last_event_at is the cloud's receive time, not the site's clock`() {
        val site = "clock-site"
        val before = Instant.now().minusSeconds(5)
        send(listOf(event(site, 1, "SKU-T", RECEIVED, 1).copy(occurredAt = Instant.parse("2001-01-01T00:00:00Z"))))
        awaitComplete(site, 1)

        val lastEventAt = requireNotNull(freshness(site).lastEventAt)
        assertTrue(lastEventAt.isAfter(before), "last_event_at=$lastEventAt")
    }

    @Test
    fun `a heartbeat makes a site visible before its first event, and late or repeated heartbeats never move it back`() {
        val site = "heartbeat-site"
        val t0 = Instant.parse("2026-03-01T12:00:00Z")

        sendHeartbeat(site, highestSiteSeq = 5, receivedAt = t0)
        awaitTrue("heartbeat recorded") { heartbeatOf(site) != null }
        assertEquals(HeartbeatView(t0, 5, notYetReceived = 5, lastEventAt = null), heartbeatOf(site))
        assertEquals(Freshness(complete = 0, highest = 0, gap = 0), freshness(site))

        // Delivered late (older receive time, lower seq) and twice: nothing moves back.
        sendHeartbeat(site, highestSiteSeq = 3, receivedAt = t0.minusSeconds(60))
        sendHeartbeat(site, highestSiteSeq = 5, receivedAt = t0)
        awaitQueueDrained()
        assertEquals(HeartbeatView(t0, 5, notYetReceived = 5, lastEventAt = null), heartbeatOf(site))

        // Events arrive: the backlog shrinks. A newer heartbeat moves both columns forward.
        send((1L..5).map { event(site, it, "SKU-H", RECEIVED, 1) })
        awaitComplete(site, 5)
        sendHeartbeat(site, highestSiteSeq = 7, receivedAt = t0.plusSeconds(60))
        awaitTrue("newer heartbeat recorded") { heartbeatOf(site)?.lastHeartbeatAt == t0.plusSeconds(60) }
        val view = requireNotNull(heartbeatOf(site))
        assertEquals(7, view.edgeHighestSeq)
        assertEquals(2, view.notYetReceived)
        assertNotNull(view.lastEventAt)
        assertEquals(Freshness(complete = 5, highest = 5, gap = 0), freshness(site).copy(lastEventAt = null))
    }

    @Test
    fun `v_on_hand_by_sku sums a SKU across sites`() {
        val sku = "SKU-SUM-${UUID.randomUUID()}"
        send(listOf(event("sum-site-a", 1, sku, RECEIVED, 4), event("sum-site-b", 1, sku, RECEIVED, 6), event("sum-site-b", 2, sku, SOLD, 1)))
        awaitComplete("sum-site-a", 1)
        awaitComplete("sum-site-b", 2)

        assertEquals(9, query("SELECT on_hand FROM v_on_hand_by_sku WHERE sku = ?", sku) { it.getInt(1) }.single())
    }

    @Test
    fun `an event message continues the trace in its traceparent attribute, with the Postgres write as a child`() {
        val trace = "0af7651916cd43dd8448eb211c80319c"
        val publish = "b7ad6b7169203331"
        val traced = event("trace-site", 1, "SKU-T", RECEIVED, 1)
        val untraced = event("trace-site", 2, "SKU-T", RECEIVED, 1)
        sqs.sendMessage {
            it.queueUrl(queueUrl).messageBody(json.writeValueAsString(traced)).messageAttributes(
                mapOf(MessageKind.ATTRIBUTE to attribute(MessageKind.EVENT), "traceparent" to attribute("00-$trace-$publish-01")),
            )
        }
        sendRaw(json.writeValueAsString(untraced), kind = MessageKind.EVENT)
        awaitComplete("trace-site", 2)

        fun spansOf(event: InventoryEvent) = spans.finishedSpanItems.filter { it.attributes.get(EVENT_ID) == event.eventId.toString() }
        awaitTrue("spans exported") { spansOf(traced).size == 2 && spansOf(untraced).size == 2 }

        val process = spansOf(traced).single { it.name == "inventory-events process" }
        assertEquals(SpanKind.CONSUMER, process.kind)
        assertEquals(trace, process.traceId, "same trace as the publish span")
        assertEquals(publish, process.parentSpanId)
        assertEquals("trace-site", process.attributes.get(AttributeKey.stringKey("site.id")))
        val apply = spansOf(traced).single { it.name == "postgres apply" }
        assertEquals(process.spanContext, apply.parentSpanContext, "the Postgres write is a child of the consumer span")

        val fresh = spansOf(untraced).single { it.name == "inventory-events process" }
        assertTrue(fresh.traceId != trace && !fresh.parentSpanContext.isValid, "no attribute starts a new trace")
    }

    // --- helpers --------------------------------------------------------------------------------

    data class Level(val onHand: Int, val asOfSeq: Long, val updatedAt: Instant? = null)

    data class Freshness(val complete: Long, val highest: Long, val gap: Long, val lastEventAt: Instant? = null)

    data class HeartbeatView(val lastHeartbeatAt: Instant, val edgeHighestSeq: Long, val notYetReceived: Long, val lastEventAt: Instant?)

    private fun event(site: String, seq: Long, sku: String, type: EventType, quantity: Int) = InventoryEvent(
        eventId = UUID.randomUUID(),
        siteId = SiteId(site),
        siteSeq = seq,
        sku = Sku(sku),
        type = type,
        quantity = quantity,
        occurredAt = Instant.parse("2026-01-02T03:04:05Z").plusSeconds(seq),
    )

    /** A gapless 1..count stream over a few SKUs, with every event type, including COUNTED. */
    private fun randomStream(site: String, count: Int): List<InventoryEvent> {
        val random = Random(site.hashCode())
        return (1L..count).map { seq ->
            val type = when (random.nextInt(10)) {
                in 0..4 -> RECEIVED
                in 5..8 -> SOLD
                else -> COUNTED
            }
            event(site, seq, "SKU-${random.nextInt(5)}", type, random.nextInt(0, 25))
        }
    }

    /** SPEC 5 rules applied in siteSeq order: the answer the processor must reach. */
    private fun expectedLevels(events: List<InventoryEvent>): Map<String, Pair<Int, Long>> =
        events.sortedBy { it.siteSeq }.groupBy { it.sku.value }.mapValues { (_, skuEvents) ->
            val onHand = skuEvents.fold(0) { acc, e ->
                when (e.type) {
                    RECEIVED -> acc + e.quantity
                    SOLD -> acc - e.quantity
                    COUNTED -> e.quantity
                }
            }
            onHand to skuEvents.maxOf { it.siteSeq }
        }

    /** Publishes like ingest-api: one message per event, SendMessageBatch chunks of 10, same attributes. */
    private fun send(events: List<InventoryEvent>) {
        val batchId = UUID.randomUUID().toString()
        events.chunked(10).forEach { chunk ->
            val entries = chunk.mapIndexed { i, e ->
                SendMessageBatchRequestEntry.builder()
                    .id(i.toString())
                    .messageBody(json.writeValueAsString(e))
                    .messageAttributes(
                        mapOf(
                            "siteId" to attribute(e.siteId.value),
                            "eventId" to attribute(e.eventId.toString()),
                            "batchId" to attribute(batchId),
                        ),
                    )
                    .build()
            }
            val response = sqs.sendMessageBatch { it.queueUrl(queueUrl).entries(entries) }
            assertTrue(response.failed().isEmpty(), response.failed().toString())
        }
    }

    private fun sendRaw(body: String, kind: String? = null) {
        sqs.sendMessage { m ->
            m.queueUrl(queueUrl).messageBody(body)
            kind?.let { m.messageAttributes(mapOf(MessageKind.ATTRIBUTE to attribute(it))) }
        }
    }

    /** Publishes like ingest-api's heartbeat endpoint. */
    private fun sendHeartbeat(site: String, highestSiteSeq: Long, receivedAt: Instant) {
        val heartbeat = Heartbeat(SiteId(site), highestSiteSeq, unsent = 0, sentAt = Instant.parse("2001-01-01T00:00:00Z"))
        sendRaw(json.writeValueAsString(HeartbeatReceived(heartbeat, receivedAt)), kind = MessageKind.HEARTBEAT)
    }

    private fun heartbeatOf(site: String): HeartbeatView? =
        query("SELECT last_heartbeat_at, edge_highest_seq, not_yet_received, last_event_at FROM v_site_freshness WHERE site_id = ?", site) {
            HeartbeatView(it.getTimestamp(1).toInstant(), it.getLong(2), it.getLong(3), it.getTimestamp(4)?.toInstant())
        }.singleOrNull()

    private fun attribute(value: String) = MessageAttributeValue.builder().dataType("String").stringValue(value).build()

    /** Receives (and deletes) [expected] messages from the DLQ; the redrive needs 5 receives, so this can take a while. */
    private fun receiveFromDlq(expected: Int): List<String> {
        val bodies = mutableListOf<String>()
        awaitTrue("$expected messages in the DLQ", timeoutSeconds = 90) {
            sqs.receiveMessage { it.queueUrl(dlqUrl).maxNumberOfMessages(10).waitTimeSeconds(1) }.messages().forEach { m ->
                bodies += m.body()
                sqs.deleteMessage { it.queueUrl(dlqUrl).receiptHandle(m.receiptHandle()) }
            }
            bodies.size >= expected
        }
        assertEquals(expected, bodies.size)
        return bodies
    }

    private fun awaitComplete(site: String, through: Long) =
        awaitTrue("$site complete through $through") { query("SELECT complete_through_seq FROM site_sync_state WHERE site_id = ?", site) { it.getLong(1) }.singleOrNull() == through }

    private fun dlqDepth(): Int = sqs.getQueueAttributes {
        it.queueUrl(dlqUrl).attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES)
    }.attributes()[QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES]!!.toInt()

    /** Waits until no message is visible or in flight on the main queue, so duplicates have been handled too. */
    private fun awaitQueueDrained() = awaitTrue("main queue drained") {
        val attributes = sqs.getQueueAttributes {
            it.queueUrl(queueUrl).attributeNames(
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE,
            )
        }.attributes()
        attributes.values.all { it == "0" }
    }

    private fun awaitTrue(what: String, timeoutSeconds: Long = 60, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(200)
        }
        throw AssertionError("timed out after ${timeoutSeconds}s waiting for: $what")
    }

    private fun levels(site: String): Map<String, Level> =
        query("SELECT sku, on_hand, as_of_seq, updated_at FROM inventory_level WHERE site_id = ?", site) {
            it.getString(1) to Level(it.getInt(2), it.getLong(3), it.getTimestamp(4).toInstant())
        }.toMap()

    private fun eventCount(site: String): Int =
        query("SELECT count(*) FROM inventory_event WHERE site_id = ?", site) { it.getInt(1) }.single()

    private fun freshness(site: String): Freshness =
        query("SELECT complete_through_seq, highest_seq_received, gap, last_event_at FROM v_site_freshness WHERE site_id = ?", site) {
            Freshness(it.getLong(1), it.getLong(2), it.getLong(3), it.getTimestamp(4)?.toInstant())
        }.single()

    private fun <T> query(sql: String, vararg params: String, row: (ResultSet) -> T): List<T> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.prepareStatement(sql).use { st ->
                params.forEachIndexed { i, p -> st.setString(i + 1, p) }
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(row(rs)) } }
            }
        }

    private companion object {
        val EVENT_ID: AttributeKey<String> = AttributeKey.stringKey("event.id")
    }
}
