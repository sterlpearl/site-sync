package sitesync.edge

import io.micronaut.json.JsonMapper
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import sitesync.common.InventoryEvent
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.HttpClient as PlainHttpClient

/** SPEC 6.7: a scan's trace starts at `POST /scans`, and the event carries that span's context. */
@MicronautTest(transactional = false)
class ScanTracingTest {

    @Inject
    lateinit var server: EmbeddedServer

    @Inject
    lateinit var outbox: OutboxRepository

    @Inject
    lateinit var spans: InMemorySpanExporter

    @Inject
    lateinit var json: JsonMapper

    @Inject
    lateinit var scans: ScanService

    // A plain JDK client, so no client span or traceparent header comes from the test.
    private val plain = PlainHttpClient.newHttpClient()

    @Test
    fun `the event's traceparent is the POST scans server span, and it waits in the outbox`() {
        val request = HttpRequest.newBuilder(server.uri.resolve("/scans"))
            .header("Authorization", "Bearer ${TestDeviceKey.SCANNER_1_KEY}")
            .header("Content-Type", "application/json")
            .POST(BodyPublishers.ofString("""{"sku":"TRACE-1","type":"RECEIVED","quantity":1}"""))
            .build()
        val response = plain.send(request, BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body())
        val event = json.readValue(response.body(), InventoryEvent::class.java)!!

        val traceparent = outbox.findByEventId(event.eventId)!!.payload.traceparent!!
        val (_, traceId, spanId) = traceparent.split("-")
        val server = awaitSpan { it.kind == SpanKind.SERVER && it.spanId == spanId }
        assertEquals(traceId, server.traceId)
        assertFalse(server.parentSpanContext.isValid, "the scan request is the trace's root")
    }

    @Test
    fun `a scan outside a traced request has no traceparent`() {
        val event = scans.scan(sitesync.common.Sku("TRACE-2"), sitesync.common.EventType.RECEIVED, 1)
        assertEquals(null, outbox.findByEventId(event.eventId)!!.payload.traceparent)
    }

    // The server span ends after the response is written, so it can arrive a moment later.
    private fun awaitSpan(match: (io.opentelemetry.sdk.trace.data.SpanData) -> Boolean): io.opentelemetry.sdk.trace.data.SpanData {
        val deadline = System.nanoTime() + 5_000_000_000
        while (System.nanoTime() < deadline) {
            spans.finishedSpanItems.firstOrNull(match)?.let { return it }
            Thread.sleep(20)
        }
        error("no matching span among ${spans.finishedSpanItems.map { "${it.kind} ${it.name} ${it.spanId}" }}")
    }
}
