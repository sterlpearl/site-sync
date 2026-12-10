package sitesync.intake

/** The model behind intake (SPEC 6.8), chosen by `intake.llm`. Callers validate every output in code. */
interface LlmClient {
    /** The model asked; recorded on a document when no answer came back. */
    val model: String

    /** Reads a document's item lines. */
    suspend fun extract(documentText: String): ModelCall

    /** Picks the candidate that is the same product as the line, or none, with a confidence. */
    suspend fun match(line: ExtractedLine, candidates: List<Candidate>): ModelCall
}

/**
 * One model answer: its output as parsed JSON (maps, lists, strings, numbers, booleans, null), or the
 * raw text when it wasn't JSON, which then fails validation; and the model that gave it.
 */
data class ModelCall(val output: Any?, val model: String, val usage: TokenUsage? = null)

/** Tokens billed for a call, when the client knows them (the evals price them, M8.5). */
data class TokenUsage(val inputTokens: Long, val outputTokens: Long, val cacheWriteTokens: Long, val cacheReadTokens: Long)

/** The model couldn't answer: the API failed, was unreachable, or declined. Lines then go to review. */
class LlmUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)
