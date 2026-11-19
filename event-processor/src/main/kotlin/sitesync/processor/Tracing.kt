package sitesync.processor

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.TextMapGetter
import jakarta.inject.Singleton
import sitesync.common.InventoryEvent
import software.amazon.awssdk.services.sqs.model.Message

/**
 * SPEC 6.7: a `CONSUMER` span per event message, continuing the trace in its `traceparent`
 * attribute, and a child span around the Postgres transaction.
 */
@Singleton
class ProcessorTracing(openTelemetry: OpenTelemetry, private val config: ProcessorConfig) {
    private val tracer: Tracer = openTelemetry.getTracer("sitesync.event-processor")

    /** Runs [block] inside the message's consumer span; a false result or an exception marks it as an error. */
    fun <T> consume(message: Message, block: (Span) -> T): T {
        val traceparent = message.messageAttributes()[TRACEPARENT]?.stringValue()
        val span = tracer.spanBuilder("${config.queueName} process")
            .setSpanKind(SpanKind.CONSUMER)
            .setParent(parent(traceparent))
            .setAttribute(MESSAGING_SYSTEM, "aws_sqs")
            .setAttribute(DESTINATION, config.queueName)
            .setAttribute(MESSAGE_ID, message.messageId())
            .startSpan()
        return span.runIn { block(span) }
    }

    /** The child span around [EventStore.apply]. */
    fun <T> apply(event: InventoryEvent, block: () -> T): T {
        val span = tracer.spanBuilder("postgres apply")
            .setSpanKind(SpanKind.CLIENT)
            .setAttribute(DB_SYSTEM, "postgresql")
            .startSpan()
        event.tag(span)
        return span.runIn(block)
    }

    private fun <T> Span.runIn(block: () -> T): T = try {
        makeCurrent().use { block() }.also { if (it == false) setStatus(StatusCode.ERROR) }
    } catch (e: Exception) {
        recordException(e)
        setStatus(StatusCode.ERROR)
        throw e
    } finally {
        end()
    }

    companion object {
        const val TRACEPARENT = "traceparent"
        private val MESSAGING_SYSTEM = AttributeKey.stringKey("messaging.system")
        private val DESTINATION = AttributeKey.stringKey("messaging.destination.name")
        private val MESSAGE_ID = AttributeKey.stringKey("messaging.message.id")
        private val DB_SYSTEM = AttributeKey.stringKey("db.system")

        /** The trace a `traceparent` continues; a missing or malformed one starts a new trace. */
        fun parent(traceparent: String?): Context =
            if (traceparent == null) Context.root()
            else W3CTraceContextPropagator.getInstance().extract(Context.root(), traceparent, SingleValue)

        fun InventoryEvent.tag(span: Span) {
            span.setAttribute("site.id", siteId.value)
            span.setAttribute("event.id", eventId.toString())
            span.setAttribute("site.seq", siteSeq)
        }
    }

    private object SingleValue : TextMapGetter<String> {
        override fun keys(carrier: String): Iterable<String> = listOf(TRACEPARENT)
        override fun get(carrier: String?, key: String): String? = if (key == TRACEPARENT) carrier else null
    }
}
