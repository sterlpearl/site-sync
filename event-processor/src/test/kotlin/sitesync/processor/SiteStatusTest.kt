package sitesync.processor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/** SPEC 6.6: a site's status is the first rule that applies. */
class SiteStatusTest {

    private val now = Instant.parse("2026-11-19T12:00:00Z")
    private val offlineAfter = Duration.ofMinutes(5)
    private val recent = now.minusSeconds(10)
    private val old = now.minus(Duration.ofMinutes(6))

    private fun status(lastEventAt: Instant?, lastHeartbeatAt: Instant?, gap: Long = 0, notYetReceived: Long = 0) =
        siteStatus(now, offlineAfter, lastEventAt, lastHeartbeatAt, gap, notYetReceived)

    @Test
    fun `recent events and heartbeat with nothing missing is OK`() =
        assertEquals(SiteStatus.OK, status(recent, recent))

    @Test
    fun `an old heartbeat is OFFLINE even with a gap and a backlog`() =
        assertEquals(SiteStatus.OFFLINE, status(recent, old, gap = 3, notYetReceived = 7))

    @Test
    fun `without heartbeats the latest event decides, like SITE_OFFLINE`() {
        assertEquals(SiteStatus.OFFLINE, status(old, null))
        assertEquals(SiteStatus.OK, status(recent, null))
        assertEquals(SiteStatus.OFFLINE, status(null, null))
    }

    @Test
    fun `exactly offline-after ago still counts as recent`() =
        assertEquals(SiteStatus.OK, status(now - offlineAfter, now - offlineAfter))

    @Test
    fun `a gap comes before a backlog`() {
        assertEquals(SiteStatus.GAP, status(recent, recent, gap = 1, notYetReceived = 5))
        assertEquals(SiteStatus.BACKLOG, status(recent, recent, notYetReceived = 5))
    }

    @Test
    fun `a fresh heartbeat with old or no events is IDLE`() {
        assertEquals(SiteStatus.IDLE, status(old, recent))
        assertEquals(SiteStatus.IDLE, status(null, recent))
    }
}
