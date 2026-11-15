package sitesync.edge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant

class UuidV7Test {

    @Test
    fun `has version 7, RFC variant, and the timestamp in the top 48 bits`() {
        val at = Instant.parse("2026-01-02T03:04:05.123Z")
        val id = UuidV7.generate(at)

        assertEquals(7, id.version())
        assertEquals(2, id.variant())
        assertEquals(at.toEpochMilli(), id.mostSignificantBits ushr 16)
    }

    @Test
    fun `ids sort by time`() {
        val start = Instant.parse("2026-01-02T03:04:05Z")
        val ids = (0L until 1_000).map { UuidV7.generate(start.plusMillis(it)) }

        // UUIDv7 is designed so the canonical string sorts in time order.
        assertEquals(ids.map { it.toString() }, ids.map { it.toString() }.sorted())
    }
}
