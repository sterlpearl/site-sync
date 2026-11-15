package sitesync.edge

import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.Query
import io.micronaut.data.annotation.TypeDef
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.DataType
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

@MappedEntity("site_sequence")
data class SiteSequence(@field:Id val id: Int, val nextSeq: Long)

@JdbcRepository(dialect = Dialect.H2)
interface LocalInventoryRepository : CrudRepository<LocalInventory, String> {
    fun findBySku(sku: String): LocalInventory?

    fun findAllOrderBySku(): List<LocalInventory>
}

@JdbcRepository(dialect = Dialect.H2)
interface OutboxRepository : CrudRepository<OutboxRow, UUID> {
    fun findByEventId(eventId: UUID): OutboxRow?

    fun findAllOrderBySiteSeq(): List<OutboxRow>
}

@JdbcRepository(dialect = Dialect.H2)
interface SiteSequenceRepository : GenericRepository<SiteSequence, Int> {
    /** Takes the row lock; concurrent scans wait here until this transaction ends. */
    @Query("UPDATE site_sequence SET next_seq = next_seq + 1 WHERE id = 1")
    fun increment(): Long

    @Query("SELECT next_seq FROM site_sequence WHERE id = 1")
    fun nextSeq(): Long
}
