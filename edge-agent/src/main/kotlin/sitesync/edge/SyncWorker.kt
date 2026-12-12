package sitesync.edge

import sitesync.common.Backoff
import sitesync.common.parseRetryAfter
import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.context.annotation.Property
import io.micronaut.context.event.StartupEvent
import io.micronaut.data.model.Pageable
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.runtime.event.annotation.EventListener
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.serde.annotation.Serdeable
import jakarta.annotation.PreDestroy
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import sitesync.common.EventBatch
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.random.Random
import kotlin.time.toKotlinDuration

@ConfigurationProperties("edge.sync")
data class SyncConfig @ConfigurationInject constructor(
    val enabled: Boolean,
    val batchSize: Int,
    val backoffBase: Duration,
    val backoffCap: Duration,
    val startupDelayMax: Duration,
    val idleInterval: Duration,
    val retention: Duration,
    val pruneEvery: Duration,
    /** The longest `Retry-After` the worker will honour; a longer hint is capped here. */
    val retryAfterMax: Duration,
)

@Serdeable
data class SyncStatus(
    val unsent: Long,
    @field:JsonInclude(JsonInclude.Include.ALWAYS) val lastSuccessfulSync: Instant?,
    val currentBackoffMillis: Long,
    /** When the site certificate expires (SPEC 6.1); null without one. */
    @field:JsonInclude(JsonInclude.Include.ALWAYS) val certificateExpiresAt: Instant? = null,
)

class SyncFailedException(message: String) : RuntimeException(message)

/**
 * Sends the outbox to ingest-api (SPEC 6.1). Each pass takes up to `batch-size` unsent events in
 * siteSeq order, POSTs them as one EventBatch, and marks them sent only on 202. Any failure leaves
 * them unsent and backs off with full jitter. Resending is safe: the cloud dedupes on eventId.
 */
@Singleton
class SyncWorker(
    @param:Client(id = "ingest") private val http: HttpClient,
    private val outbox: OutboxRepository,
    private val config: SyncConfig,
    @Property(name = "edge.site-id") siteId: String,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(SyncWorker::class.java)
    private val path = "/v1/sites/$siteId/events:batch"
    private val backoff = Backoff(config.backoffBase, config.backoffCap)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("sync-worker"))

    @Volatile private var lastSuccessfulSync: Instant? = null
    @Volatile private var currentBackoff: Duration = Duration.ZERO
    private var consecutiveFailures = 0
    private var lastPrune: Instant? = null

    @EventListener
    fun start(@Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (!config.enabled) {
            log.info("Sync worker disabled")
            return
        }
        scope.launch { run() }
    }

    @PreDestroy
    fun stop() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    fun status() = SyncStatus(outbox.countBySentAtIsNull(), lastSuccessfulSync, currentBackoff.toMillis())

    private suspend fun run() {
        // Sites restarting together (after a regional outage, say) shouldn't sync in lockstep.
        val startupDelay = randomDelayUpTo(config.startupDelayMax)
        log.info("Sync worker starting in {}", startupDelay)
        delay(startupDelay.toKotlinDuration())

        while (currentCoroutineContext().isActive) {
            pruneIfDue()
            val sent = try {
                syncOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                consecutiveFailures++
                currentBackoff = backoff.delayAfterFailure(consecutiveFailures, retryAfterOf(e))
                log.warn("Sync failed ({} in a row), retrying in {}: {}", consecutiveFailures, currentBackoff, e.describe())
                delay(currentBackoff.toKotlinDuration())
                continue
            }
            if (consecutiveFailures > 0) log.info("Sync recovered after {} failures", consecutiveFailures)
            consecutiveFailures = 0
            currentBackoff = Duration.ZERO
            // A full batch means more may be waiting: go again straight away to drain the backlog.
            if (sent < config.batchSize) delay(config.idleInterval.toKotlinDuration())
        }
    }

    /** Sends one batch. Returns how many events were sent (0 when the outbox is empty); throws on any failure. */
    internal fun syncOnce(): Int {
        val rows = outbox.findBySentAtIsNullOrderBySiteSeq(Pageable.from(0, config.batchSize))
        if (rows.isEmpty()) return 0

        val batch = EventBatch(UuidV7.generate(clock.instant()), rows.map { it.payload })
        val response = http.toBlocking().exchange(HttpRequest.POST(path, batch), String::class.java)
        if (response.status != HttpStatus.ACCEPTED) {
            throw SyncFailedException("ingest-api answered ${response.status.code}, expected 202")
        }

        val now = clock.instant()
        outbox.markSent(rows.map { it.eventId }, now)
        lastSuccessfulSync = now
        log.debug("Sent batch {} with siteSeq {}..{}", batch.batchId, rows.first().siteSeq, rows.last().siteSeq)
        return rows.size
    }

    /** SPEC 9.5: sent rows are kept for `retention`, then deleted. Unsent rows are never touched. */
    internal fun prune(): Long {
        val deleted = outbox.deleteBySentAtLessThan(clock.instant().minus(config.retention))
        if (deleted > 0) log.info("Pruned {} sent outbox rows older than {}", deleted, config.retention)
        return deleted
    }

    private fun pruneIfDue() {
        val now = clock.instant()
        if (lastPrune?.let { Duration.between(it, now) < config.pruneEvery } == true) return
        lastPrune = now
        try {
            prune()
        } catch (e: Exception) {
            log.warn("Pruning the outbox failed: {}", e.message)
        }
    }

    /** The server's `Retry-After` on a 503 or 429, if it sent a readable one (SPEC 6.1). */
    private fun retryAfterOf(e: Exception): Duration? {
        if (e !is HttpClientResponseException) return null
        if (e.status != HttpStatus.SERVICE_UNAVAILABLE && e.status != HttpStatus.TOO_MANY_REQUESTS) return null
        return parseRetryAfter(e.response.headers.get(HttpHeaders.RETRY_AFTER), clock.instant(), config.retryAfterMax)
    }

    private fun Exception.describe(): String = when (this) {
        is HttpClientResponseException -> "ingest-api answered ${status.code}: ${response.getBody(String::class.java).orElse("")}"
        else -> "${javaClass.simpleName}: $message"
    }
}

/** Uniform in [0, max]. */
fun randomDelayUpTo(max: Duration, random: Random = Random.Default): Duration =
    Duration.ofMillis(random.nextLong(max.toMillis() + 1))

@Controller("/sync")
@ExecuteOn(TaskExecutors.IO)
class SyncStatusController(private val worker: SyncWorker, private val identity: SiteIdentity) {

    /** Unsent count, last successful sync, the current backoff (zero when healthy), and the certificate's expiry. */
    @Get("/status")
    fun status(): SyncStatus = worker.status().copy(certificateExpiresAt = identity.expiresAt())
}
