package sitesync.intake

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import sitesync.intake.FakeLlmClient.Answer

/** As intake-service's test/matching.test.ts. */
class MatchingTest {
    private val line = ExtractedLine("6 roll Packing tape clr 48mm", "Packing tape clr 48mm", "6", "roll", null)
    private val candidates = listOf(
        Candidate("SKU-84", "Packing tape, clear, 48 mm x 100 m", "roll", 36, 0.1),
        Candidate("SKU-85", "Packing tape, brown, 48 mm x 100 m", "roll", 36, 0.15),
    )

    private fun fake(vararg answers: Answer) =
        FakeLlmClient(listOf(FakeLlmClient.Fixture("unused", listOf(Answer.Unavailable), mapOf(line.description to answers.toList()))))

    private fun match(llm: LlmClient, budgetMs: Long = 60_000) = runBlocking { matchLine(llm, line, candidates, ModelBudget(budgetMs.milliseconds)) }
    private fun pick(sku: String?, confidence: Any, delayMs: Long? = null) = Answer.Output(mapOf("sku" to sku, "confidence" to confidence), delayMs)

    @Test
    fun `returns a pick from the candidates with its confidence`() =
        assertEquals(Match.Matched("SKU-84", 0.95, "fake", 1), match(fake(pick("SKU-84", 0.95))))

    @Test
    fun `accepts no match`() = assertEquals(Match.Matched(null, 0.8, "fake", 1), match(fake(pick(null, 0.8))))

    @Test
    fun `retries a SKU that is not one of the candidates, since IDs come from code`() =
        assertEquals(Match.Matched("SKU-84", 0.9, "fake", 2), match(fake(pick("SKU-999", 0.99), pick("SKU-84", 0.9))))

    @Test
    fun `sends the line to review after two invalid answers`() {
        val result = match(fake(pick("SKU-84", 1.5))) as Match.Review
        assertEquals(listOf(ReviewReason.INVALID_OUTPUT, "fake", 2), listOf(result.reason, result.model, result.attempts))
    }

    @Test
    fun `counts a confidence that is not a number as invalid`() =
        assertEquals(ReviewReason.INVALID_OUTPUT, (match(fake(pick("SKU-84", "high"))) as Match.Review).reason)

    @Test
    fun `sends the line to review when the model is unavailable, without a retry`() {
        val result = match(fake(Answer.Unavailable)) as Match.Review
        assertEquals(ReviewReason.UNAVAILABLE to 1, result.reason to result.attempts)
    }

    @Test
    fun `sends the line to review when the budget runs out`() {
        val result = match(fake(pick("SKU-84", 0.9, delayMs = 5_000)), 100) as Match.Review
        assertEquals(ReviewReason.TIMEOUT to 1, result.reason to result.attempts)
    }
}
