package sitesync.edge

import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import sitesync.common.EventType
import sitesync.common.InventoryEvent
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.random.Random

/** Each test class gets its own context and therefore its own fresh SQLite database. */
@MicronautTest(transactional = false)
class ConcurrentScanTest(
    @param:Client("/") private val client: HttpClient,
    private val outbox: OutboxRepository,
    private val sequences: SiteSequenceRepository,
) {
    private val skus = (1..5).map { "SKU-$it" }

    @Test
    fun `concurrent scans get a gapless siteSeq and on-hand matches a replay in siteSeq order`() {
        val threads = 16
        val scansPerThread = 50
        val total = threads * scansPerThread
        val random = Random(42)
        val requests = List(total) {
            val type = EventType.entries[random.nextInt(EventType.entries.size)]
            ScanRequest(skus[random.nextInt(skus.size)], type, random.nextInt(0, 20))
        }

        val start = sequences.nextSeq()
        val returned = Executors.newFixedThreadPool(threads).use { pool ->
            requests.map { request ->
                pool.submit(Callable {
                    client.toBlocking().retrieve(HttpRequest.POST("/scans", request), InventoryEvent::class.java)
                })
            }.map { it.get() }
        }

        // These scans got exactly the next `total` numbers, each once.
        assertEquals((start until start + total).toList(), returned.map { it.siteSeq }.sorted())
        // The whole outbox is gapless from 1, whatever else ran against this database first.
        val rows = outbox.findAllOrderBySiteSeq()
        assertEquals((1L until sequences.nextSeq()).toList(), rows.map { it.siteSeq })
        assertEquals(start + total, sequences.nextSeq())
        assertTrue(rows.map { it.eventId }.containsAll(returned.map { it.eventId }))

        // On-hand for every SKU equals replaying the whole outbox in siteSeq order. COUNTED doesn't commute, so this
        // only holds if the on-hand updates ran in the same order the sequence numbers were handed out.
        val replayed = mutableMapOf<String, Int>()
        for (event in rows.map { it.payload }) {
            replayed[event.sku.value] = applyScan(replayed[event.sku.value] ?: 0, event.type, event.quantity)
        }
        val local = client.toBlocking()
            .retrieve(HttpRequest.GET<Any>("/inventory"), Argument.listOf(OnHand::class.java))
            .associate { it.sku to it.onHand }
        assertEquals(replayed, local)
    }

    @Test
    fun `concurrent received and sold give the arithmetic total per sku`() {
        val sku = "SUM-1"
        val requests = List(400) { i -> ScanRequest(sku, if (i % 3 == 0) EventType.SOLD else EventType.RECEIVED, i % 7 + 1) }
        val expected = requests.sumOf { if (it.type == EventType.SOLD) -it.quantity else it.quantity }

        Executors.newFixedThreadPool(16).use { pool ->
            requests.map { request ->
                pool.submit { client.toBlocking().exchange(HttpRequest.POST("/scans", request), InventoryEvent::class.java) }
            }.forEach { it.get() }
        }

        assertEquals(expected, client.toBlocking().retrieve("/inventory/$sku", OnHand::class.java).onHand)
    }
}
