package sitesync.ingest

import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Header
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.json.JsonMapper
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.serde.annotation.Serdeable
import sitesync.common.EventBatch
import sitesync.common.Heartbeat
import sitesync.common.HeartbeatReceived
import sitesync.common.InventoryEvent
import sitesync.common.SiteId
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Serdeable
data class BatchAccepted(val batchId: UUID, val accepted: Int)

@Serdeable
data class BatchRejected(val message: String, val errors: List<String>)

/**
 * Authenticated batch ingest. Stateless: validates, publishes to SQS, and keeps nothing.
 *
 * Checks run in this order, and the first failure decides the response:
 * 401 no valid token or certificate (SiteAuthenticator), 403 credentials for another site, 400 unreadable body,
 * 403 an event for another site, 400 invalid batch, 429 over the site's rate limit,
 * 503 SQS unavailable, else 202.
 */
@Controller("/v1/sites/{siteId}")
@ExecuteOn(TaskExecutors.BLOCKING)
class IngestController(
    private val auth: SiteAuthenticator,
    private val publisher: EventPublisher,
    private val limiter: SiteRateLimiter,
    private val json: JsonMapper,
    @param:Property(name = "ingest.retry-after") private val retryAfter: Duration,
) {
    // The body is taken raw so the site is authenticated before anything parses it.
    @Post("/events:batch")
    fun ingest(
        request: HttpRequest<*>,
        @PathVariable siteId: String,
        @Header(HttpHeaders.AUTHORIZATION) authorization: String?,
        @Body body: String,
    ): HttpResponse<*> {
        val site = SiteId(siteId)
        val tokenSite = auth.siteFor(request, authorization)
            ?: return HttpResponse.unauthorized<Any>().header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        if (tokenSite != site) return forbidden("credentials are not valid for site $siteId")

        val batch = try {
            json.readValue(body, EventBatch::class.java) ?: return rejected(listOf("body is empty"))
        } catch (e: Exception) {
            return rejected(listOf("body is not a valid EventBatch: ${e.message}"))
        }

        val foreign = batch.events.withIndex().filter { it.value.siteId != site }
        if (foreign.isNotEmpty()) {
            return forbidden("events for another site: " + foreign.joinToString { "events[${it.index}].siteId=${it.value.siteId.value}" })
        }

        val errors = validate(batch)
        if (errors.isNotEmpty()) return rejected(errors)
        limiter.tryAcquire(site, batch.events.size)?.let { return tooManyRequests(it) }

        return try {
            publisher.publish(batch)
            HttpResponse.accepted<BatchAccepted>().body(BatchAccepted(batch.batchId, batch.events.size))
        } catch (e: PublishFailedException) {
            unavailable("queue unavailable, retry the whole batch", e)
        }
    }

    /** SPEC 6.2: same auth as batches; publishes one `kind=heartbeat` message stamped with this server's clock. */
    @Post("/heartbeat")
    fun heartbeat(
        request: HttpRequest<*>,
        @PathVariable siteId: String,
        @Header(HttpHeaders.AUTHORIZATION) authorization: String?,
        @Body body: String,
    ): HttpResponse<*> {
        val site = SiteId(siteId)
        val tokenSite = auth.siteFor(request, authorization)
            ?: return HttpResponse.unauthorized<Any>().header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        if (tokenSite != site) return forbidden("credentials are not valid for site $siteId")

        val heartbeat = try {
            json.readValue(body, Heartbeat::class.java) ?: return rejected(listOf("body is empty"), "invalid heartbeat")
        } catch (e: Exception) {
            return rejected(listOf("body is not a valid Heartbeat: ${e.message}"), "invalid heartbeat")
        }
        if (heartbeat.siteId != site) return forbidden("heartbeat for another site: siteId=${heartbeat.siteId.value}")

        val errors = validate(heartbeat)
        if (errors.isNotEmpty()) return rejected(errors, "invalid heartbeat")
        limiter.tryAcquire(site, 1)?.let { return tooManyRequests(it) }

        return try {
            publisher.publish(HeartbeatReceived(heartbeat, Instant.now()))
            HttpResponse.accepted<Any>()
        } catch (e: PublishFailedException) {
            unavailable("queue unavailable, retry later", e)
        }
    }

    /** SPEC 6.2: a 503 tells the edge how long to wait (it adds its own jitter on top). */
    private fun unavailable(message: String, e: PublishFailedException): HttpResponse<BatchRejected> =
        HttpResponse.status<BatchRejected>(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.RETRY_AFTER, retryAfter.toSeconds().toString())
            .body(BatchRejected(message, listOf(e.message.orEmpty())))

    /** SPEC 6.2: Retry-After in whole seconds, rounded up, so a client that waits it gets through. */
    private fun tooManyRequests(wait: Duration): HttpResponse<BatchRejected> {
        val seconds = (wait.toMillis() + 999) / 1000
        return HttpResponse.status<BatchRejected>(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, seconds.toString())
            .body(BatchRejected("rate limit exceeded", listOf("this site is over its rate limit; retry in ${seconds}s")))
    }

    private fun forbidden(reason: String): HttpResponse<BatchRejected> =
        HttpResponse.status<BatchRejected>(HttpStatus.FORBIDDEN).body(BatchRejected("forbidden", listOf(reason)))

    private fun rejected(errors: List<String>, message: String = "invalid batch"): HttpResponse<BatchRejected> =
        HttpResponse.badRequest(BatchRejected(message, errors))
}

const val MAX_BATCH_EVENTS = 500

/** SPEC 6.2: 1-500 events, known schemaVersion, quantity >= 0. Returns every problem found. */
fun validate(batch: EventBatch): List<String> = buildList {
    if (batch.events.size !in 1..MAX_BATCH_EVENTS) {
        add("events: must contain 1-$MAX_BATCH_EVENTS events, got ${batch.events.size}")
    }
    batch.events.forEachIndexed { i, event ->
        if (event.schemaVersion !in InventoryEvent.SUPPORTED_SCHEMA_VERSIONS) {
            add("events[$i].schemaVersion: unsupported version ${event.schemaVersion}, supported ${InventoryEvent.SUPPORTED_SCHEMA_VERSIONS}")
        }
        if (event.quantity < 0) add("events[$i].quantity: must be >= 0, got ${event.quantity}")
    }
}

/** SPEC 6.2: known schemaVersion; counts can't be negative. */
fun validate(heartbeat: Heartbeat): List<String> = buildList {
    if (heartbeat.schemaVersion !in Heartbeat.SUPPORTED_SCHEMA_VERSIONS) {
        add("schemaVersion: unsupported version ${heartbeat.schemaVersion}, supported ${Heartbeat.SUPPORTED_SCHEMA_VERSIONS}")
    }
    if (heartbeat.highestSiteSeq < 0) add("highestSiteSeq: must be >= 0, got ${heartbeat.highestSiteSeq}")
    if (heartbeat.unsent < 0) add("unsent: must be >= 0, got ${heartbeat.unsent}")
}
