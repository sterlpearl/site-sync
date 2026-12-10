package sitesync.intake

import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.sqrt

/** M8.7.2: this embedder gives intake-service's vectors (SPEC 6.9, contract/embedding-reference.json). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EmbedderTest {
    private val embedder = Embedder(Path.of(System.getProperty("intake.embedding.model-dir")))

    @AfterAll
    fun close() = embedder.close()

    @Test
    fun `matches the TypeScript embedder to within 1e-4 per dimension`() {
        val reference = javaClass.getResourceAsStream("/embedding-reference.json")!!.use {
            JsonMapper.createDefault().readValue(it.readBytes(), JsonNode::class.java)!!
        }
        assertEquals("751bff37182d3f1213fa05d7196b954e230abad9", reference.get("revision")!!.stringValue)
        val cases = reference.get("cases")!!.values().toList()
        assertTrue(cases.size >= 3)
        for (case in cases) {
            val text = case.get("text")!!.stringValue
            val expected = case.get("embedding")!!.values().map { it.doubleValue }
            val actual = embedder.embed(text)
            assertEquals(Embedder.DIMENSIONS, actual.size)
            val worst = expected.indices.maxOf { abs(expected[it] - actual[it]) }
            assertTrue(worst < 1e-4, "\"$text\": off by $worst")
        }
    }

    @Test
    fun `returns vectors of length 1`() {
        val vector = embedder.embed("Packing tape, clear, 48 mm x 100 m")
        assertEquals(1.0, sqrt(vector.sumOf { it.toDouble() * it }), 1e-5)
    }

    @Test
    fun `pools only the real tokens`() {
        val tokens = arrayOf(FloatArray(Embedder.DIMENSIONS) { 1f }, FloatArray(Embedder.DIMENSIONS) { 100f })
        val pooled = Embedder.meanPoolAndNormalize(tokens, longArrayOf(1, 0))
        assertEquals(1.0 / sqrt(Embedder.DIMENSIONS.toDouble()), pooled[0].toDouble(), 1e-6)
    }
}
