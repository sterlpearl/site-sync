package sitesync.intake

import io.micronaut.json.JsonMapper
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import kotlin.time.Duration.Companion.milliseconds
import sitesync.intake.FakeLlmClient.Answer
import sitesync.intake.FakeLlmClient.Fixture

/**
 * M8.7.3's done-when, as intake-service's test/intake.test.ts (M8.3): an exact match, an abbreviation,
 * a typo, "2 cases of 12" becoming 24, and a line with no catalog SKU going to REVIEW with no match.
 * The candidates come from the real embeddings and pgvector; only the model's pick is faked.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IntakeTest : TestPropertyProvider {
    private val postgres = pgvector()

    @Inject lateinit var intake: Intake
    @Inject lateinit var json: JsonMapper

    override fun getProperties(): Map<String, String> {
        postgres.start()
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
            "intake.llm" to "fake",
        )
    }

    @AfterAll
    fun stop() = postgres.stop()

    private val threshold = 0.9

    private val document = """
        PACKING SLIP PS-M83
        Ship to: Site A

        4 box Nitrile gloves, powder-free, medium
        5 rl Packing tape clr 48mm x 100m
        6 roll Shiping lables thermal 100x100
        2 cases of 12 Chem resist gloves nitrile 330mm med
        1 Office chair, ergonomic, mesh back
        Freight 12.50
    """.trimIndent()

    private fun extracted(raw: String, description: String, count: String, unit: String, packSize: String? = null) =
        mapOf("rawText" to raw, "description" to description, "count" to count, "unit" to unit, "packSize" to packSize)

    private val lines = listOf(
        extracted("4 box Nitrile gloves, powder-free, medium", "Nitrile gloves, powder-free, medium", "4", "box"),
        extracted("5 rl Packing tape clr 48mm x 100m", "Packing tape clr 48mm x 100m", "5", "rl"),
        extracted("6 roll Shiping lables thermal 100x100", "Shiping lables thermal 100x100", "6", "roll"),
        extracted("2 cases of 12 Chem resist gloves nitrile 330mm med", "Chem resist gloves nitrile 330mm med", "2", "cases", "12"),
        extracted("1 Office chair, ergonomic, mesh back", "Office chair, ergonomic, mesh back", "1", "each"),
    )

    private fun picks(vararg choices: Triple<String, String?, Double>, delayMs: Long? = null) =
        choices.associate { (description, sku, confidence) -> description to listOf<Answer>(Answer.Output(mapOf("sku" to sku, "confidence" to confidence), delayMs)) }

    private val matches = picks(
        Triple("Nitrile gloves, powder-free, medium", "SKU-75", 0.98),
        Triple("Packing tape clr 48mm x 100m", "SKU-84", 0.95),
        Triple("Shiping lables thermal 100x100", "SKU-12", 0.93),
        Triple("Chem resist gloves nitrile 330mm med", "SKU-5", 0.92),
        Triple("Office chair, ergonomic, mesh back", null, 0.9),
    )

    private val fixture = Fixture("PS-M83", listOf(Answer.Output(mapOf("lines" to lines))), matches)

    private fun run(fixture: Fixture, budget: ModelBudget = ModelBudget()) =
        runBlocking { intake.process(FakeLlmClient(listOf(fixture)), document, threshold, budget) }

    private fun ProcessedDocument.line(n: Int) = lines.single { it.lineNo == n }
    private val ProcessedLine.skus get() = candidates.map { it.sku }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    inner class DoneWhen {
        private val result by lazy { run(fixture) }

        @Test
        fun `records the model and both prompt versions`() {
            assertEquals(listOf("fake"), result.models)
            assertEquals("extract-v2+match-v1", result.promptVersion)
            assertEquals(listOf(1, 2, 3, 4, 5), result.lines.map { it.lineNo })
        }

        @Test
        fun `matches an exact description`() {
            val line = result.line(1)
            assertEquals("SKU-75", line.skus.first())
            assertEquals(5, line.candidates.size)
            assertEquals(listOf("SKU-75", 4L, Decision.AUTO, null), listOf(line.matchedSku, line.quantity, line.decision, line.reviewReason))
        }

        @Test
        fun `matches an abbreviation`() = assertAuto(result.line(2), "SKU-84", 5)

        @Test
        fun `matches through typos`() = assertAuto(result.line(3), "SKU-12", 6)

        @Test
        fun `computes 2 cases of 12 as 24`() = assertAuto(result.line(4), "SKU-5", 24)

        @Test
        fun `sends a line with no catalog SKU to review, with no match`() {
            val line = result.line(5)
            assertEquals(listOf(null, null, 0.9, Decision.REVIEW, "no catalog SKU matches"), listOf(line.matchedSku, line.quantity, line.confidence, line.decision, line.reviewReason))
            assertEquals(5, line.candidates.size)
        }

        private fun assertAuto(line: ProcessedLine, sku: String, quantity: Long) {
            assertTrue(sku in line.skus, "$sku among ${line.skus}")
            assertEquals(listOf(sku, quantity, Decision.AUTO), listOf(line.matchedSku, line.quantity, line.decision))
        }
    }

    @Test
    fun `sends a confident pick below the threshold to review`() {
        val result = run(fixture.copy(match = matches + picks(Triple("Nitrile gloves, powder-free, medium", "SKU-75", 0.89))))
        val line = result.line(1)
        assertEquals(listOf("SKU-75", 4L, 0.89, Decision.REVIEW, "confidence 0.89 is below 0.9"), listOf(line.matchedSku, line.quantity, line.confidence, line.decision, line.reviewReason))
    }

    @Test
    fun `sends a line whose quantity does not compute to review, keeping the match`() {
        val changed = lines.mapIndexed { i, l -> if (i == 3) l + ("packSize" to "24") else l }
        val line = run(fixture.copy(extract = listOf(Answer.Output(mapOf("lines" to changed))))).line(4)
        assertEquals(
            listOf("SKU-5", null, Decision.REVIEW, "quantity: the line's case holds 24, the catalog's holds 12"),
            listOf(line.matchedSku, line.quantity, line.decision, line.reviewReason),
        )
    }

    @Test
    fun `sends every line to review when the model is unavailable for extraction`() {
        val result = run(fixture.copy(extract = listOf(Answer.Unavailable)))
        assertEquals(document.lines().count { it.isNotBlank() }, result.lines.size)
        assertTrue(result.lines.all { it.decision == Decision.REVIEW && it.extracted == null && it.matchedSku == null })
        assertEquals("extraction: unavailable", result.lines.first().reviewReason)
    }

    @Test
    fun `sends every line to review when the model is unavailable for matching`() {
        val result = run(fixture.copy(match = emptyMap()))
        assertEquals(5, result.lines.size)
        for (line in result.lines) {
            assertEquals(listOf(null, null, null, Decision.REVIEW, "match: unavailable"), listOf(line.matchedSku, line.confidence, line.quantity, line.decision, line.reviewReason))
            assertEquals(5, line.candidates.size)
        }
    }

    @Test
    fun `shares one budget across extraction and matching`() {
        val slow = matches.mapValues { listOf<Answer>(Answer.Output(mapOf("sku" to null, "confidence" to 0.9), delayMs = 5_000)) }
        val result = run(Fixture("PS-M83", listOf(Answer.Output(mapOf("lines" to lines), delayMs = 200)), slow), ModelBudget(400.milliseconds))
        assertEquals(List(5) { "match: timeout" }, result.lines.map { it.reviewReason })
    }

    @Test
    fun `makes both lines of the drill document READY automatically`() {
        val result = runBlocking { intake.process(FakeLlmClient.fromClasspath(json), "PACKING SLIP PS-DRILL-001\n...", threshold) }
        assertEquals(
            listOf(listOf("SKU-75", 20L, Decision.AUTO), listOf("SKU-84", 6L, Decision.AUTO)),
            result.lines.map { listOf(it.matchedSku, it.quantity, it.decision) },
        )
    }

    @TestFactory
    fun decide() = listOf(
        Triple(true, 0.9, QuantityResult.Ok(1)) to Decision.AUTO,
        Triple(true, 0.95, QuantityResult.Ok(1)) to Decision.AUTO,
        Triple(true, 0.899, QuantityResult.Ok(1)) to Decision.REVIEW,
        Triple(false, 0.99, null) to Decision.REVIEW,
        Triple(true, 0.99, QuantityResult.Failed("x")) to Decision.REVIEW,
    ).map { (input, expected) ->
        DynamicTest.dynamicTest("$input is $expected") {
            assertEquals(expected, Intake.decide(input.first, input.second, input.third, 0.9).first)
        }
    }
}
