import Anthropic from '@anthropic-ai/sdk';
import { zodOutputFormat } from '@anthropic-ai/sdk/helpers/zod';
import { LlmUnavailableError, parseOutput, type LlmClient, type ModelCall } from './llm.ts';
import type { Candidate } from './catalog.ts';
import type { ExtractedLine } from './extraction.ts';
import { EXTRACT_SYSTEM_PROMPT, MATCH_SYSTEM_PROMPT, matchMessage, ModelExtraction, ModelMatch } from './prompts.ts';

/** Default INTAKE_MODEL (owner's choice, 2026-12-08). The M8.5 evals measure it. */
export const DEFAULT_MODEL = 'claude-sonnet-5-5';

/**
 * INTAKE_LLM=anthropic. Structured output constrains the answer to the schema, and zod still checks it.
 * If the model declines, the API retries on a fallback model it picks (`fallbacks: "default"`); the
 * answer records which model gave it.
 */
export class AnthropicLlmClient implements LlmClient {
  private readonly client: Anthropic;
  readonly model: string;

  constructor(client: Anthropic, model: string) {
    this.client = client;
    this.model = model;
  }

  extract(documentText: string, signal: AbortSignal): Promise<ModelCall> {
    return this.call(EXTRACT_SYSTEM_PROMPT, `<document>\n${documentText}\n</document>`, zodOutputFormat(ModelExtraction), signal);
  }

  match(line: ExtractedLine, candidates: Candidate[], signal: AbortSignal): Promise<ModelCall> {
    return this.call(MATCH_SYSTEM_PROMPT, matchMessage(line, candidates), zodOutputFormat(ModelMatch), signal);
  }

  private async call(
    system: string,
    content: string,
    format: ReturnType<typeof zodOutputFormat>,
    signal: AbortSignal,
  ): Promise<ModelCall> {
    let response: Anthropic.Beta.BetaMessage;
    try {
      response = await this.client.beta.messages.create(
        {
          model: this.model,
          max_tokens: 16000,
          betas: ['server-side-fallback-2026-07-01'],
          fallbacks: 'default',
          // Reading fields and picking from five candidates need little reasoning; the evals (M8.5) can raise it.
          output_config: { effort: 'low', format },
          system,
          messages: [{ role: 'user', content }],
        },
        { signal },
      );
    } catch (error) {
      if (error instanceof Anthropic.APIUserAbortError) throw error;
      if (error instanceof Anthropic.APIError) throw new LlmUnavailableError(`model request failed: ${error.message}`, { cause: error });
      throw error;
    }
    if (response.stop_reason === 'refusal') {
      throw new LlmUnavailableError(`model declined (${response.stop_details?.category ?? 'no category'})`);
    }
    const text = response.content.flatMap((block) => (block.type === 'text' ? [block.text] : [])).join('');
    const { usage } = response;
    return {
      output: parseOutput(text),
      model: response.model,
      usage: {
        inputTokens: usage.input_tokens,
        outputTokens: usage.output_tokens,
        cacheWriteTokens: usage.cache_creation_input_tokens ?? 0,
        cacheReadTokens: usage.cache_read_input_tokens ?? 0,
      },
    };
  }
}
