package sitesync.intake

import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import javax.sql.DataSource

/** The pgvector image intake-service's tests use too. */
fun pgvector(): PostgreSQLContainer =
    PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))

fun DataSource.strings(sql: String): List<String> = connection.use { c ->
    c.createStatement().use { s -> s.executeQuery(sql).use { r -> buildList { while (r.next()) add(r.getString(1)) } } }
}

/** M8.7.2's done-when, as M8.1's: a nearest-neighbor query on each SKU's own description returns that SKU first. */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CatalogTest : TestPropertyProvider {
    private val postgres = pgvector()

    @Inject lateinit var embedder: Embedder
    @Inject lateinit var store: CatalogStore
    @Inject lateinit var file: CatalogFile
    @Inject lateinit var seeder: CatalogSeeder
    @Inject lateinit var dataSource: DataSource

    override fun getProperties(): Map<String, String> {
        postgres.start()
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
        )
    }

    @AfterAll
    fun stop() = postgres.stop()

    @Test
    fun `seeds the shared catalog at startup`() {
        val catalog = file.read()
        assertTrue(catalog.size in 190..210, "about 200 SKUs, got ${catalog.size}")
        assertEquals(catalog.sortedBy { it.sku }, store.all())
    }

    @Test
    fun `finds every SKU first from its own description`() {
        val misses = file.read().mapNotNull { item ->
            val first = store.nearest(embedder.embed(item.description), 5).first()
            if (first.sku == item.sku) null else "${item.sku} -> ${first.sku}"
        }
        assertEquals(emptyList<String>(), misses)
    }

    @Test
    fun `returns five candidates, nearest first, with their catalog fields`() {
        val candidates = store.nearest(embedder.embed("nitrile gloves medium"), 5)
        assertEquals(5, candidates.size)
        assertEquals(candidates.map { it.distance }.sorted(), candidates.map { it.distance })
        val first = candidates.first()
        assertEquals(Triple("Nitrile gloves, powder-free, medium", "box", 10), Triple(first.description, first.unit, first.packSize))
    }

    @Test
    fun `seeding again writes nothing, and a changed SKU is written back`() {
        assertEquals(0, seeder.seed())
        val sku = file.read().first().sku
        dataSource.connection.use { c ->
            c.prepareStatement("UPDATE sku_catalog SET description = 'stale' WHERE sku = ?").use { it.setString(1, sku); it.executeUpdate() }
        }
        assertEquals(1, seeder.seed())
        assertEquals(file.read().first(), store.all().single { it.sku == sku })
    }

    @Test
    fun `keeps its tables and pgvector in schema intake_kt`() {
        assertEquals(
            listOf("intake_kt.document", "intake_kt.flyway_schema_history", "intake_kt.line", "intake_kt.sku_catalog"),
            dataSource.strings(
                "SELECT table_schema || '.' || table_name FROM information_schema.tables " +
                    "WHERE table_schema NOT IN ('pg_catalog', 'information_schema') ORDER BY 1",
            ),
        )
        assertEquals(listOf("intake_kt"), dataSource.strings("SELECT extnamespace::regnamespace::text FROM pg_extension WHERE extname = 'vector'"))
    }
}
