package sitesync.edge

import sitesync.common.Backoff
import sitesync.common.parseRetryAfter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

class BackoffTest {

    private val backoff = Backoff(base = Duration.ofSeconds(1), cap = Duration.ofSeconds(60), random = Random(42))

    @Test
    fun `ceiling doubles from the 1s base and stops at the 60s cap`() {
        val ceilings = (1..10).map { backoff.ceilingMillis(it) }
        assertEquals(listOf(1_000L, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000, 60_000, 60_000), ceilings)
        assertEquals(60_000L, backoff.ceilingMillis(10_000), "no overflow after many failures")
    }

    @Test
    fun `full jitter spreads delays over the whole range from zero to the ceiling`() {
        for (failures in listOf(1, 3, 7, 50)) {
            val ceiling = backoff.ceilingMillis(failures)
            val delays = List(2_000) { backoff.delayAfterFailure(failures).toMillis() }

            assertTrue(delays.all { it in 0..ceiling }, "all within [0, $ceiling]")
            // Uniform over [0, ceiling]: values land in the bottom and top tenth, and the mean is near the middle.
            assertTrue(delays.any { it < ceiling / 10 } && delays.any { it > ceiling * 9 / 10 }, "spread across the range")
            assertEquals(ceiling / 2.0, delays.average(), ceiling * 0.05)
        }
    }

    @Test
    fun `startup delay is uniform between zero and the maximum`() {
        val max = Duration.ofSeconds(10)
        val delays = List(2_000) { randomDelayUpTo(max, Random(it)).toMillis() }

        assertTrue(delays.all { it in 0..10_000 })
        assertEquals(5_000.0, delays.average(), 500.0)
        assertEquals(Duration.ZERO, randomDelayUpTo(Duration.ZERO))
    }

    @Test
    fun `with a Retry-After hint, every delay is at least the hint, plus jitter spread over the ceiling`() {
        val hint = Duration.ofSeconds(10)
        val delays = (1..10_000).map { backoff.delayAfterFailure(3, hint).toMillis() } // ceiling 4s
        assertTrue(delays.all { it in 10_000..14_000 }, "between the hint and hint + ceiling")
        assertEquals(12_000.0, delays.average(), 200.0)
        assertTrue(delays.distinct().size > 1_000, "spread out, not all the same")
    }

    @Test
    fun `Retry-After is read as seconds or an HTTP date, capped, and ignored when unreadable`() {
        val now = Instant.parse("2026-11-19T12:00:00Z")
        val max = Duration.ofMinutes(5)
        assertEquals(Duration.ofSeconds(10), parseRetryAfter("10", now, max))
        assertEquals(Duration.ofSeconds(10), parseRetryAfter(" 10 ", now, max))
        assertEquals(Duration.ofSeconds(90), parseRetryAfter("Thu, 19 Nov 2026 12:01:30 GMT", now, max))
        assertEquals(Duration.ZERO, parseRetryAfter("Thu, 19 Nov 2026 11:00:00 GMT", now, max), "a date already past")
        assertEquals(Duration.ZERO, parseRetryAfter("-5", now, max))
        assertEquals(max, parseRetryAfter("86400", now, max), "capped at the maximum")
        for (bad in listOf(null, "", "soon", "1.5", "Thursday")) assertNull(parseRetryAfter(bad, now, max), "'$bad'")
    }
}
