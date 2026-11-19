package sitesync.edge

import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Post
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import sitesync.common.EventType
import java.net.ServerSocket
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * SPEC 6.1: the sync worker waits at least a 503's or 429's Retry-After, plus jitter. ingest-api is
 * faked by a controller in this same server, which refuses the first three batches.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RetryAfterSyncTest : TestPropertyProvider {

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var fakeIngest: FakeIngest

    override fun getProperties(): Map<String, String> {
        val port = ServerSocket(0).use { it.localPort }
        return mapOf(
            "micronaut.server.port" to "$port",
            "micronaut.http.services.ingest.url" to "http://localhost:$port",
            "fake-ingest.enabled" to "true",
            "edge.sync.enabled" to "true",
            "edge.sync.backoff-base" to "100ms",
            "edge.sync.backoff-cap" to "200ms",
            "edge.sync.startup-delay-max" to "0ms",
            "edge.sync.idle-interval" to "100ms",
        )
    }

    @Test
    fun `waits at least Retry-After plus jitter after a 503 or 429, then sends`() {
        client.toBlocking().exchange(HttpRequest.POST("/scans", ScanRequest("RETRY-1", EventType.RECEIVED, 1)), String::class.java)

        val deadline = System.nanoTime() + 20_000_000_000
        while (fakeIngest.attempts.size < 4 && System.nanoTime() < deadline) Thread.sleep(50)
        assertEquals(4, fakeIngest.attempts.size, "three refusals, then the batch that's accepted")

        val gaps = fakeIngest.attempts.zipWithNext { a, b -> Duration.between(a, b).toMillis() }
        // Retry-After is 1s; the jitter on top is at most the 200ms cap. Allow 400ms for scheduling.
        for (gap in gaps) assertTrue(gap in 1_000..1_600, "gaps between attempts were $gaps ms")
        assertTrue(gaps.distinct().size > 1, "jitter makes the gaps differ: $gaps")
    }
}

/** Stands in for ingest-api: 503, 429, 503 (each with Retry-After: 1), then 202. */
@Singleton
@Requires(property = "fake-ingest.enabled", value = "true")
@Controller("/v1/sites/{siteId}")
class FakeIngest {
    val attempts = CopyOnWriteArrayList<Instant>()

    @Post("/events:batch")
    fun batch(@Body body: String): HttpResponse<String> {
        attempts += Instant.now()
        return when (attempts.size) {
            1, 3 -> HttpResponse.status<String>(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
            2 -> HttpResponse.status<String>(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "1")
            else -> HttpResponse.accepted()
        }
    }
}
