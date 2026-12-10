package sitesync.intake

import io.micronaut.json.JsonMapper
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime
import sitesync.intake.FakeLlmClient.Answer

/** M8.2's done-when, as intake-service's test/extraction.test.ts: valid, invalid then valid, invalid twice, a timeout. */
class ExtractionTest {
    private val document = """
        PACKING SLIP PS-1001
        Ship to: Site A

        2 case Nitrile gloves, powder-free, medium (case/10)
        6 roll Packing tape, clear, 48 mm x 100 m
        Freight 12.50
    """.trimIndent()

    private val glovesLine = mapOf("rawText" to "2 case Nitrile gloves, powder-free, medium (case/10)", "description" to "Nitrile gloves, powder-free, medium", "count" to "2", "unit" to "case", "packSize" to "10")
    private val tapeLine = mapOf("rawText" to "6 roll Packing tape, clear, 48 mm x 100 m", "description" to "Packing tape, clear, 48 mm x 100 m", "count" to "6", "unit" to "roll", "packSize" to null)
    private val valid = mapOf("lines" to listOf(glovesLine, tapeLine))
    private val invalid = mapOf("lines" to listOf(mapOf("rawText" to "2 case Nitrile gloves", "description" to "Nitrile gloves", "count" to 2, "unit" to "case")))
    private val validLines = listOf(
        ExtractedLine("2 case Nitrile gloves, powder-free, medium (case/10)", "Nitrile gloves, powder-free, medium", "2", "case", "10"),
        ExtractedLine("6 roll Packing tape, clear, 48 mm x 100 m", "Packing tape, clear, 48 mm x 100 m", "6", "roll", null),
    )
    private val reviewLines = listOf(
        "PACKING SLIP PS-1001", "Ship to: Site A", "2 case Nitrile gloves, powder-free, medium (case/10)",
        "6 roll Packing tape, clear, 48 mm x 100 m", "Freight 12.50",
    )

    private fun fake(vararg answers: Answer) = FakeLlmClient(listOf(FakeLlmClient.Fixture("PS-1001", answers.toList())))
    private fun extract(llm: LlmClient, budgetMs: Long = 60_000) = runBlocking { extractLines(llm, document, ModelBudget(budgetMs.milliseconds)) }

    @Test
    fun `returns the lines from valid output`() =
        assertEquals(Extraction.Extracted(validLines, "fake", 1), extract(fake(Answer.Output(valid))))

    @Test
    fun `retries once after invalid output`() =
        assertEquals(Extraction.Extracted(validLines, "fake", 2), extract(fake(Answer.Output(invalid), Answer.Output(valid))))

    @Test
    fun `sends every line to review after invalid output twice`() {
        val result = extract(fake(Answer.Output(invalid), Answer.Output("not json at all"))) as Extraction.Review
        assertEquals(listOf(ReviewReason.INVALID_OUTPUT, reviewLines, "fake", 2), listOf(result.reason, result.lines, result.model, result.attempts))
    }

    @Test
    fun `sends every line to review when the model runs past the budget`() {
        val result: Extraction
        val took = measureTime { result = extract(fake(Answer.Output(valid, delayMs = 5_000)), 100) }
        result as Extraction.Review
        assertEquals(listOf(ReviewReason.TIMEOUT, reviewLines, 1), listOf(result.reason, result.lines, result.attempts))
        assertTrue(took.inWholeMilliseconds < 2_000, "took $took")
    }

    @Test
    fun `gives a retry only the budget that is left`() {
        val result = extract(fake(Answer.Output(invalid, delayMs = 150), Answer.Output(valid, delayMs = 150)), 200) as Extraction.Review
        assertEquals(ReviewReason.TIMEOUT to 2, result.reason to result.attempts)
    }

    @Test
    fun `sends every line to review when the model is unavailable, without retrying`() {
        val result = extract(fake(Answer.Unavailable, Answer.Output(valid))) as Extraction.Review
        assertEquals(listOf(ReviewReason.UNAVAILABLE, reviewLines, null, 1), listOf(result.reason, result.lines, result.model, result.attempts))
    }

    @TestFactory
    fun `counts a blank or missing field as invalid output`() = listOf(
        "a blank count" to glovesLine + ("count" to " "),
        "a blank description" to glovesLine + ("description" to ""),
        "a blank pack size" to glovesLine + ("packSize" to ""),
        "a missing unit" to glovesLine - "unit",
    ).map { (what, line) ->
        DynamicTest.dynamicTest(what) {
            val result = extract(fake(Answer.Output(mapOf("lines" to listOf(line))))) as Extraction.Review
            assertEquals(ReviewReason.INVALID_OUTPUT to 2, result.reason to result.attempts)
        }
    }

    @Test
    fun `accepts a document with no item lines`() =
        assertEquals(Extraction.Extracted(emptyList(), "fake", 1), extract(fake(Answer.Output(mapOf("lines" to emptyList<Any>())))))

    @Test
    fun `loads intake-service's fixture files`() {
        val llm = FakeLlmClient.fromClasspath(JsonMapper.createDefault())
        val result = runBlocking { extractLines(llm, "PACKING SLIP PS-DRILL-001\n2 case gloves", ModelBudget(1_000.milliseconds)) }
        assertTrue(result is Extraction.Extracted && result.model == "fake", "$result")
    }

    @Test
    fun `is unavailable for a document it has no fixture for`() {
        val result = runBlocking { extractLines(fake(Answer.Output(valid)), "some other document", ModelBudget(1_000.milliseconds)) }
        assertEquals(ReviewReason.UNAVAILABLE, (result as Extraction.Review).reason)
    }
}
