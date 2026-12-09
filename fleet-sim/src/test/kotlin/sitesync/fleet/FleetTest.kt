package sitesync.fleet

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.time.Duration

class FleetTest {

    @Test
    fun `the sites file is one site ID per line, skipping blanks and comments`() {
        assertEquals(listOf("fleet-001", "fleet-002"), parseSites(listOf("# sites", "fleet-001", "", "  fleet-002  ")))
    }

    @Test
    fun `a malformed sites file is refused`() {
        assertThrows<IllegalArgumentException> { parseSites(listOf("fleet-001 a-token")) }
        assertThrows<IllegalArgumentException> { parseSites(listOf("fleet-001", "fleet-001")) }
        assertThrows<IllegalArgumentException> { parseSites(listOf("# nothing")) }
    }

    @Test
    fun `options have defaults, and required ones are enforced`() {
        val options = parseOptions(arrayOf("--sites", "s.txt", "--identity-dir", "ids", "--ingest-url", "https://x"))
        assertEquals(1.0, options.scanRate)
        assertEquals(Duration.ofSeconds(300), options.duration)
        assertThrows<IllegalArgumentException> { parseOptions(arrayOf("--identity-dir", "ids", "--ingest-url", "https://x")) }
        assertThrows<IllegalArgumentException> { parseOptions(arrayOf("--sites", "s", "--ingest-url", "https://x")) }
        assertThrows<IllegalArgumentException> { parseOptions(arrayOf("--sites", "s", "--identity-dir", "ids", "--ingest-url", "u", "--bogus", "1")) }
        assertThrows<IllegalArgumentException> { parseOptions(arrayOf("--sites", "s", "--identity-dir", "ids", "--ingest-url", "u", "--scan-rate", "0")) }
    }

    @Test
    fun `each site gets its own ID and SQLite file under the data directory`() {
        val options = parseOptions(arrayOf("--sites", "s", "--identity-dir", "ids", "--ingest-url", "https://ingest:8443", "--data-dir", "/tmp/fleet"))
        val props = siteProperties("fleet-007", options)
        assertEquals("fleet-007", props["edge.site-id"])
        assertEquals("https://ingest:8443", props["micronaut.http.services.ingest.url"])
        val url = props["datasources.default.url"] as String
        assertTrue(url.startsWith("jdbc:sqlite:${File("/tmp/fleet/fleet-007").absolutePath}/edge.db?"), url)
        assertTrue("synchronous=FULL" in url, "same durability as a real edge: $url")
    }

    @Test
    fun `counted-percent sets the share of COUNTED, and the rest are RECEIVED and SOLD about 5 to 4`() {
        fun mix(counted: Int) = (0 until 100).groupingBy { scanType(it, counted) }.eachCount()
        assertEquals(mapOf(sitesync.common.EventType.RECEIVED to 50, sitesync.common.EventType.SOLD to 40, sitesync.common.EventType.COUNTED to 10), mix(10))
        assertEquals(null, mix(0)[sitesync.common.EventType.COUNTED], "no counts at all")
        assertEquals(mapOf(sitesync.common.EventType.COUNTED to 100), mix(100))
        assertThrows<IllegalArgumentException> { parseOptions(arrayOf("--sites", "s", "--identity-dir", "ids", "--ingest-url", "u", "--counted-percent", "101")) }
    }

    @Test
    fun `each site presents the certificate in its own folder of the identity directory`() {
        val options = parseOptions(arrayOf("--sites", "s", "--ingest-url", "https://x", "--identity-dir", "/tmp/ids", "--ca-url", "https://ca:9000"))
        val props = siteProperties("fleet-007", options)
        assertEquals(true, props["edge.identity.enabled"])
        assertEquals(File("/tmp/ids/fleet-007").absolutePath, props["edge.identity.dir"])
        assertEquals("https://ca:9000", props["edge.identity.ca-url"])
        assertEquals("NONE", props["micronaut.certificate.file.site-file.refresh-mode"], "no directory watcher per site")
    }
}
