package sitesync.processor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** SPEC 6.3: the once-a-minute line the scale test reads. */
class ConsumerStatsTest {

    @Test
    fun `the summary gives the median and p95 of sorted timings`() {
        val millis = (1L..100L).map { it * 1_000_000 }.toLongArray() // 1 ms .. 100 ms
        assertEquals("median 50.0 ms, p95 95.0 ms", ConsumerStats.summary(millis))
        assertEquals("none", ConsumerStats.summary(LongArray(0)))
    }

    @Test
    fun `drain reports what was handled since the last call, then starts again`() {
        val stats = ConsumerStats()
        assertNull(stats.drain(), "nothing handled, nothing logged")

        repeat(3) { stats.timeApply { true } }
        stats.recordDelete(2_000_000)
        val line = stats.drain()!!
        assertTrue(line.startsWith("Handled 3 messages in the last minute"), line)
        assertTrue(line.contains("delete batch median 2.0 ms, p95 2.0 ms (1 batches)"), line)

        assertNull(stats.drain(), "drained: the next minute starts empty")
    }

    @Test
    fun `an apply that throws is still timed`() {
        val stats = ConsumerStats()
        runCatching { stats.timeApply { error("boom") } }
        assertTrue(stats.drain()!!.startsWith("Handled 1 messages"))
    }
}
