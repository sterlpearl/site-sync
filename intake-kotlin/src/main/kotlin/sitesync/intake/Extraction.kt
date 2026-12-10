package sitesync.intake

import io.micronaut.serde.annotation.Serdeable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** One item line as the model read it. Numbers are still text; code parses them (SPEC 9.17). */
@Serdeable
data class ExtractedLine(
    val rawText: String,
    val description: String,
    val count: String,
    val unit: String,
    val packSize: String?,
)

/** Why a model answer couldn't be used. `wire` is how intake-service writes it in review reasons. */
enum class ReviewReason(val wire: String) {
    INVALID_OUTPUT("invalid-output"),
    UNAVAILABLE("unavailable"),
    TIMEOUT("timeout"),
}

sealed interface Extraction {
    val model: String?
    val attempts: Int

    data class Extracted(val lines: List<ExtractedLine>, override val model: String, override val attempts: Int) : Extraction

    /** Every line goes to a person; `lines` are the document's own lines, since the model's can't be trusted. */
    data class Review(
        val reason: ReviewReason,
        val detail: String,
        val lines: List<String>,
        override val model: String?,
        override val attempts: Int,
    ) : Extraction
}

/**
 * The time a document may spend in model calls (SPEC 6.8: 60s). Every call in the document's
 * processing shares it, so a retry or a later step gets only what's left.
 */
class ModelBudget(total: Duration = DEFAULT) {
    private val deadline = TimeSource.Monotonic.markNow() + total

    /** Runs a model call with whatever is left; throws TimeoutCancellationException when that runs out. */
    suspend fun <T> run(call: suspend () -> T): T {
        val left = -deadline.elapsedNow()
        return withTimeout(if (left.isPositive()) left else Duration.ZERO) { call() }
    }

    companion object {
        val DEFAULT = 60.seconds
    }
}

/** What happened to one model call, before its output is validated. */
internal sealed interface Attempt {
    data class Answered(val call: ModelCall) : Attempt
    data class Failed(val reason: ReviewReason, val detail: String) : Attempt
}

/** One call under the budget, with timeouts and outages turned into reasons to review. */
internal suspend fun attempt(budget: ModelBudget, call: suspend () -> ModelCall): Attempt =
    try {
        Attempt.Answered(budget.run(call))
    } catch (e: TimeoutCancellationException) {
        Attempt.Failed(ReviewReason.TIMEOUT, "model calls ran past their budget")
    } catch (e: LlmUnavailableException) {
        Attempt.Failed(ReviewReason.UNAVAILABLE, e.message ?: "unavailable")
    }

/** The checks zod does in intake-service, as plain code: an answer is the expected shape or an error message. */
internal class Invalid(message: String) : Exception(message)

private fun Map<*, *>.nonBlank(key: String): String {
    val value = this[key] as? String ?: throw Invalid("$key: expected a string")
    if (value.isBlank()) throw Invalid("$key: must not be blank")
    return value
}

/** The output schema plus what the rest of intake needs: nothing may be blank. */
internal fun validExtraction(output: Any?): List<ExtractedLine> {
    val root = output as? Map<*, *> ?: throw Invalid("expected an object")
    val lines = root["lines"] as? List<*> ?: throw Invalid("lines: expected an array")
    return lines.mapIndexed { i, entry ->
        val line = entry as? Map<*, *> ?: throw Invalid("lines[$i]: expected an object")
        try {
            ExtractedLine(
                rawText = line.nonBlank("rawText"),
                description = line.nonBlank("description"),
                count = line.nonBlank("count"),
                unit = line.nonBlank("unit"),
                packSize = if (line.containsKey("packSize") && line["packSize"] == null) null else line.nonBlank("packSize"),
            )
        } catch (e: Invalid) {
            throw Invalid("lines[$i].${e.message}")
        }
    }
}

/**
 * Asks the model for the document's item lines and validates the answer. Invalid output gets one
 * retry; if that's invalid too, or the model is unavailable or out of time, every line goes to review.
 */
suspend fun extractLines(llm: LlmClient, documentText: String, budget: ModelBudget): Extraction {
    var model: String? = null
    var detail = ""
    for (n in 1..2) {
        when (val result = attempt(budget) { llm.extract(documentText) }) {
            is Attempt.Failed -> return Extraction.Review(result.reason, result.detail, documentLines(documentText), model, n)
            is Attempt.Answered -> {
                model = result.call.model
                try {
                    return Extraction.Extracted(validExtraction(result.call.output), result.call.model, n)
                } catch (e: Invalid) {
                    detail = e.message ?: "invalid output"
                }
            }
        }
    }
    return Extraction.Review(ReviewReason.INVALID_OUTPUT, detail, documentLines(documentText), model, 2)
}

/** The document's non-blank lines, trimmed, for a person to review when the model's reading can't be used. */
fun documentLines(documentText: String): List<String> = documentText.split(Regex("\r?\n")).map { it.trim() }.filter { it.isNotEmpty() }
