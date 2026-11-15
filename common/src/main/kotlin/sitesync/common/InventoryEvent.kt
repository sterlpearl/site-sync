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
