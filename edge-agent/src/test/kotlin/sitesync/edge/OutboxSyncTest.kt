package sitesync.edge

import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import sitesync.common.EventType
import sitesync.common.Sku
import java.time.Duration
import java.time.Instant

/** Outbox bookkeeping with the sync loop off (application-test.yml): mark-sent, prune, and status. */
@MicronautTest(transactional = false)
class OutboxSyncTest(
    @param:Client("/") private val client: HttpClient,
    private val scans: ScanService,
    private val outbox: OutboxRepository,
    private val worker: SyncWorker,
    private val config: SyncConfig,
) {

    @Test
    fun `defaults from application yml`() {
        assertEquals(100, config.batchSize)
        assertEquals(Duration.ofSeconds(1), config.backoffBase)
        assertEquals(Duration.ofSeconds(60), config.backoffCap)
        assertEquals(Duration.ofSeconds(10), config.startupDelayMax)
        assertEquals(Duration.ofDays(7), config.retention)
    }

    @Test
    fun `prune deletes sent rows older than the retention and never touches unsent ones`() {
        val oldSent = scans.scan(Sku("PRUNE-1"), EventType.RECEIVED, 1)
        val recentSent = scans.scan(Sku("PRUNE-1"), EventType.RECEIVED, 1)
        val unsent = scans.scan(Sku("PRUNE-1"), EventType.RECEIVED, 1)
        outbox.markSent(listOf(oldSent.eventId), Instant.now().minus(Duration.ofDays(8)))
        outbox.markSent(listOf(recentSent.eventId), Instant.now().minus(Duration.ofDays(6)))

        worker.prune()

        assertNull(outbox.findByEventId(oldSent.eventId))
        assertEquals(recentSent.eventId, outbox.findByEventId(recentSent.eventId)?.eventId)
        assertNull(outbox.findByEventId(unsent.eventId)?.sentAt)
    }

    @Test
    fun `sync status reports the unsent count and no backoff while idle`() {
        scans.scan(Sku("STATUS-1"), EventType.RECEIVED, 2)

        val status = client.toBlocking().retrieve("/sync/status", SyncStatus::class.java)

        assertEquals(outbox.countBySentAtIsNull(), status.unsent)
        assertEquals(Duration.ZERO, status.currentBackoff)
        assertNull(status.lastSuccessfulSync)
    }
}
