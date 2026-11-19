package sitesync.common

import io.micronaut.json.tree.JsonNode
import io.micronaut.serde.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class InventoryEventSerdeTest {

    private val mapper = ObjectMapper.getDefault()

    private fun event(type: EventType = EventType.RECEIVED, seq: Long = 1) = InventoryEvent(
        eventId = UUID.fromString("0190f3a2-7c4e-7b1a-9d2e-3f4a5b6c7d8e"),
        siteId = SiteId("site-a"),
        siteSeq = seq,
        sku = Sku("SKU-001"),
        type = type,
        quantity = 5,
        occurredAt = Instant.parse("2026-01-02T03:04:05.123Z"),
    )

    private inline fun <reified T : Any> roundTrip(value: T): T =
        read(mapper.writeValueAsString(value))

    private inline fun <reified T : Any> read(json: String): T =
        requireNotNull(mapper.readValue(json, T::class.java))

    private fun JsonNode.field(name: String): JsonNode = requireNotNull(get(name)) { "missing field '$name'" }

    @Test
    fun `event round-trips for every type`() {
        for (type in EventType.entries) {
            val original = event(type)
            assertEquals(original, roundTrip(original), "type $type")
        }
    }

    @Test
    fun `batch round-trips with its events in order`() {
        val original = EventBatch(
            batchId = UUID.fromString("0190f3a2-0000-7000-8000-000000000001"),
            events = listOf(event(seq = 1), event(EventType.SOLD, seq = 2), event(EventType.COUNTED, seq = 3)),
        )
        assertEquals(original, roundTrip(original))
    }

    @Test
    fun `heartbeat round-trips, alone and wrapped with the receive time`() {
        val heartbeat = Heartbeat(SiteId("site-a"), highestSiteSeq = 42, unsent = 3, sentAt = Instant.parse("2026-01-02T03:04:05.123Z"))
        assertEquals(heartbeat, roundTrip(heartbeat))
        val received = HeartbeatReceived(heartbeat, Instant.parse("2026-01-02T03:04:06Z"))
        assertEquals(received, roundTrip(received))
        assertEquals("site-a", mapper.writeValueToTree(heartbeat).field("siteId").stringValue)
    }

    @Test
    fun `value classes serialize as plain strings`() {
        val tree = mapper.writeValueToTree(event())
        assertEquals("site-a", tree.field("siteId").stringValue)
        assertEquals("SKU-001", tree.field("sku").stringValue)
        assertEquals("RECEIVED", tree.field("type").stringValue)
        assertEquals("0190f3a2-7c4e-7b1a-9d2e-3f4a5b6c7d8e", tree.field("eventId").stringValue)
        assertEquals(1, tree.field("schemaVersion").intValue)
        assertEquals("2026-01-02T03:04:05.123Z", tree.field("occurredAt").stringValue)
    }

    @Test
    fun `unknown fields are ignored on events and batches`() {
        val json = """
            {
              "batchId": "0190f3a2-0000-7000-8000-000000000001",
              "producer": "a newer edge build",
              "events": [{
                "eventId": "0190f3a2-7c4e-7b1a-9d2e-3f4a5b6c7d8e",
                "siteId": "site-a",
                "siteSeq": 1,
                "sku": "SKU-001",
                "type": "RECEIVED",
                "quantity": 5,
                "occurredAt": "2026-01-02T03:04:05.123Z",
                "schemaVersion": 1,
                "scannerId": "lane-3",
                "extra": { "nested": [1, 2, 3] }
              }]
            }
        """.trimIndent()

        val batch = read<EventBatch>(json)

        assertEquals(EventBatch(UUID.fromString("0190f3a2-0000-7000-8000-000000000001"), listOf(event())), batch)
    }

    @Test
    fun `missing schemaVersion defaults to the current version`() {
        val json = """
            {
              "eventId": "0190f3a2-7c4e-7b1a-9d2e-3f4a5b6c7d8e",
              "siteId": "site-a",
              "siteSeq": 1,
              "sku": "SKU-001",
              "type": "RECEIVED",
              "quantity": 5,
              "occurredAt": "2026-01-02T03:04:05.123Z"
            }
        """.trimIndent()

        assertEquals(InventoryEvent.CURRENT_SCHEMA_VERSION, read<InventoryEvent>(json).schemaVersion)
    }
}
