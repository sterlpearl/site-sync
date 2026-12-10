package sitesync.intake

import io.micronaut.serde.annotation.Serdeable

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

/** A document's tokens for one model (a fallback model can answer some of its calls). */
@Serdeable
data class ModelUsage(
    val model: String,
    val calls: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheWriteTokens: Long,
    val cacheReadTokens: Long,
)

/**
 * Wraps a client and keeps every answer, so the tokens a document used can be stored with it.
 * One per document; its lines are matched in parallel, so it's safe to call from several coroutines.
 */
class UsageRecorder(private val inner: LlmClient) : LlmClient {
    override val model: String get() = inner.model
    private val calls = mutableListOf<ModelCall>()

    override suspend fun extract(documentText: String): ModelCall = keep(inner.extract(documentText))

    override suspend fun match(line: ExtractedLine, candidates: List<Candidate>): ModelCall = keep(inner.match(line, candidates))

    /** Totals per model, in order of first answer; null if any answer came without usage (the fake model). */
    fun usage(): List<ModelUsage>? {
        val answered = synchronized(calls) { calls.toList() }
        if (answered.any { it.usage == null }) return null
        return answered.groupBy { it.model }.map { (model, byModel) ->
            ModelUsage(
                model = model,
                calls = byModel.size,
                inputTokens = byModel.sumOf { it.usage!!.inputTokens },
                outputTokens = byModel.sumOf { it.usage!!.outputTokens },
                cacheWriteTokens = byModel.sumOf { it.usage!!.cacheWriteTokens },
                cacheReadTokens = byModel.sumOf { it.usage!!.cacheReadTokens },
            )
        }
    }

    private fun keep(call: ModelCall): ModelCall = call.also { synchronized(calls) { calls += it } }
}
