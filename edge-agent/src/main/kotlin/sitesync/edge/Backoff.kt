package sitesync.edge

import java.time.Duration
import kotlin.random.Random

/**
 * Exponential backoff with full jitter (SPEC 6.1, 9.6): after the n-th consecutive failure
 * (n starting at 1), wait a uniformly random time in [0, min(cap, base * 2^(n-1))].
 * Sites that fail together then retry at scattered times instead of in waves.
 */
class Backoff(
    private val base: Duration,
    private val cap: Duration,
    private val random: Random = Random.Default,
) {
    init {
        require(!base.isNegative && !base.isZero) { "backoff base must be positive" }
        require(cap >= base) { "backoff cap must be at least the base" }
    }

    fun delayAfterFailure(consecutiveFailures: Int): Duration {
        require(consecutiveFailures >= 1)
        val ceilingMillis = ceilingMillis(consecutiveFailures)
        return Duration.ofMillis(random.nextLong(ceilingMillis + 1))
    }

    /** min(cap, base * 2^(n-1)) in milliseconds, without overflowing for large n. */
    fun ceilingMillis(consecutiveFailures: Int): Long {
        val shift = (consecutiveFailures - 1).coerceAtMost(62)
        val exponential = base.toMillis().let { if (it > (Long.MAX_VALUE shr shift)) Long.MAX_VALUE else it shl shift }
        return minOf(exponential, cap.toMillis())
    }
}
