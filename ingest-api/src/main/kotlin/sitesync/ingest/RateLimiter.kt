package sitesync.ingest

import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.context.annotation.Context
import sitesync.common.SiteId
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

@ConfigurationProperties("ingest.rate-limit")
data class RateLimitConfig @ConfigurationInject constructor(
    /** Events per second each site may send, sustained. */
    val eventsPerSecond: Double,
    /** Events a site may send at once after being quiet. At least a full batch (500). */
    val burst: Int,
)

/**
 * SPEC 6.2: a token bucket per site, counted in events (a heartbeat costs 1). Each bucket holds up to
 * [RateLimitConfig.burst] tokens and refills at [RateLimitConfig.eventsPerSecond]. In memory, so
 * each ingest-api instance limits separately.
 */
@Context // eager: a bad limit fails startup
class SiteRateLimiter(config: RateLimitConfig) {
    init {
        require(config.eventsPerSecond > 0) { "ingest.rate-limit.events-per-second must be positive" }
        require(config.burst >= MAX_BATCH_EVENTS) { "ingest.rate-limit.burst must be at least a full batch ($MAX_BATCH_EVENTS)" }
    }

    private val buckets = TokenBuckets<SiteId>(config.eventsPerSecond, config.burst.toDouble())

    /** Null if the site may send [cost] events now (and they're counted); otherwise how long to wait. */
    fun tryAcquire(site: SiteId, cost: Int): Duration? = buckets.tryAcquire(site, cost.toDouble())
}

/** Token buckets by key. [nanoTime] is injectable so tests control the clock. */
class TokenBuckets<K : Any>(
    private val perSecond: Double,
    private val capacity: Double,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private class Bucket(var tokens: Double, var updatedNanos: Long)

    private val buckets = ConcurrentHashMap<K, Bucket>()

    private companion object {
        const val EPSILON = 1e-6
    }

    fun tryAcquire(key: K, cost: Double): Duration? {
        require(cost in 0.0..capacity) { "cost $cost is outside 0..$capacity" }
        val bucket = buckets.computeIfAbsent(key) { Bucket(capacity, nanoTime()) }
        synchronized(bucket) {
            val now = nanoTime()
            bucket.tokens = minOf(capacity, bucket.tokens + (now - bucket.updatedNanos) / 1e9 * perSecond)
            bucket.updatedNanos = now
            // EPSILON absorbs floating-point noise: refilling 49.99 by 0.01 can land at 49.9999999.
            if (bucket.tokens + EPSILON >= cost) {
                bucket.tokens = maxOf(0.0, bucket.tokens - cost)
                return null
            }
            val waitMillis = (cost - bucket.tokens) / perSecond * 1000
            return Duration.ofMillis(ceil(waitMillis - EPSILON).toLong())
        }
    }
}
