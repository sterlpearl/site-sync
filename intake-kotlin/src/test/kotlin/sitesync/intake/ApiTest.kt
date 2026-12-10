package sitesync.intake

import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper
import io.micronaut.test.annotation.MockBean
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import sitesync.intake.FakeLlmClient.Answer
import sitesync.intake.FakeLlmClient.Fixture
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import javax.sql.DataSource

/**
 * M8.7.4's done-when: what intake-service's test/api.test.ts covers for M8.4, through both APIs on
 * their own ports. The tests share one database and run in order, each building on the last.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ApiTest : TestPropertyProvider {
    private val postgres = pgvector()
    private val operatorPort = freePort()
    private val sitePort = freePort()

    @Inject lateinit var json: JsonMapper
    @Inject lateinit var dataSource: DataSource

    override fun getProperties(): Map<String, String> {
        postgres.start()
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
            "intake.operator-port" to operatorPort.toString(),
            "intake.site-port" to sitePort.toString(),
            "intake.sites" to "site-a,site-b",
            "intake.auto-accept-threshold" to "0.9",
        )
    }

    @AfterAll
    fun stop() = postgres.stop()

    private val document = """
        PACKING SLIP PS-API-1
        Ship to: Site A

        4 box Nitrile gloves, powder-free, medium
        6 roll Packing tape, clear, 48 mm x 100 m
        1 Office chair, ergonomic, mesh back
    """.trimIndent()

    private fun extracted(raw: String, description: String, count: String, unit: String) =
        mapOf("rawText" to raw, "description" to description, "count" to count, "unit" to unit, "packSize" to null)

    private fun pick(sku: String?, confidence: Double) = listOf<Answer>(Answer.Output(mapOf("sku" to sku, "confidence" to confidence)))

    /** The model is the one thing faked (CLAUDE.md); documents without a fixture get an outage. */
    @MockBean(LlmClient::class)
    fun llm(): LlmClient = FakeLlmClient(
        listOf(
            Fixture(
                documentContains = "PS-API-1",
                extract = listOf(
                    Answer.Output(
                        mapOf(
                            "lines" to listOf(
                                extracted("4 box Nitrile gloves, powder-free, medium", "Nitrile gloves, powder-free, medium", "4", "box"),
                                extracted("6 roll Packing tape, clear, 48 mm x 100 m", "Packing tape, clear, 48 mm x 100 m", "6", "roll"),
                                extracted("1 Office chair, ergonomic, mesh back", "Office chair, ergonomic, mesh back", "1", "each"),
                            ),
                        ),
                    ),
                ),
                match = mapOf(
                    "Nitrile gloves, powder-free, medium" to pick("SKU-75", 0.98),
                    "Packing tape, clear, 48 mm x 100 m" to pick("SKU-84", 0.6),
                    "Office chair, ergonomic, mesh back" to pick(null, 0.9),
                ),
            ),
        ),
    )

    private val http = HttpClient.newHttpClient()

    private data class Answered(val status: Int, val body: Any?) {
        @Suppress("UNCHECKED_CAST")
        val map get() = body as Map<String, Any?>
    }

    private fun call(port: Int, method: String, path: String, body: Any? = null, siteHeader: String? = null): Answered {
        val request = HttpRequest.newBuilder(URI("http://localhost:$port$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(if (it is String) it else json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
            .header("content-type", "application/json")
        siteHeader?.let { request.header("X-Site-Id", it) }
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        val parsed = response.body().takeIf { it.isNotEmpty() }?.let { json.readValue(it, Argument.OBJECT_ARGUMENT) }
        return Answered(response.statusCode(), parsed)
    }

    private fun operator(method: String, path: String, body: Any? = null) = call(operatorPort, method, path, body)
    private fun submit(siteId: String, text: String) = operator("POST", "/v1/sites/$siteId/documents", mapOf("text" to text))
    private fun review(documentId: String, lineNo: Int, body: Any) = operator("POST", "/v1/review/$documentId/$lineNo", body)

    /** As ingest-api calls it, with `X-Site-Id: asSite`; null sends no header. */
    private fun receipts(siteId: String, asSite: String? = siteId, query: String = "") =
        call(sitePort, "GET", "/internal/sites/$siteId/receipts$query", siteHeader = asSite)

    private fun ack(siteId: String, receiptId: String, asSite: String = siteId) =
        call(sitePort, "POST", "/internal/sites/$siteId/receipts/$receiptId:ack", siteHeader = asSite)

    private fun lineCount() = dataSource.strings("SELECT count(*) FROM line").single().toInt()

    @Suppress("UNCHECKED_CAST")
    private fun Answered.list(key: String) = map[key] as List<Map<String, Any?>>

    private lateinit var doc: Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun line(n: Int) = (doc["lines"] as List<Map<String, Any?>>).single { it["lineNo"] == n }

    @Test
    @Order(1)
    fun `answers health on both ports`() {
        for (port in listOf(operatorPort, sitePort)) assertEquals(Answered(200, mapOf("status" to "UP")), call(port, "GET", "/health"))
    }

    @Test
    @Order(2)
    fun `keeps each API on its own port`() {
        assertEquals(404, call(sitePort, "POST", "/v1/sites/site-a/documents", mapOf("text" to document)).status)
        assertEquals(404, call(sitePort, "GET", "/v1/review").status)
        assertEquals(404, call(operatorPort, "GET", "/internal/sites/site-a/receipts", siteHeader = "site-a").status)
        assertEquals(0, lineCount())
    }

    @Test
    @Order(3)
    fun `processes a document - AUTO lines are READY, the rest wait for review`() {
        val response = submit("site-a", document)
        assertEquals(201, response.status)
        doc = response.map
        val documentId = documentIdOf("site-a", document)
        assertEquals(
            listOf(documentId, "site-a", "fake", "extract-v2+match-v1", 0.9, null),
            listOf(doc["documentId"], doc["siteId"], doc["model"], doc["promptVersion"], doc["threshold"], doc["usage"]),
        )
        @Suppress("UNCHECKED_CAST")
        val lines = doc["lines"] as List<Map<String, Any?>>
        assertEquals(
            listOf(listOf("SKU-75", 4, "AUTO", "READY"), listOf("SKU-84", 6, "REVIEW", "NONE"), listOf(null, null, "REVIEW", "NONE")),
            lines.map { listOf(it["matchedSku"], it["quantity"], it["decision"], it["receiptStatus"]) },
        )
        assertEquals((1..3).map { receiptIdOf(documentId, it).toString() }, lines.map { it["receiptId"] })
        assertEquals(Answered(200, doc), operator("GET", "/v1/documents/$documentId"))
    }

    // M8.4's done-when (a): the same document twice creates no new receipts.
    @Test
    @Order(4)
    fun `returns the first result for the same document, even with different whitespace, and creates nothing`() {
        val before = lineCount()
        val again = submit("site-a", "  ${document.replace("\n", "\n\n  ")}  ")
        assertEquals(Answered(200, doc), again)
        assertEquals(before, lineCount())
        assertEquals(listOf(mapOf("receiptId" to line(1)["receiptId"], "sku" to "SKU-75", "quantity" to 4)), receipts("site-a").list("receipts"))
    }

    @Test
    @Order(5)
    fun `treats the same text for another site as another document`() {
        val other = submit("site-b", document)
        assertEquals(201, other.status)
        assertNotEquals(doc["documentId"], other.map["documentId"])
        assertEquals(1, receipts("site-b").list("receipts").size)
    }

    @Test
    @Order(6)
    fun `refuses unknown sites and bad documents`() {
        assertEquals(404, submit("site-z", document).status)
        assertEquals(400, submit("site-a", "   ").status)
        assertEquals(400, operator("POST", "/v1/sites/site-a/documents", mapOf("text" to "x", "extra" to 1)).status)
        assertEquals(400, operator("POST", "/v1/sites/site-a/documents", "not json").status)
        assertEquals(400, operator("POST", "/v1/sites/site-a/documents", mapOf("text" to 5)).status)
        assertEquals(404, operator("GET", "/v1/documents/nope").status)
    }

    @Test
    @Order(7)
    fun `lists lines waiting for review, oldest first, by site`() {
        val queue = operator("GET", "/v1/review?siteId=site-a").list("lines")
        assertEquals(listOf(listOf(doc["documentId"], 2), listOf(doc["documentId"], 3)), queue.map { listOf(it["documentId"], it["lineNo"]) })
        assertEquals("site-a", queue.first()["siteId"])
        assertEquals(4, operator("GET", "/v1/review").list("lines").size)
        assertEquals(404, operator("GET", "/v1/review?siteId=site-z").status)
        assertEquals(400, operator("GET", "/v1/review?siteId=").status)
    }

    @Test
    @Order(8)
    fun `accepts, corrects and rejects lines, once each`() {
        val id = doc["documentId"] as String
        // Line 3 has no match, so it can't be accepted as is.
        assertEquals(400, review(id, 3, mapOf("action" to "ACCEPT")).status)
        assertEquals(400, review(id, 3, mapOf("action" to "CORRECT", "sku" to "SKU-999", "quantity" to 1)).status)
        assertEquals(400, review(id, 3, mapOf("action" to "CORRECT", "sku" to "SKU-75", "quantity" to 0)).status)
        assertEquals(400, review(id, 3, mapOf("action" to "CORRECT", "sku" to "SKU-75", "quantity" to 1.5)).status)
        assertEquals(400, review(id, 3, mapOf("action" to "REJECT", "sku" to "SKU-75")).status)
        assertEquals(400, review(id, 3, mapOf("action" to "MAYBE")).status)
        assertEquals(404, review(id, 9, mapOf("action" to "REJECT")).status)
        assertEquals(404, review(id, 0, mapOf("action" to "REJECT")).status)

        val accepted = review(id, 2, mapOf("action" to "ACCEPT")).map
        assertEquals(listOf("ACCEPTED", "READY", "SKU-84", 6), listOf(accepted["decision"], accepted["receiptStatus"], accepted["matchedSku"], accepted["quantity"]))
        assertNotNull(accepted["decidedAt"])
        val corrected = review(id, 3, mapOf("action" to "CORRECT", "sku" to "SKU-5", "quantity" to 2)).map
        assertEquals(listOf("CORRECTED", "READY", "SKU-5", 2), listOf(corrected["decision"], corrected["receiptStatus"], corrected["matchedSku"], corrected["quantity"]))

        // M8.4: a line already decided gets 409, including an AUTO one.
        for (n in 1..3) assertEquals(409, review(id, n, mapOf("action" to "REJECT")).status)

        assertEquals(listOf("SKU-75", "SKU-84", "SKU-5"), receipts("site-a").list("receipts").map { it["sku"] })
    }

    // M8.4's done-when (b), on intake's side: a site reads and acks only its own receipts.
    @Test
    @Order(9)
    fun `only lets a site read and ack its own receipts`() {
        val receiptId = line(1)["receiptId"] as String
        assertEquals(403, receipts("site-a", "site-b").status)
        assertEquals(403, receipts("site-a", null).status)
        assertEquals(403, ack("site-a", receiptId, "site-b").status)
        // Site B asking for Site A's receipt as itself finds nothing.
        assertEquals(404, ack("site-b", receiptId).status)
    }

    @Test
    @Order(10)
    fun `acks a receipt once and treats a repeat ack as a no-op`() {
        val receiptId = line(1)["receiptId"] as String
        assertEquals(204, ack("site-a", receiptId).status)
        assertEquals(204, ack("site-a", receiptId).status)
        assertEquals(listOf("SKU-84", "SKU-5"), receipts("site-a").list("receipts").map { it["sku"] })
        assertEquals(404, ack("site-a", "00000000-0000-5000-8000-000000000000").status)
        assertEquals(404, ack("site-a", "not-a-uuid").status)
        @Suppress("UNCHECKED_CAST")
        val applied = (operator("GET", "/v1/documents/${doc["documentId"]}").map["lines"] as List<Map<String, Any?>>).first()
        assertEquals("APPLIED", applied["receiptStatus"])
        assertNotNull(applied["appliedAt"])
    }

    @Test
    @Order(11)
    fun `caps a receipt page at 50 and refuses a bad limit`() {
        assertEquals(1, receipts("site-a", query = "?limit=1").list("receipts").size)
        assertEquals(200, receipts("site-a", query = "?limit=500").status)
        assertEquals(400, receipts("site-a", query = "?limit=0").status)
        assertEquals(400, receipts("site-a", query = "?limit=x").status)
    }

    // M8.4's done-when (d): a model outage sends every line to REVIEW.
    @Test
    @Order(12)
    fun `sends every line to review when the model is unavailable, and makes nothing READY`() {
        val response = submit("site-b", "PACKING SLIP PS-OUTAGE\n3 box Nitrile gloves, powder-free, medium\n2 roll Packing tape, clear")
        assertEquals(201, response.status)
        assertEquals("fake", response.map["model"])
        val lines = response.list("lines")
        assertEquals(3, lines.size)
        for (l in lines) {
            assertEquals(
                listOf(null, null, null, "REVIEW", "NONE", "extraction: unavailable"),
                listOf(l["extracted"], l["matchedSku"], l["confidence"], l["decision"], l["receiptStatus"], l["reviewReason"]),
            )
        }
        val ready = receipts("site-b").list("receipts").map { it["receiptId"] }
        assertFalse(lines.any { it["receiptId"] in ready })
    }

    private companion object {
        fun freePort(): Int = ServerSocket(0).use { it.localPort }
    }
}
