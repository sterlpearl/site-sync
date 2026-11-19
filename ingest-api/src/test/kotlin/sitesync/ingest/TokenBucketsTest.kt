package sitesync.ingest

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Duration

class TokenBucketsTest {
    private var now = 0L
    private val buckets = TokenBuckets<String>(perSecond = 10.0, capacity = 100.0) { now }

    private fun advance(millis: Long) { now += millis * 1_000_000 }

    @Test
    fun `a full bucket allows a burst, then says exactly how long until the next request fits`() {
        assertNull(buckets.tryAcquire("a", 100.0))
        assertEquals(Duration.ofMillis(5_000), buckets.tryAcquire("a", 50.0), "50 tokens at 10/s")

        advance(4_999)
        assertEquals(Duration.ofMillis(1), buckets.tryAcquire("a", 50.0))
        advance(1)
        assertNull(buckets.tryAcquire("a", 50.0))
    }

    @Test
    fun `a refused request takes nothing, and refill stops at the capacity`() {
        assertNull(buckets.tryAcquire("a", 90.0))
        buckets.tryAcquire("a", 50.0) // refused
        advance(4_000) // 10 + 40 = 50
        assertNull(buckets.tryAcquire("a", 50.0))

        advance(3_600_000) // an hour idle
        assertNull(buckets.tryAcquire("a", 100.0))
        assertEquals(Duration.ofMillis(100), buckets.tryAcquire("a", 1.0), "no more than the capacity built up")
    }

    @Test
    fun `each key has its own bucket`() {
        assertNull(buckets.tryAcquire("a", 100.0))
        assertNull(buckets.tryAcquire("b", 100.0), "b is unaffected by a")
        assertEquals(Duration.ofMillis(100), buckets.tryAcquire("a", 1.0))
    }
}
