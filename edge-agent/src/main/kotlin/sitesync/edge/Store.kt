package sitesync.edge

import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.Query
import io.micronaut.data.annotation.TypeDef
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.DataType
import io.micronaut.data.model.Pageable
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository
import io.micronaut.data.repository.GenericRepository
import sitesync.common.InventoryEvent
import java.time.Instant
import java.util.UUID

@MappedEntity("local_inventory")
data class LocalInventory(
    @field:Id val sku: String,
    val onHand: Int,
    val updatedAt: Instant,
)

@MappedEntity("outbox")
data class OutboxRow(
    @field:Id val eventId: UUID,
    val siteSeq: Long,
    @field:TypeDef(type = DataType.JSON) val payload: InventoryEvent,
    val createdAt: Instant,
    val sentAt: Instant? = null,
)

/** A receipt from intake-service, applied as the scan [eventId] (SPEC 6.1, M8). */
@MappedEntity("applied_receipt")
data class AppliedReceipt(
    @field:Id val receiptId: UUID,
    val eventId: UUID,
    val appliedAt: Instant,
)

@MappedEntity("site_sequence")
data class SiteSequence(@field:Id val id: Int, val nextSeq: Long)

@JdbcRepository(dialect = Dialect.SQLITE)
interface LocalInventoryRepository : CrudRepository<LocalInventory, String> {
    fun findBySku(sku: String): LocalInventory?

    fun findAllOrderBySku(): List<LocalInventory>
}

@JdbcRepository(dialect = Dialect.SQLITE)
interface OutboxRepository : CrudRepository<OutboxRow, UUID> {
    fun findByEventId(eventId: UUID): OutboxRow?

    fun findAllOrderBySiteSeq(): List<OutboxRow>

    /** The oldest unsent events, by siteSeq; the page size is the sync batch size. */
    fun findBySentAtIsNullOrderBySiteSeq(page: Pageable): List<OutboxRow>

    fun countBySentAtIsNull(): Long

    @Query("UPDATE outbox SET sent_at = :sentAt WHERE event_id IN (:eventIds)")
    fun markSent(eventIds: Collection<UUID>, sentAt: Instant): Long

    /** Unsent rows have a null sent_at, so they're never deleted. */
    fun deleteBySentAtLessThan(cutoff: Instant): Long
}

@JdbcRepository(dialect = Dialect.SQLITE)
interface AppliedReceiptRepository : CrudRepository<AppliedReceipt, UUID>

@JdbcRepository(dialect = Dialect.SQLITE)
interface SiteSequenceRepository : GenericRepository<SiteSequence, Int> {
    /** Takes the row lock; concurrent scans wait here until this transaction ends. */
    @Query("UPDATE site_sequence SET next_seq = next_seq + 1 WHERE id = 1")
    fun increment(): Long

    @Query("SELECT next_seq FROM site_sequence WHERE id = 1")
    fun nextSeq(): Long
}
