package sitesync.intake

import com.anthropic.client.AnthropicClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.MessageCreateParams
import io.micronaut.json.JsonMapper
import kotlinx.coroutines.future.await

/**
 * `intake.llm: anthropic`, through the official Java SDK, with intake-service's request (SPEC 6.9):
 * structured output constrained to the shared schema, low effort, and server-side fallback, so if the
 * model declines, the API retries on a fallback model it picks; the answer records which model gave it.
 */
class AnthropicLlmClient(
    private val client: AnthropicClient,
    override val model: String,
    private val prompts: Prompts,
    private val json: JsonMapper,
) : LlmClient {

    override suspend fun extract(documentText: String): ModelCall =
        call(prompts.extractSystem, Prompts.extractMessage(documentText), prompts.extractSchema)

    override suspend fun match(line: ExtractedLine, candidates: List<Candidate>): ModelCall =
        call(prompts.matchSystem, Prompts.matchMessage(line, candidates), prompts.matchSchema)

    private suspend fun call(system: String, content: String, schema: Map<String, Any?>): ModelCall {
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(16_000L)
            .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
            .fallbacksDefault()
            // Reading fields and picking from five candidates need little reasoning; the evals can raise it.
            .outputConfig(
                BetaOutputConfig.builder()
                    .effort(BetaOutputConfig.Effort.LOW)
                    .format(
                        BetaJsonOutputFormat.builder()
                            .schema(BetaJsonOutputFormat.Schema.builder().putAllAdditionalProperties(schema.mapValues { JsonValue.from(it.value) }).build())
                            .build(),
                    )
                    .build(),
            )
            .system(system)
            .addUserMessage(content)
            .build()
        // The async client, awaited, so a timeout cancels the request instead of holding a thread.
        val response: BetaMessage = try {
            client.async().beta().messages().create(params).await()
        } catch (e: AnthropicServiceException) {
            throw LlmUnavailableException("model request failed: ${e.statusCode()} ${e.message}", e)
        } catch (e: AnthropicIoException) {
            throw LlmUnavailableException("model request failed: ${e.message}", e)
        }
        if (response.stopReason().orElse(null) == BetaStopReason.REFUSAL) {
            val category = response.stopDetails().flatMap { it.category() }.map { it.toString() }.orElse("no category")
            throw LlmUnavailableException("model declined ($category)")
        }
        val text = response.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("")
        val usage = response.usage()
        return ModelCall(
            output = json.parseOutput(text),
            model = response.model().asString(),
            usage = TokenUsage(
                inputTokens = usage.inputTokens(),
                outputTokens = usage.outputTokens(),
                cacheWriteTokens = usage.cacheCreationInputTokens().orElse(0L),
                cacheReadTokens = usage.cacheReadInputTokens().orElse(0L),
            ),
        )
    }
}
