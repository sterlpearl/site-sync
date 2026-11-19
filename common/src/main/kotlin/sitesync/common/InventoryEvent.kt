package sitesync.common

import io.micronaut.serde.annotation.Serdeable
import java.time.Instant
import java.util.UUID

@Serdeable
@JvmInline
value class SiteId(val value: String)

@Serdeable
@JvmInline
value class Sku(val value: String)

@Serdeable
enum class EventType {
    /** Adds `quantity` to on-hand. */
    RECEIVED,

    /** Subtracts `quantity` from on-hand. */
    SOLD,

    /** Sets on-hand to `quantity` (a physical cycle count). */
    COUNTED,
}

/**
 * One scan at one site. `eventId` is the dedupe key everywhere.
 * Ordering within a site uses `siteSeq`, never `occurredAt`.
 */
@Serdeable
data class InventoryEvent(
    /** Generated at the edge; UUIDv7 so IDs sort by time. */
    val eventId: UUID,
    val siteId: SiteId,
    /** Per-site, gapless, starts at 1. */
    val siteSeq: Long,
    val sku: Sku,
    val type: EventType,
    /** RECEIVED/SOLD: positive amount; COUNTED: absolute on-hand. */
    val quantity: Int,
    /** Site clock; for display only, never for ordering. */
    val occurredAt: Instant,
    /** The scanner that sent it, for auditing (SPEC 6.1). Null for events from before device keys. */
    val deviceId: String? = null,
    /**
     * W3C trace context of the scan (SPEC 6.7), carried through the outbox to ingest-api. Only for
     * tracing: it never changes how the event is validated, stored, or counted.
     */
    val traceparent: String? = null,
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        /** Versions the cloud accepts. Anything else is rejected at ingest and dead-lettered by the processor. */
        val SUPPORTED_SCHEMA_VERSIONS: Set<Int> = setOf(CURRENT_SCHEMA_VERSION)
    }
}

@Serdeable
data class EventBatch(val batchId: UUID, val events: List<InventoryEvent>)

/** Sent by the edge every minute, whether or not anything was scanned (SPEC 6.1). Never changes on-hand. */
@Serdeable
data class Heartbeat(
    val siteId: SiteId,
    /** The last siteSeq this site has handed out; 0 before its first scan. */
    val highestSiteSeq: Long,
    /** Outbox rows not yet sent. */
    val unsent: Long,
    /** Site clock; for display only. */
    val sentAt: Instant,
    /** Versioned like events. (A default here also keeps the constructor reachable for Serde, given the value class.) */
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        val SUPPORTED_SCHEMA_VERSIONS: Set<Int> = setOf(CURRENT_SCHEMA_VERSION)
    }
}

/** What ingest-api puts on the queue for a heartbeat: the heartbeat plus ingest-api's receive time. */
@Serdeable
data class HeartbeatReceived(val heartbeat: Heartbeat, val receivedAt: Instant)

/** SQS message attribute that tells events and heartbeats apart. A message without it is an event. */
object MessageKind {
    const val ATTRIBUTE = "kind"
    const val EVENT = "event"
    const val HEARTBEAT = "heartbeat"
}
