import type { TokenUsage } from '../src/llm.ts';

/**
 * List prices in US dollars per million tokens, for the eval report's cost per document (SPEC 8).
 * From Anthropic's published prices as of 2026-11; update them when they change. A model missing
 * here (or a cache price it doesn't list) makes the cost show as unknown rather than wrong.
 */
interface Price {
  input: number;
  output: number;
  /** Cache reads, where known. Intake sets no cache breakpoints, so these are normally zero tokens. */
  cacheRead?: number;
}

export const PRICES: Record<string, Price> = {
  'claude-sonnet-5-5': { input: 2, output: 10, cacheRead: 0.1 },
  // The usual fallback when claude-sonnet-5-5 declines (fallbacks: "default").
  'claude-sonnet-5': { input: 2, output: 10 },
  'claude-opus-5-5': { input: 4, output: 20, cacheRead: 0.2 },
  'claude-haiku-5-5': { input: 0.1, output: 0.5 },
};

/** Five-minute cache writes cost 1.25 times the input price. */
const CACHE_WRITE_FACTOR = 1.25;

/**
 * What one call cost, priced at the model that answered. Null when that model or one of the token
 * kinds it used has no price here, or the client reported no usage (the fake model).
 */
export function callCost(model: string, usage: TokenUsage | undefined): number | null {
  const price = PRICES[model];
  if (price === undefined || usage === undefined) return null;
  if (usage.cacheReadTokens > 0 && price.cacheRead === undefined) return null;
  const dollars =
    usage.inputTokens * price.input +
    usage.outputTokens * price.output +
    usage.cacheWriteTokens * price.input * CACHE_WRITE_FACTOR +
    usage.cacheReadTokens * (price.cacheRead ?? 0);
  return dollars / 1_000_000;
}
