package sitesync.intake

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The IDs, the usage totals and the config, as intake-service computes them. */
class StoreTest {

    // Expected values from intake-service's documentIdOf and receiptIdOf, so both name things alike.
    @Test
    fun `names documents and receipts as intake-service does`() {
        val documentId = documentIdOf("site-a", "  PACKING SLIP 1\n\n 4 box  gloves ")
        assertEquals("5da94edcab467b5db4e62151a71d06d9780971ed0aa1d47ff01990434dccc113", documentId)
        assertEquals("c4b1a916-9a0c-5435-a77c-660ae37e98b9", receiptIdOf(documentId, 3).toString())
        assertEquals(documentId, documentIdOf("site-a", "PACKING SLIP 1   4 box gloves"))
    }

    /** Answers in order, each from a model with some usage (or none). */
    private fun scripted(vararg answers: Pair<String, TokenUsage?>): LlmClient = object : LlmClient {
        private var call = 0
        override val model = "asked"
        private fun next(): ModelCall = answers[call++].let { (model, usage) -> ModelCall(emptyMap<String, Any>(), model, usage) }
        override suspend fun extract(documentText: String) = next()
        override suspend fun match(line: ExtractedLine, candidates: List<Candidate>) = next()
    }

    private fun tokens(input: Long, output: Long) = TokenUsage(input, output, 0, 1)
    private val line = ExtractedLine("x", "x", "1", "each", null)

    @Test
    fun `totals a document's tokens per model that answered, in order of first answer`() = runBlocking {
        val recorder = UsageRecorder(
            scripted("claude-sonnet-5-5" to tokens(100, 20), "claude-sonnet-5" to tokens(50, 5), "claude-sonnet-5-5" to tokens(30, 4)),
        )
        recorder.extract("doc")
        recorder.match(line, emptyList())
        recorder.match(line, emptyList())

        assertEquals("asked", recorder.model)
        assertEquals(
            listOf(ModelUsage("claude-sonnet-5-5", 2, 130, 24, 0, 2), ModelUsage("claude-sonnet-5", 1, 50, 5, 0, 1)),
            recorder.usage(),
        )
    }

    @Test
    fun `reports no usage at all if any answer came without it, rather than an undercount`() = runBlocking {
        val recorder = UsageRecorder(scripted("a" to tokens(1, 1), "fake" to null))
        recorder.extract("doc")
        recorder.extract("doc")
        assertNull(recorder.usage())
    }

    @Test
    fun `reads the config, an empty threshold meaning the default`() {
        val config = IntakeConfig(" site-a, site-b ,", "", 3000, 3001)
        assertEquals(listOf("site-a", "site-b"), config.sites)
        assertEquals(0.9, config.threshold)
        assertEquals(0.55, IntakeConfig("site-a", "0.55", 3000, 3001).threshold)
        assertThrows<IllegalArgumentException> { IntakeConfig("site-a", "1.5", 3000, 3001) }
        assertThrows<IllegalArgumentException> { IntakeConfig(" , ", "", 3000, 3001) }
    }
}
