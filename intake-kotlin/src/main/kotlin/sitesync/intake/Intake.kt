package sitesync.intake

import jakarta.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** AUTO: READY with no person (SPEC 9.16). REVIEW: waits for a person. */
enum class Decision { AUTO, REVIEW }

data class ProcessedLine(
    val lineNo: Int,
    val rawText: String,
    /** What the model read, or null when extraction failed and the line is the document's own. */
    val extracted: ExtractedLine?,
    val candidates: List<Candidate>,
    val matchedSku: String?,
    /** The model's confidence in its pick (or in no match); null when there was no usable pick. */
    val confidence: Double?,
    /** In the catalog item's unit; null when there's no match or it didn't compute cleanly. */
    val quantity: Long?,
    val decision: Decision,
    /** Why the line waits for a person, for the reviewer; null for AUTO. */
    val reviewReason: String?,
)

data class ProcessedDocument(
    /** Every model that answered, in order of first answer (a fallback model can answer some calls). */
    val models: List<String>,
    val promptVersion: String,
    val lines: List<ProcessedLine>,
)

/**
 * Steps 1 to 5 of SPEC 6.8: extract the lines, find candidate SKUs, let the model pick one, compute
 * the quantity, and decide. All model calls share one budget (60s). Nothing is stored here.
 */
@Singleton
class Intake(private val embedder: Embedder, private val catalog: CatalogStore) {

    suspend fun process(llm: LlmClient, text: String, threshold: Double, budget: ModelBudget = ModelBudget()): ProcessedDocument {
        val models = mutableListOf<String>()
        fun saw(model: String?) = synchronized(models) { if (model != null && model !in models) models += model }

        val extraction = extractLines(llm, text, budget)
        saw(extraction.model)
        if (extraction is Extraction.Review) {
            val reason = "extraction: ${extraction.reason.wire}"
            return ProcessedDocument(
                models.toList(),
                Prompts.VERSION,
                extraction.lines.mapIndexed { i, raw -> ProcessedLine(i + 1, raw, null, emptyList(), null, null, null, Decision.REVIEW, reason) },
            )
        }
        val lines = (extraction as Extraction.Extracted).lines
        val embeddings = withContext(Dispatchers.Default) { embedder.embed(lines.map { it.description }) }
        val processed = coroutineScope {
            lines.mapIndexed { i, line ->
                async {
                    val candidates = withContext(Dispatchers.IO) { catalog.nearest(embeddings[i], 5) }
                    val match = matchLine(llm, line, candidates, budget)
                    saw(match.model)
                    when (match) {
                        is Match.Review -> ProcessedLine(i + 1, line.rawText, line, candidates, null, null, null, Decision.REVIEW, "match: ${match.reason.wire}")
                        is Match.Matched -> {
                            val item = candidates.firstOrNull { it.sku == match.sku }
                            val quantity = item?.let { Quantity.compute(line, it) }
                            val (decision, reason) = decide(item != null, match.confidence, quantity, threshold)
                            ProcessedLine(
                                i + 1, line.rawText, line, candidates, item?.sku, match.confidence,
                                (quantity as? QuantityResult.Ok)?.quantity, decision, reason,
                            )
                        }
                    }
                }
            }.awaitAll()
        }
        return ProcessedDocument(models.toList(), Prompts.VERSION, processed)
    }

    companion object {
        /**
         * AUTO only when there's a match, its confidence is at least the threshold, and the quantity computed
         * cleanly (SPEC 6.8, 9.16). A line with no match goes to review: a person may know the SKU.
         */
        fun decide(matched: Boolean, confidence: Double, quantity: QuantityResult?, threshold: Double): Pair<Decision, String?> = when {
            !matched -> Decision.REVIEW to "no catalog SKU matches"
            quantity !is QuantityResult.Ok -> Decision.REVIEW to "quantity: ${(quantity as? QuantityResult.Failed)?.reason ?: "not computed"}"
            confidence < threshold -> Decision.REVIEW to "confidence ${jsNumber(confidence)} is below ${jsNumber(threshold)}"
            else -> Decision.AUTO to null
        }
    }
}
