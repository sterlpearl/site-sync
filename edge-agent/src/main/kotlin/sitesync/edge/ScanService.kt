package sitesync.edge

import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Property
import io.micronaut.transaction.annotation.Transactional
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import jakarta.inject.Singleton
import sitesync.common.EventType
import sitesync.common.InventoryEvent
import sitesync.common.SiteId
import sitesync.common.Sku
import java.time.Clock

@Factory
class ClockFactory {
    @Singleton
    fun clock(): Clock = Clock.systemUTC()
}

@Singleton
open class ScanService(
    @Property(name = "edge.site-id") siteId: String,
    private val sequences: SiteSequenceRepository,
    private val inventory: LocalInventoryRepository,
    private val outbox: OutboxRepository,
    private val clock: Clock,
) {
    private val siteId = SiteId(siteId)

    /**
     * Records one scan in a single local transaction: assigns the next siteSeq, updates
     * local on-hand, and writes the event to the outbox. If any step fails, none happen,
     * so the sequence stays gapless and no event is lost or recorded twice.
     */
    @Transactional
    open fun scan(sku: Sku, type: EventType, quantity: Int, deviceId: String? = null): InventoryEvent {
        require(quantity >= 0) { "quantity must be >= 0" }

        // Lock the sequence row first. Everything below runs one scan at a time, in siteSeq order.
        sequences.increment()
        val siteSeq = sequences.nextSeq() - 1
        val now = clock.instant()
        val event = InventoryEvent(
            eventId = UuidV7.generate(now),
            siteId = siteId,
            siteSeq = siteSeq,
            sku = sku,
            type = type,
            quantity = quantity,
            occurredAt = now,
            deviceId = deviceId,
            traceparent = currentTraceparent(),
        )

        val current = inventory.findBySku(sku.value)
        val updated = LocalInventory(sku.value, applyScan(current?.onHand ?: 0, type, quantity), now)
        if (current == null) inventory.save(updated) else inventory.update(updated)

        outbox.save(OutboxRow(event.eventId, siteSeq, event, createdAt = now))
        return event
    }
}

/**
 * The current span's W3C `traceparent` (SPEC 6.7): inside `POST /scans`, the request's server span.
 * Null when there's no valid span, e.g. when called outside a traced request.
 */
fun currentTraceparent(): String? {
    if (!Span.current().spanContext.isValid) return null
    val carrier = mutableMapOf<String, String>()
    W3CTraceContextPropagator.getInstance().inject(Context.current(), carrier) { map, key, value -> map!![key] = value }
    return carrier["traceparent"]
}

/** SPEC section 5: RECEIVED adds, SOLD subtracts (on-hand may go negative), COUNTED sets. */
fun applyScan(onHand: Int, type: EventType, quantity: Int): Int = when (type) {
    EventType.RECEIVED -> onHand + quantity
    EventType.SOLD -> onHand - quantity
    EventType.COUNTED -> quantity
}
