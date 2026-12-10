package sitesync.intake

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.milliseconds

/**
 * The real client against a local stand-in for the Messages API: no network, no key. It checks the
 * request this service sends is intake-service's (test/anthropic-llm.test.ts), and how answers and
 * failures come back. Only the evals call the real model.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AnthropicLlmClientTest {
    private val json = JsonMapper.createDefault()
    private val prompts = Prompts(json)

    private class Request(val headers: Map<String, List<String>>, val body: Map<String, Any?>)

    private val requests = CopyOnWriteArrayList<Request>()
    @Volatile private var reply: (HttpExchange) -> Unit = { respond(it, 200, message()) }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/") { exchange ->
            val body = json.readValue(exchange.requestBody.readBytes(), Argument.mapOf(String::class.java, Any::class.java))!!
            requests += Request(exchange.requestHeaders.mapKeys { it.key.lowercase() }, body)
            reply(exchange)
        }
        start()
    }

    private val llm = AnthropicLlmClient(
        AnthropicOkHttpClient.builder().apiKey("test-key").baseUrl("http://127.0.0.1:${server.address.port}").maxRetries(0).build(),
        "claude-sonnet-5-5",
        prompts,
        json,
    )

    @AfterAll
    fun stop() = server.stop(0)

    @BeforeEach
    fun clear() = requests.clear()

    private fun respond(exchange: HttpExchange, status: Int, body: Map<String, Any?>) {
        val bytes = json.writeValueAsBytes(body)
        exchange.responseHeaders.add("content-type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun message(vararg fields: Pair<String, Any?>): Map<String, Any?> = mapOf(
        "id" to "msg_1", "type" to "message", "role" to "assistant", "model" to "claude-sonnet-5-5",
        "content" to emptyList<Any>(), "stop_reason" to "end_turn", "stop_details" to null,
        "usage" to mapOf("input_tokens" to 1, "output_tokens" to 1),
    ) + fields

    private fun text(value: String) = "content" to listOf(mapOf("type" to "text", "text" to value))

    @Test
    fun `asks for structured output with the document in tags, and parses the answer`() {
        reply = { respond(it, 200, message(text("""{"lines":[]}"""))) }
        val call = runBlocking { llm.extract("PACKING SLIP 1") }
        assertEquals(ModelCall(mapOf("lines" to emptyList<Any>()), "claude-sonnet-5-5", TokenUsage(1, 1, 0, 0)), call)

        val request = requests.single()
        val body = request.body
        assertEquals("claude-sonnet-5-5", body["model"])
        assertEquals("default", body["fallbacks"])
        val outputConfig = body["output_config"] as Map<*, *>
        assertEquals("low", outputConfig["effort"])
        val format = outputConfig["format"] as Map<*, *>
        assertEquals("json_schema", format["type"])
        assertEquals(prompts.extractSchema, format["schema"], "the shared schema, as committed")
        assertEquals(prompts.extractSystem, body["system"])
        assertEquals(listOf(mapOf("role" to "user", "content" to "<document>\nPACKING SLIP 1\n</document>")), body["messages"])
        assertTrue(request.headers["anthropic-beta"].orEmpty().any { "server-side-fallback-2026-07-01" in it }, "${request.headers["anthropic-beta"]}")
    }

    @Test
    fun `sends a match as the line and its candidates in JSON, with the match prompt and schema`() {
        reply = { respond(it, 200, message(text("""{"sku":"SKU-84","confidence":0.9}"""))) }
        val line = ExtractedLine("6 rl tape clr", "tape clr", "6", "rl", null)
        val candidates = listOf(Candidate("SKU-84", "Packing tape, clear, 48 mm x 100 m", "roll", 36, 0.1))
        val call = runBlocking { llm.match(line, candidates) }
        assertEquals(ModelCall(mapOf("sku" to "SKU-84", "confidence" to 0.9), "claude-sonnet-5-5", TokenUsage(1, 1, 0, 0)), call)

        val body = requests.single().body
        assertEquals(prompts.matchSystem, body["system"])
        assertEquals(prompts.matchSchema, ((body["output_config"] as Map<*, *>)["format"] as Map<*, *>)["schema"])
        val content = ((body["messages"] as List<*>).single() as Map<*, *>)["content"]
        assertEquals(Prompts.matchMessage(line, candidates), content)
    }

    @Test
    fun `reports the model that answered, which may be a fallback`() {
        reply = { respond(it, 200, message("model" to "claude-sonnet-5", text("""{"lines":[]}"""))) }
        assertEquals("claude-sonnet-5", runBlocking { llm.extract("doc") }.model)
    }

    @Test
    fun `reports the tokens billed, cache reads and writes included, for the evals to price`() {
        reply = {
            respond(it, 200, message(text("""{"lines":[]}"""), "usage" to mapOf("input_tokens" to 120, "output_tokens" to 45, "cache_creation_input_tokens" to 300, "cache_read_input_tokens" to 900)))
        }
        assertEquals(TokenUsage(120, 45, 300, 900), runBlocking { llm.extract("doc") }.usage)
    }

    @Test
    fun `passes text that is not JSON through, for validation to refuse`() {
        reply = { respond(it, 200, message(text("Here are the lines:"))) }
        assertEquals("Here are the lines:", runBlocking { llm.extract("doc") }.output)
    }

    @Test
    fun `treats a refusal as unavailable`() {
        reply = { respond(it, 200, message("stop_reason" to "refusal", "stop_details" to mapOf("type" to "refusal", "category" to null, "explanation" to null))) }
        assertThrows<LlmUnavailableException> { runBlocking { llm.extract("doc") } }
    }

    @TestFactory
    fun `treats an HTTP error as unavailable`() = listOf(429, 500, 529).map { status ->
        DynamicTest.dynamicTest("HTTP $status") {
            reply = { respond(it, status, mapOf("type" to "error", "error" to mapOf("type" to "overloaded_error", "message" to "busy"))) }
            assertThrows<LlmUnavailableException> { runBlocking { llm.extract("doc") } }
        }
    }

    @Test
    fun `stops when the budget runs out, which is a timeout, not an outage`() {
        reply = { Thread.sleep(2_000); respond(it, 200, message(text("""{"lines":[]}"""))) }
        assertThrows<TimeoutCancellationException> { runBlocking { withTimeout(100.milliseconds) { llm.extract("doc") } } }
    }
}
