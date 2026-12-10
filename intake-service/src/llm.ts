import type { Candidate } from './catalog.ts';
import type { ExtractedLine } from './extraction.ts';

/** The model behind intake (SPEC 6.8), chosen by INTAKE_LLM. Callers validate every output with zod. */
export interface LlmClient {
  /** The model asked; recorded on a document when no answer came back. */
  readonly model: string;
  /** Reads a document's item lines. */
  extract(documentText: string, signal: AbortSignal): Promise<ModelCall>;
  /** Picks the candidate that is the same product as the line, or none, with a confidence. */
  match(line: ExtractedLine, candidates: Candidate[], signal: AbortSignal): Promise<ModelCall>;
}

/** One model answer: its output, parsed from JSON if it was JSON, and the model that gave it. */
export interface ModelCall {
  output: unknown;
  model: string;
  /** Tokens billed for the call, when the client knows them (the evals price them, M8.5). */
  usage?: TokenUsage;
}

export interface TokenUsage {
  inputTokens: number;
  outputTokens: number;
  cacheWriteTokens: number;
  cacheReadTokens: number;
}

/** The model couldn't answer: the API failed, was unreachable, or declined. Lines then go to review. */
export class LlmUnavailableError extends Error {
  override readonly name = 'LlmUnavailableError';
}

/** Parses model text as JSON. Text that isn't JSON is returned as is, and fails validation. */
export function parseOutput(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return text;
  }
}

/** The client INTAKE_LLM names. Without credentials the anthropic client still starts; its calls fail and lines go to review. */
export async function createLlmClient(config: { INTAKE_LLM: 'anthropic' | 'fake'; INTAKE_MODEL: string }): Promise<LlmClient> {
  if (config.INTAKE_LLM === 'fake') {
    const { FakeLlmClient } = await import('./fake-llm.ts');
    return FakeLlmClient.fromDirectory();
  }
  const [{ default: Anthropic }, { AnthropicLlmClient }] = await Promise.all([import('@anthropic-ai/sdk'), import('./anthropic-llm.ts')]);
  return new AnthropicLlmClient(new Anthropic(), config.INTAKE_MODEL);
}
