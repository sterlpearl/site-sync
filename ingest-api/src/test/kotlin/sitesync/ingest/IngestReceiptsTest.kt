package sitesync.ingest

import com.sun.net.httpserver.HttpServer
import io.micronaut.context.ApplicationContext
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * SPEC 6.2 and M8.4's done-when (b): ingest-api forwards a site's receipt routes to intake-service
 * with the authenticated site in `X-Site-Id`, drops any `X-Site-Id` the client sent, and refuses
 * another site's receipts. intake-service is stood in for by a local HTTP server that records
 * what it was sent.
 */
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IngestReceiptsTest : TestPropertyProvider {

    /** What intake-service received: method, path with query, and every X-Site-Id value. */
    data class Seen(val method: String, val path: String, val siteIds: List<String>)

    private val seen = CopyOnWriteArrayList<Seen>()
    @Volatile private var delayMillis = 0L
    @Volatile private var status = 200

    private val intake = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            seen += Seen(exchange.requestMethod, exchange.requestURI.toString(), exchange.requestHeaders["X-Site-Id"].orEmpty())
            Thread.sleep(delayMillis)
            val body = if (exchange.requestMethod == "GET" && status == 200) """{"receipts":[]}""".toByteArray() else ByteArray(0)
            if (body.isNotEmpty()) exchange.responseHeaders.add("content-type", "application/json")
            exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        executor = java.util.concurrent.Executors.newCachedThreadPool()
        start()
    }

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    override fun getProperties(): Map<String, String> = mapOf(
        "ingest.intake.url" to "http://127.0.0.1:${intake.address.port}",
        "ingest.intake.timeout" to "500ms",
    )

    @AfterAll
    fun stop() = intake.stop(0)

    @BeforeEach
    fun reset() {
        seen.clear()
        delayMillis = 0
        status = 200
    }

    @Test
    fun `forwards a pull with the authenticated site, dropping the client's X-Site-Id`() {
        val response = send(HttpRequest.GET<Any>("/v1/sites/site-a/receipts?limit=10").header("X-Site-Id", "site-b"), "site-a")
        assertEquals(HttpStatus.OK, response.status)
        assertEquals("""{"receipts":[]}""", response.body())
        assertEquals(listOf(Seen("GET", "/internal/sites/site-a/receipts?limit=10", listOf("site-a"))), seen.toList())
    }

    @Test
    fun `forwards an ack and passes intake-service's answer back`() {
        status = 204
        val id = UUID.randomUUID()
        val response = send(HttpRequest.POST("/v1/sites/site-a/receipts/$id:ack", "").header("X-Site-Id", "site-b"), "site-a")
        assertEquals(HttpStatus.NO_CONTENT, response.status)
        assertEquals(listOf(Seen("POST", "/internal/sites/site-a/receipts/$id:ack", listOf("site-a"))), seen.toList())

        status = 404
        val unknown = assertThrows<HttpClientResponseException> { send(HttpRequest.POST("/v1/sites/site-a/receipts/$id:ack", ""), "site-a") }
        assertEquals(HttpStatus.NOT_FOUND, unknown.status)
    }

    @Test
    fun `refuses another site's receipts, without calling intake-service`() {
        for (request in listOf(HttpRequest.GET<Any>("/v1/sites/site-b/receipts"), HttpRequest.POST("/v1/sites/site-b/receipts/${UUID.randomUUID()}:ack", ""))) {
            val e = assertThrows<HttpClientResponseException> { send(request.header("X-Site-Id", "site-b"), "site-a") }
            assertEquals(HttpStatus.FORBIDDEN, e.status)
        }
        assertEquals(emptyList<Seen>(), seen.toList())
    }

    @Test
    fun `needs a site certificate`() {
        val e = assertThrows<HttpClientResponseException> { client.toBlocking().exchange(HttpRequest.GET<Any>("/v1/sites/site-a/receipts"), String::class.java) }
        assertEquals(HttpStatus.UNAUTHORIZED, e.status)
        assertEquals(emptyList<Seen>(), seen.toList())
    }

    @Test
    fun `answers 503 with Retry-After when intake-service is slow or failing`() {
        delayMillis = 1_500
        val slow = assertThrows<HttpClientResponseException> { send(HttpRequest.GET<Any>("/v1/sites/site-a/receipts"), "site-a") }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, slow.status)
        assertEquals("10", slow.response.headers.get("Retry-After"))

        delayMillis = 0
        status = 500
        val failing = assertThrows<HttpClientResponseException> { send(HttpRequest.GET<Any>("/v1/sites/site-a/receipts"), "site-a") }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failing.status)
    }

    @Test
    fun `the routes are 404 when intake isn't configured`() {
        ApplicationContext.run(EmbeddedServer::class.java, mapOf("ingest.intake.url" to "")).use { server ->
            server.applicationContext.createBean(HttpClient::class.java, server.url).use { other ->
                val request = HttpRequest.GET<Any>("/v1/sites/site-a/receipts")
                TestSites.albHeaders("site-a").forEach { (name, value) -> request.header(name, value) }
                val e = assertThrows<HttpClientResponseException> { other.toBlocking().exchange(request, String::class.java) }
                assertEquals(HttpStatus.NOT_FOUND, e.status)
            }
        }
    }

    /** Presents [site]'s certificate, as the load balancer forwards it (TestSites). */
    private fun send(request: io.micronaut.http.MutableHttpRequest<*>, site: String): HttpResponse<String> {
        TestSites.albHeaders(site).forEach { (name, value) -> request.header(name, value) }
        return client.toBlocking().exchange(request, String::class.java)
    }
}
