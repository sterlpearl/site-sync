package sitesync.intake

sealed interface Match {
    val model: String?
    val attempts: Int

    /** `sku` is null when the model found no candidate that is the same product. */
    data class Matched(val sku: String?, val confidence: Double, override val model: String, override val attempts: Int) : Match

    /** The model's pick can't be used; the line goes to a person with no match. */
    data class Review(val reason: ReviewReason, val detail: String, override val model: String?, override val attempts: Int) : Match
}

/** The output schema, plus what only code can check: the SKU is one of these candidates (SPEC 9.17). */
internal fun validMatch(output: Any?, candidates: List<Candidate>): Pair<String?, Double> {
    val root = output as? Map<*, *> ?: throw Invalid("expected an object")
    if (!root.containsKey("sku")) throw Invalid("sku: required")
    val sku = when (val value = root["sku"]) {
        null -> null
        is String -> value.also { if (candidates.none { c -> c.sku == it }) throw Invalid("sku: is not one of the candidates") }
        else -> throw Invalid("sku: expected a string or null")
    }
    val confidence = (root["confidence"] as? Number)?.toDouble() ?: throw Invalid("confidence: expected a number")
    if (confidence.isNaN() || confidence !in 0.0..1.0) throw Invalid("confidence: must be from 0 to 1")
    return sku to confidence
}

/**
 * Asks the model which candidate, if any, is the same product as the line. Like extraction, invalid
 * output gets one retry; then, or if the model is unavailable or out of time, the line goes to review.
 */
suspend fun matchLine(llm: LlmClient, line: ExtractedLine, candidates: List<Candidate>, budget: ModelBudget): Match {
    var model: String? = null
    var detail = ""
    for (n in 1..2) {
        when (val result = attempt(budget) { llm.match(line, candidates) }) {
            is Attempt.Failed -> return Match.Review(result.reason, result.detail, model, n)
            is Attempt.Answered -> {
                model = result.call.model
                try {
                    val (sku, confidence) = validMatch(result.call.output, candidates)
                    return Match.Matched(sku, confidence, result.call.model, n)
                } catch (e: Invalid) {
                    detail = e.message ?: "invalid output"
                }
            }
        }
    }
    return Match.Review(ReviewReason.INVALID_OUTPUT, detail, model, 2)
}
