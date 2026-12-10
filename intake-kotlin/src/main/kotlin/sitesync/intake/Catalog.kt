package sitesync.intake

import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper
import io.micronaut.serde.annotation.Serdeable
import jakarta.inject.Singleton
import java.sql.Types
import javax.sql.DataSource

/** A catalog SKU, as `intake-service/seed/catalog.json` lists it (SPEC 6.8). */
@Serdeable
data class CatalogItem(
    val sku: String,
    val description: String,
    val unit: String,
    /** Units per supplier case, when the supplier sells it by the case. */
    val packSize: Int?,
) {
    init {
        require(sku.isNotBlank() && description.isNotBlank() && unit.isNotBlank()) { "a catalog item needs a sku, description and unit: $this" }
        require(packSize == null || packSize > 0) { "pack size must be above 0: $this" }
    }
}

/** A catalog item near a line's embedding. */
@Serdeable
data class Candidate(
    val sku: String,
    val description: String,
    val unit: String,
    val packSize: Int?,
    /** Cosine distance: 0 is identical, 2 is opposite. */
    val distance: Double,
)

/** The seed shared with intake-service (SPEC 6.9), copied onto the classpath by the build. */
@Singleton
class CatalogFile(private val json: JsonMapper) {
    fun read(): List<CatalogItem> {
        val bytes = requireNotNull(javaClass.getResourceAsStream(RESOURCE)) { "$RESOURCE is missing" }.use { it.readBytes() }
        val items: List<CatalogItem> = requireNotNull(json.readValue(bytes, Argument.listOf(CatalogItem::class.java))) { "$RESOURCE is empty" }
        require(items.isNotEmpty()) { "the catalog is empty" }
        require(items.map { it.sku }.toSet().size == items.size) { "duplicate sku in the catalog" }
        require(items.map { it.description }.toSet().size == items.size) { "duplicate description in the catalog" }
        return items
    }

    companion object {
        const val RESOURCE = "/contract/seed/catalog.json"
    }
}

/** Table sku_catalog in schema intake_kt. */
@Singleton
class CatalogStore(private val dataSource: DataSource) {

    /** Every SKU in the table, as stored. */
    fun all(): List<CatalogItem> = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT sku, description, unit, pack_size FROM sku_catalog ORDER BY sku").use { statement ->
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(CatalogItem(rows.getString(1), rows.getString(2), rows.getString(3), rows.getObject(4) as Int?))
                    }
                }
            }
        }
    }

    /** Inserts or updates each item with its embedding, in one transaction. */
    fun upsert(items: List<Pair<CatalogItem, FloatArray>>) {
        if (items.isEmpty()) return
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.prepareStatement(
                    """
                    INSERT INTO sku_catalog (sku, description, unit, pack_size, embedding)
                    VALUES (?, ?, ?, ?, ?::vector)
                    ON CONFLICT (sku) DO UPDATE SET description = EXCLUDED.description, unit = EXCLUDED.unit,
                      pack_size = EXCLUDED.pack_size, embedding = EXCLUDED.embedding
                    """.trimIndent(),
                ).use { statement ->
                    for ((item, embedding) in items) {
                        statement.setString(1, item.sku)
                        statement.setString(2, item.description)
                        statement.setString(3, item.unit)
                        if (item.packSize == null) statement.setNull(4, Types.INTEGER) else statement.setInt(4, item.packSize)
                        statement.setString(5, embedding.toVector())
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                connection.commit()
            } catch (e: Exception) {
                connection.rollback()
                throw e
            }
        }
    }

    /** The `limit` items nearest the embedding, nearest first (SPEC 6.8 uses the top 5). */
    fun nearest(embedding: FloatArray, limit: Int = 5): List<Candidate> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT sku, description, unit, pack_size, embedding <=> ?::vector AS distance
            FROM sku_catalog ORDER BY distance, sku LIMIT ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, embedding.toVector())
            statement.setInt(2, limit)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(Candidate(rows.getString(1), rows.getString(2), rows.getString(3), rows.getObject(4) as Int?, rows.getDouble(5)))
                    }
                }
            }
        }
    }
}
