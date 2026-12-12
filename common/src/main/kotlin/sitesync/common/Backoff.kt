package sitesync.common

import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

/**
 * Exponential backoff with full jitter (SPEC 6.1, 9.6; also the alert notifier, 6.5): after the n-th consecutive failure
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

    /**
     * With a server hint (`Retry-After`), waits the hint plus the usual jittered delay: at least as
     * long as the server asked, and still spread out so sites don't all come back at once.
     */
    fun delayAfterFailure(consecutiveFailures: Int, hint: Duration? = null): Duration {
        require(consecutiveFailures >= 1)
        val ceilingMillis = ceilingMillis(consecutiveFailures)
        val jittered = Duration.ofMillis(random.nextLong(ceilingMillis + 1))
        return if (hint == null) jittered else hint + jittered
    }

    /** min(cap, base * 2^(n-1)) in milliseconds, without overflowing for large n. */
    fun ceilingMillis(consecutiveFailures: Int): Long {
        val shift = (consecutiveFailures - 1).coerceAtMost(62)
        val exponential = base.toMillis().let { if (it > (Long.MAX_VALUE shr shift)) Long.MAX_VALUE else it shl shift }
        return minOf(exponential, cap.toMillis())
    }
}

/**
 * Reads a `Retry-After` value (RFC 9110: whole seconds, or an HTTP date), capped at [max].
 * Returns null if it can't be read, and zero for a time already past.
 */
fun parseRetryAfter(value: String?, now: Instant, max: Duration): Duration? {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return null
    val wait = text.toLongOrNull()?.let { Duration.ofSeconds(it.coerceAtLeast(0)) }
        ?: runCatching { Duration.between(now, ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()) }
            .getOrNull()
            ?.let { if (it.isNegative) Duration.ZERO else it }
        ?: return null
    return minOf(wait, max)
}
