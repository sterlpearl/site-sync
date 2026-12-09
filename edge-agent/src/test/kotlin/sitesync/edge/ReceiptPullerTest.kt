package sitesync.edge

import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * SPEC 6.1 and M8.4's done-when (c): a receipt pulled twice produces one event. ingest-api is faked
 * by a controller in this same server, which returns the same receipts until they're acked.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReceiptPullerTest : TestPropertyProvider {

    @Inject lateinit var puller: ReceiptPuller
    @Inject lateinit var fake: FakeReceipts
    @Inject lateinit var outbox: OutboxRepository
    @Inject lateinit var inventory: LocalInventoryRepository
    @Inject lateinit var applied: AppliedReceiptRepository

    override fun getProperties(): Map<String, String> {
        val port = ServerSocket(0).use { it.localPort }
        return mapOf(
            "micronaut.server.port" to "$port",
            "micronaut.http.services.ingest.url" to "http://localhost:$port",
            "fake-receipts.enabled" to "true",
        )
    }

    @Test
    fun `a receipt pulled twice is applied once, as a RECEIVED scan by intake`() {
        val receipt = Receipt(UUID.randomUUID(), "RCPT-1", 24)
        fake.ready += receipt
        fake.loseAcks = true

        // The first ack is lost, so the next pull returns the receipt again.
        assertThrows<Exception> { puller.pullOnce() }
        fake.loseAcks = false
        assertEquals(0, puller.pullOnce(), "already applied, so skipped and acked")

        val events = outbox.findAllOrderBySiteSeq().map { it.payload }.filter { it.sku.value == "RCPT-1" }
        assertEquals(1, events.size)
        assertEquals(sitesync.common.EventType.RECEIVED, events.single().type)
        assertEquals(24, events.single().quantity)
        assertEquals(INTAKE_DEVICE, events.single().deviceId)
        assertEquals(24, inventory.findBySku("RCPT-1")?.onHand)
        assertEquals(events.single().eventId, applied.findById(receipt.receiptId).orElseThrow().eventId)
        assertEquals(listOf(receipt.receiptId, receipt.receiptId), fake.acks.toList())
        assertEquals(emptyList<Receipt>(), fake.ready.toList(), "acked receipts aren't returned again")
    }

    @Test
    fun `applies every receipt in a pull`() {
        val receipts = (1..3).map { Receipt(UUID.randomUUID(), "RCPT-MANY", it) }
        fake.ready += receipts
        assertEquals(3, puller.pullOnce())
        assertEquals(6, inventory.findBySku("RCPT-MANY")?.onHand)
    }
}

/** Stands in for ingest-api's receipt routes (SPEC 6.2). */
@Singleton
@Requires(property = "fake-receipts.enabled", value = "true")
@Controller("/v1/sites/{siteId}/receipts")
class FakeReceipts {
    val ready = CopyOnWriteArrayList<Receipt>()
    val acks = CopyOnWriteArrayList<UUID>()
    @Volatile var loseAcks = false

    @Get
    fun list(@PathVariable siteId: String): ReceiptPage = ReceiptPage(ready.toList())

    @Post("/{receiptId}:ack")
    fun ack(@PathVariable siteId: String, @PathVariable receiptId: UUID): HttpResponse<*> {
        acks += receiptId
        if (loseAcks) return HttpResponse.status<Any>(HttpStatus.SERVICE_UNAVAILABLE)
        ready.removeIf { it.receiptId == receiptId }
        return HttpResponse.noContent<Any>()
    }
}
