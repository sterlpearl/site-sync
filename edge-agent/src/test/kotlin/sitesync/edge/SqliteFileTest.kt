package sitesync.edge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Path

class SqliteFileTest {
    @Test
    fun `finds the file in a sqlite url and drops the options`() {
        assertEquals(Path.of("/data/edge.db"), sqliteFile("jdbc:sqlite:/data/edge.db?journal_mode=WAL&synchronous=FULL"))
        assertEquals(Path.of("./data/edge.db"), sqliteFile("jdbc:sqlite:file:./data/edge.db"))
    }

    @Test
    fun `ignores other databases and in-memory sqlite`() {
        assertNull(sqliteFile("jdbc:postgresql://localhost/sitesync"))
        assertNull(sqliteFile("jdbc:sqlite::memory:"))
        assertNull(sqliteFile("jdbc:sqlite:"))
    }
}
