package sitesync.intake

import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager
import javax.sql.DataSource

/**
 * pgvector exists once per database. When intake-service started first, it lives in schema intake,
 * and this service must find it there without writing anything to intake (SPEC 6.8, 6.9).
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VectorElsewhereTest : TestPropertyProvider {
    private val postgres = pgvector()

    @Inject lateinit var embedder: Embedder
    @Inject lateinit var store: CatalogStore
    @Inject lateinit var dataSource: DataSource

    override fun getProperties(): Map<String, String> {
        postgres.start()
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { c ->
            c.createStatement().use { it.execute("CREATE SCHEMA intake; CREATE EXTENSION vector SCHEMA intake") }
        }
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
        )
    }

    @AfterAll
    fun stop() = postgres.stop()

    @Test
    fun `migrates, seeds and searches with the extension where it already is`() {
        assertEquals(listOf("intake"), dataSource.strings("SELECT extnamespace::regnamespace::text FROM pg_extension WHERE extname = 'vector'"))
        assertEquals("SKU-75", store.nearest(embedder.embed("Nitrile gloves, powder-free, medium"), 1).single().sku)
        assertEquals(
            listOf("intake_kt.document", "intake_kt.flyway_schema_history", "intake_kt.line", "intake_kt.sku_catalog"),
            dataSource.strings(
                "SELECT table_schema || '.' || table_name FROM information_schema.tables " +
                    "WHERE table_schema NOT IN ('pg_catalog', 'information_schema') ORDER BY 1",
            ),
        )
    }
}
