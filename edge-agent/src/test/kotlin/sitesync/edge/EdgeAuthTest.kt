package sitesync.edge

import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import sitesync.common.EventType
import sitesync.common.InventoryEvent
import java.net.URI
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.HttpClient as PlainHttpClient

/** SPEC 6.1: every edge route needs a device key, and a scan records which device sent it. */
@MicronautTest(transactional = false)
class EdgeAuthTest {

    @Inject
    lateinit var server: EmbeddedServer

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var outbox: OutboxRepository

    // A plain JDK client, so TestDeviceKey doesn't add a key.
    private val plain = PlainHttpClient.newHttpClient()

    @Test
    fun `every route answers 401 without a valid device key, and nothing is recorded`() {
        val before = outbox.count()
        for (authorization in listOf(null, "Bearer wrong-key", "Bearer ", "Basic test-key-scanner-1", "test-key-scanner-1")) {
            assertEquals(401, send("POST", "/scans", authorization, """{"sku":"AUTH-1","type":"RECEIVED","quantity":1}"""), "POST /scans, $authorization")
            for (path in listOf("/inventory", "/inventory/AUTH-1", "/sync/status")) {
                assertEquals(401, send("GET", path, authorization), "GET $path, $authorization")
            }
        }
        assertEquals(before, outbox.count(), "no scan was recorded")
    }

    @Test
    fun `a scan records the device whose key was used, in the event and the outbox`() {
        val first = scanAs(TestDeviceKey.SCANNER_1_KEY)
        val second = scanAs("test-key-scanner-2")

        assertEquals("scanner-1", first.deviceId)
        assertEquals("scanner-2", second.deviceId)
        assertEquals("scanner-2", outbox.findByEventId(second.eventId)!!.payload.deviceId)
        assertEquals(200, send("GET", "/sync/status", "Bearer test-key-scanner-2"))
    }

    @Test
    fun `device keys are parsed strictly`() {
        assertEquals(mapOf("scanner-1" to "k1", "scanner-2" to "k2"), parseDeviceKeys(" scanner-1=k1 , scanner-2=k2 ,"))
        for (bad in listOf("", "scanner-1", "scanner-1=", "=k1", "a=k1,a=k2", "a=k1,b=k1", "intake=k1")) {
            assertThrows<IllegalArgumentException>("'$bad'") { parseDeviceKeys(bad) }
        }
    }

    private fun scanAs(key: String): InventoryEvent = client.toBlocking().retrieve(
        HttpRequest.POST("/scans", ScanRequest("AUTH-2", EventType.RECEIVED, 1)).bearerAuth(key),
        InventoryEvent::class.java,
    )

    private fun send(method: String, path: String, authorization: String?, body: String? = null): Int {
        val request = java.net.http.HttpRequest.newBuilder(URI.create("${server.uri}$path"))
            .method(method, body?.let { BodyPublishers.ofString(it) } ?: BodyPublishers.noBody())
            .header("Content-Type", "application/json")
        authorization?.let { request.header("Authorization", it) }
        return plain.send(request.build(), BodyHandlers.discarding()).statusCode()
    }
}
