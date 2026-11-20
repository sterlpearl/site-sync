package sitesync.processor

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

/**
 * SPEC 7.1: migration V5 creates the read-only `drill_reader` role, but only where `rds_iam`
 * exists (RDS). Roles are cluster-wide, so each test gets its own Postgres.
 */
class DrillReaderMigrationTest {

    private lateinit var postgres: PostgreSQLContainer

    @BeforeEach
    fun start() {
        postgres = PostgreSQLContainer("postgres:16-alpine").also { it.start() }
    }

    @AfterEach
    fun stop() = postgres.stop()

    @Test
    fun `without rds_iam (compose, tests) the migration creates no role`() {
        val url = postgres.jdbcUrl
        migrate(url)
        connect(url).use { assertFalse(roleExists(it, "drill_reader")) }
    }

    @Test
    fun `with rds_iam it creates drill_reader, which can read every table and view but not write`() {
        admin { it.createStatement().execute("CREATE ROLE rds_iam") } // stands in for RDS's role
        val url = postgres.jdbcUrl
        migrate(url)
        connect(url).use {
            assertTrue(roleExists(it, "drill_reader"))
            val granted = it.prepareStatement(
                "SELECT pg_has_role('drill_reader', 'rds_iam', 'MEMBER')",
            ).executeQuery().also { rs -> rs.next() }.getBoolean(1)
            assertTrue(granted, "drill_reader must be a member of rds_iam")
            // Only for this test: IAM tokens don't exist outside RDS, so give it a password.
            it.createStatement().execute("ALTER ROLE drill_reader PASSWORD 'test-only'")
        }

        DriverManager.getConnection(url, "drill_reader", "test-only").use { reader ->
            for (relation in listOf("inventory_event", "inventory_level", "site_sync_state", "v_site_freshness", "alert")) {
                reader.createStatement().executeQuery("SELECT count(*) FROM $relation").use { rs ->
                    assertTrue(rs.next(), "drill_reader can read $relation")
                }
            }
            val denied = assertThrows<SQLException> {
                reader.createStatement().execute("DELETE FROM inventory_event")
            }
            assertEquals("42501", denied.sqlState, "insufficient_privilege")
        }
    }

    private fun admin(block: (Connection) -> Unit) =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use(block)

    private fun connect(url: String) = DriverManager.getConnection(url, postgres.username, postgres.password)

    private fun migrate(url: String) {
        Flyway.configure().dataSource(url, postgres.username, postgres.password)
            .locations("classpath:db/migration").load().migrate()
    }

    private fun roleExists(connection: Connection, role: String) =
        connection.prepareStatement("SELECT 1 FROM pg_roles WHERE rolname = ?").apply { setString(1, role) }
            .executeQuery().next()
}
