package sitesync.edge

import io.micronaut.core.type.Argument
import io.micronaut.data.jdbc.runtime.JdbcOperations
import io.micronaut.transaction.TransactionOperations
import java.sql.Connection
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import sitesync.common.EventType
import sitesync.common.EventType.COUNTED
import sitesync.common.EventType.RECEIVED
import sitesync.common.EventType.SOLD
import sitesync.common.InventoryEvent
import sitesync.common.SiteId
import sitesync.common.Sku

@MicronautTest(transactional = false)
class ScanApiTest(
    @param:Client("/") private val client: HttpClient,
    private val outbox: OutboxRepository,
    private val jdbc: JdbcOperations,
    private val tx: TransactionOperations<Connection>,
) {
    private val http get() = client.toBlocking()

    private fun scan(sku: String, type: EventType, quantity: Int): InventoryEvent =
        http.retrieve(HttpRequest.POST("/scans", ScanRequest(sku, type, quantity)), InventoryEvent::class.java)

    private fun onHand(sku: String): Int = http.retrieve("/inventory/$sku", OnHand::class.java).onHand

    @Test
    fun `received adds, sold subtracts, counted resets`() {
        scan("RULES-1", RECEIVED, 10)
        assertEquals(10, onHand("RULES-1"))
        scan("RULES-1", SOLD, 3)
        assertEquals(7, onHand("RULES-1"))
        scan("RULES-1", COUNTED, 20)
        assertEquals(20, onHand("RULES-1"))
        scan("RULES-1", SOLD, 5)
        assertEquals(15, onHand("RULES-1"))
        scan("RULES-1", COUNTED, 0)
        assertEquals(0, onHand("RULES-1"))
    }

    @Test
    fun `sold can take on-hand below zero`() {
        scan("NEG-1", RECEIVED, 3)
        scan("NEG-1", SOLD, 5)
        assertEquals(-2, onHand("NEG-1"))
    }

    @Test
    fun `scan returns the event and writes the same event to the outbox, unsent`() {
        val event = scan("OUTBOX-1", RECEIVED, 4)

        assertEquals(SiteId("site-a"), event.siteId)
        assertEquals(Sku("OUTBOX-1"), event.sku)
        assertEquals(RECEIVED, event.type)
        assertEquals(4, event.quantity)
        assertEquals(InventoryEvent.CURRENT_SCHEMA_VERSION, event.schemaVersion)
        assertEquals(7, event.eventId.version())

        val row = requireNotNull(outbox.findByEventId(event.eventId)) { "no outbox row for ${event.eventId}" }
        assertEquals(event, row.payload)
        assertEquals(event.siteSeq, row.siteSeq)
        assertNull(row.sentAt)

        // Stored as a JSON object, not as a quoted JSON string.
        val stored = tx.executeRead {
            jdbc.prepareStatement("SELECT CAST(payload AS VARCHAR) FROM outbox WHERE event_id = ?") { st ->
                st.setObject(1, event.eventId)
                st.executeQuery().use { rs -> rs.next(); rs.getString(1) }
            }
        }
        assertTrue(stored.startsWith("{"), stored)
        assertTrue(stored.contains("\"siteSeq\":${event.siteSeq}"), stored)
    }

    @Test
    fun `negative quantity is rejected and consumes no sequence number`() {
        val before = scan("BAD-1", RECEIVED, 1)

        val error = assertThrows<HttpClientResponseException> { scan("BAD-1", SOLD, -1) }
        assertEquals(HttpStatus.BAD_REQUEST, error.status)

        val after = scan("BAD-1", RECEIVED, 1)
        assertEquals(before.siteSeq + 1, after.siteSeq)
        assertEquals(2, onHand("BAD-1"))
    }

    @Test
    fun `unknown event type is rejected`() {
        val body = mapOf("sku" to "BAD-2", "type" to "STOLEN", "quantity" to 1)
        val error = assertThrows<HttpClientResponseException> { http.exchange(HttpRequest.POST("/scans", body), String::class.java) }
        assertEquals(HttpStatus.BAD_REQUEST, error.status)
    }

    @Test
    fun `sku never scanned here is 404`() {
        val error = assertThrows<HttpClientResponseException> { http.retrieve("/inventory/NEVER-SCANNED", OnHand::class.java) }
        assertEquals(HttpStatus.NOT_FOUND, error.status)
    }

    @Test
    fun `inventory lists every scanned sku`() {
        scan("LIST-B", RECEIVED, 2)
        scan("LIST-A", RECEIVED, 1)

        val all = http.retrieve(HttpRequest.GET<Any>("/inventory"), Argument.listOf(OnHand::class.java))

        val skus = all.map { it.sku }
        assertTrue(skus.containsAll(listOf("LIST-A", "LIST-B")))
        assertEquals(skus.sorted(), skus)
        assertEquals(1, all.single { it.sku == "LIST-A" }.onHand)
    }
}
