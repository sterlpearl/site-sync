package sitesync.intake

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Value
import io.micronaut.json.JsonMapper
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/** The client `intake.llm` names (SPEC 6.8): anthropic (default) or fake. */
@Factory
class LlmFactory {
    @Singleton
    fun llmClient(
        @Value("\${intake.llm}") llm: String,
        @Value("\${intake.model}") model: String,
        prompts: Prompts,
        json: JsonMapper,
    ): LlmClient = when (llm) {
        "fake" -> FakeLlmClient.fromClasspath(json)
        "anthropic" ->
            if (System.getenv("ANTHROPIC_API_KEY").isNullOrBlank()) {
                // Like intake-service: it still starts, and every line goes to review until a key is set.
                log.warn("ANTHROPIC_API_KEY is not set: every document will go to review")
                NoKeyLlmClient(model)
            } else {
                AnthropicLlmClient(AnthropicOkHttpClient.fromEnv(), model, prompts, json)
            }
        else -> error("intake.llm must be anthropic or fake, not \"$llm\"")
    }

    private class NoKeyLlmClient(override val model: String) : LlmClient {
        override suspend fun extract(documentText: String): ModelCall = throw LlmUnavailableException("ANTHROPIC_API_KEY is not set")
        override suspend fun match(line: ExtractedLine, candidates: List<Candidate>): ModelCall = throw LlmUnavailableException("ANTHROPIC_API_KEY is not set")
    }

    private companion object {
        val log = LoggerFactory.getLogger(LlmFactory::class.java)
    }
}
