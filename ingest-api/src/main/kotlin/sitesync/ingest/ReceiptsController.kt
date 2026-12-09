package sitesync.ingest

import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory
import sitesync.common.SiteId
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest as JdkRequest
import java.net.http.HttpResponse as JdkResponse
import java.time.Duration
import java.util.UUID

/** intake-service's answer, passed back to the site as is. */
data class Forwarded(val status: Int, val body: String, val contentType: String?)

class IntakeUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Calls intake-service's site API (SPEC 6.8) with the authenticated site in `X-Site-Id`. Each
 * request is built here from scratch, so no header the site sent, `X-Site-Id` included, reaches
 * intake-service (SPEC 9.15).
 */
@Singleton
class IntakeForwarder(
    @param:Property(name = "ingest.intake.url") url: String,
    @param:Property(name = "ingest.intake.timeout") private val timeout: Duration,
) {
    /** Null when `INTAKE_URL` isn't set: the stack runs without intake-service, and the routes are 404. */
    val baseUrl: String? = url.trim().trimEnd('/').ifEmpty { null }
    private val client = HttpClient.newBuilder().connectTimeout(timeout).build()

    fun forward(site: SiteId, method: String, path: String): Forwarded {
        val base = requireNotNull(baseUrl) { "ingest.intake.url is not set" }
        val request = JdkRequest.newBuilder(URI.create(base + path))
            .timeout(timeout)
            .header(SITE_HEADER, site.value)
            .method(method, JdkRequest.BodyPublishers.noBody())
            .build()
        val response = try {
            client.send(request, JdkResponse.BodyHandlers.ofString())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IntakeUnavailableException("interrupted", e)
        } catch (e: Exception) {
            throw IntakeUnavailableException("intake-service didn't answer within $timeout: ${e.javaClass.simpleName} ${e.message.orEmpty()}", e)
        }
        if (response.statusCode() >= 500) throw IntakeUnavailableException("intake-service answered ${response.statusCode()}")
        return Forwarded(response.statusCode(), response.body(), response.headers().firstValue("content-type").orElse(null))
    }

    companion object {
        const val SITE_HEADER = "X-Site-Id"
    }
}

/**
 * The receipt routes (SPEC 6.2, M8): a site pulls its READY receipts and acks them. ingest-api
 * authenticates the site as for batches and forwards to intake-service; it keeps nothing (9.15).
 *
 * 404 when intake isn't configured, 401 no valid certificate, 403 another site's receipts,
 * 429 over the site's rate limit (each costs 1), 503 intake-service failed or was slow, else
 * intake-service's own answer.
 */
@Controller("/v1/sites/{siteId}/receipts")
@ExecuteOn(TaskExecutors.BLOCKING)
class ReceiptsController(
    private val auth: SiteAuthenticator,
    private val limiter: SiteRateLimiter,
    private val intake: IntakeForwarder,
    @param:Property(name = "ingest.retry-after") private val retryAfter: Duration,
) {
    private val log = LoggerFactory.getLogger(ReceiptsController::class.java)

    @Get
    fun list(request: HttpRequest<*>, @PathVariable siteId: String, @QueryValue limit: String?): HttpResponse<*> {
        val query = limit?.let { "?limit=" + URLEncoder.encode(it, Charsets.UTF_8) }.orEmpty()
        return forward(request, siteId) { site -> intake.forward(site, "GET", "/internal/sites/${site.value}/receipts$query") }
    }

    @Post("/{receiptId}:ack")
    fun ack(request: HttpRequest<*>, @PathVariable siteId: String, @PathVariable receiptId: String): HttpResponse<*> {
        // Only a UUID goes into intake-service's path.
        val id = runCatching { UUID.fromString(receiptId) }.getOrNull() ?: return HttpResponse.notFound<Any>()
        return forward(request, siteId) { site -> intake.forward(site, "POST", "/internal/sites/${site.value}/receipts/$id:ack") }
    }

    private fun forward(request: HttpRequest<*>, siteId: String, call: (SiteId) -> Forwarded): HttpResponse<*> {
        if (intake.baseUrl == null) return HttpResponse.notFound<Any>()
        val site = SiteId(siteId)
        val authenticated = auth.siteFor(request) ?: return HttpResponse.unauthorized<Any>()
        if (authenticated != site) {
            return HttpResponse.status<BatchRejected>(HttpStatus.FORBIDDEN)
                .body(BatchRejected("forbidden", listOf("credentials are not valid for site $siteId")))
        }
        limiter.tryAcquire(site, 1)?.let { wait ->
            return HttpResponse.status<BatchRejected>(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, ((wait.toMillis() + 999) / 1000).toString())
                .body(BatchRejected("rate limit exceeded", listOf("this site is over its rate limit")))
        }
        val answer = try {
            call(site)
        } catch (e: IntakeUnavailableException) {
            log.warn("Receipts for {}: {}", site.value, e.message)
            return HttpResponse.status<BatchRejected>(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, retryAfter.toSeconds().toString())
                .body(BatchRejected("intake unavailable, retry later", listOf(e.message.orEmpty())))
        }
        val response = HttpResponse.status<String>(HttpStatus.valueOf(answer.status))
        if (answer.body.isNotEmpty()) {
            response.body(answer.body).contentType(answer.contentType ?: MediaType.APPLICATION_JSON)
        }
        return response
    }
}
