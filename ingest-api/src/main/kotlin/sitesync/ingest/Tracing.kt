package sitesync.ingest

import io.micronaut.context.annotation.Property
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.TextMapGetter
import jakarta.inject.Singleton
import sitesync.common.InventoryEvent

/**
 * SPEC 6.7: a `PRODUCER` span per event. Its parent is the scan (the event's `traceparent`), and it
 * links to the batch request that carried the event. Its own context is what goes on the message.
 */
@Singleton
class IngestTracing(openTelemetry: OpenTelemetry, @param:Property(name = "ingest.queue-name") private val queueName: String) {
    private val tracer: Tracer = openTelemetry.getTracer("sitesync.ingest-api")

    /** Started now; the caller ends it once SQS has answered. */
    fun startPublish(event: InventoryEvent): Span {
        val batchRequest = Span.current().spanContext
        val builder = tracer.spanBuilder("$queueName publish")
            .setSpanKind(SpanKind.PRODUCER)
            .setParent(parent(event.traceparent))
            .setAttribute(MESSAGING_SYSTEM, "aws_sqs")
            .setAttribute(DESTINATION, queueName)
            .setAttribute("site.id", event.siteId.value)
            .setAttribute("event.id", event.eventId.toString())
            .setAttribute("site.seq", event.siteSeq)
        if (batchRequest.isValid) builder.addLink(batchRequest)
        return builder.startSpan()
    }

    companion object {
        const val TRACEPARENT = "traceparent"
        private val MESSAGING_SYSTEM = AttributeKey.stringKey("messaging.system")
        private val DESTINATION = AttributeKey.stringKey("messaging.destination.name")

        /** The `traceparent` for [span], for the message attribute. */
        fun traceparent(span: Span): String? {
            val carrier = mutableMapOf<String, String>()
            W3CTraceContextPropagator.getInstance().inject(Context.root().with(span), carrier) { map, key, value -> map!![key] = value }
            return carrier[TRACEPARENT]
        }

        /** The trace a `traceparent` continues; a missing or malformed one starts a new trace. */
        fun parent(traceparent: String?): Context =
            if (traceparent == null) Context.root()
            else W3CTraceContextPropagator.getInstance().extract(Context.root(), traceparent, SingleValue)
    }

    private object SingleValue : TextMapGetter<String> {
        override fun keys(carrier: String): Iterable<String> = listOf(TRACEPARENT)
        override fun get(carrier: String?, key: String): String? = if (key == TRACEPARENT) carrier else null
    }
}
