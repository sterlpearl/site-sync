package sitesync.edge

import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.context.annotation.Property
import io.micronaut.context.event.StartupEvent
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.runtime.event.annotation.EventListener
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
import sitesync.common.Heartbeat
import sitesync.common.SiteId
import java.time.Clock
import java.time.Duration
import kotlin.time.toKotlinDuration

@ConfigurationProperties("edge.heartbeat")
data class HeartbeatConfig @ConfigurationInject constructor(
    val enabled: Boolean,
    val interval: Duration,
)

/**
 * Tells the cloud this site is up, every [HeartbeatConfig.interval], whether or not anything was
 * scanned (SPEC 6.1). It runs apart from the sync loop, so a backlog or a backoff can't delay it.
 * A failed heartbeat is only logged: the next one replaces it, so there's nothing to retry.
 */
@Singleton
class HeartbeatWorker(
    @param:Client(id = "ingest") private val http: HttpClient,
    private val sequences: SiteSequenceRepository,
    private val outbox: OutboxRepository,
    private val config: HeartbeatConfig,
    private val sync: SyncConfig,
    @Property(name = "edge.site-id") siteId: String,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(HeartbeatWorker::class.java)
    private val siteId = SiteId(siteId)
    private val path = "/v1/sites/$siteId/heartbeat"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("heartbeat"))

    @EventListener
    fun start(@Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (!config.enabled) {
            log.info("Heartbeat disabled")
            return
        }
        scope.launch { run() }
    }

    @PreDestroy
    fun stop() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    private suspend fun run() {
        // The same spread as the sync worker, so sites restarting together don't beat in lockstep.
        delay(randomDelayUpTo(sync.startupDelayMax).toKotlinDuration())
        var failing = false
        while (currentCoroutineContext().isActive) {
            try {
                sendOnce()
                if (failing) log.info("Heartbeat recovered")
                failing = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Logged once per outage, not once a minute.
                if (!failing) log.warn("Heartbeat failed, will keep trying every {}: {}", config.interval, e.message)
                failing = true
            }
            delay(config.interval.toKotlinDuration())
        }
    }

    /** Sends one heartbeat; throws on anything but 202. */
    internal fun sendOnce(): Heartbeat {
        val heartbeat = Heartbeat(
            siteId = siteId,
            highestSiteSeq = sequences.nextSeq() - 1,
            unsent = outbox.countBySentAtIsNull(),
            sentAt = clock.instant(),
        )
        val response = http.toBlocking().exchange(HttpRequest.POST(path, heartbeat).bearerAuth(sync.token), String::class.java)
        if (response.status != HttpStatus.ACCEPTED) throw SyncFailedException("ingest-api answered ${response.status.code}, expected 202")
        return heartbeat
    }
}
