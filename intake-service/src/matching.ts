import { z } from 'zod';
import type { Candidate } from './catalog.ts';
import type { ExtractedLine, ModelBudget, ReviewReason } from './extraction.ts';
import { LlmUnavailableError, type LlmClient } from './llm.ts';
import { ModelMatch } from './prompts.ts';

export type Match =
  /** `sku` is null when the model found no candidate that is the same product. */
  | { status: 'matched'; sku: string | null; confidence: number; model: string; attempts: number }
  /** The model's pick can't be used; the line goes to a person with no match. */
  | { status: 'review'; reason: ReviewReason; detail: string; model: string | null; attempts: number };

/** The output schema, plus what only code can check: the SKU is one of these candidates (SPEC 9.17). */
function validMatch(candidates: Candidate[]) {
  const skus = new Set(candidates.map((c) => c.sku));
  return ModelMatch.extend({
    sku: z
      .string()
      .nullable()
      .refine((sku) => sku === null || skus.has(sku), 'sku is not one of the candidates'),
    confidence: z.number().min(0).max(1),
  });
}

/**
 * Asks the model which candidate, if any, is the same product as the line. Like extraction, invalid
 * output gets one retry; then, or if the model is unavailable or out of time, the line goes to review.
 */
export async function matchLine(llm: LlmClient, line: ExtractedLine, candidates: Candidate[], budget: ModelBudget): Promise<Match> {
  const schema = validMatch(candidates);
  let model: string | null = null;
  let detail = '';
  for (let attempt = 1; attempt <= 2; attempt++) {
    const signal = budget.signal();
    try {
      const call = await llm.match(line, candidates, signal);
      model = call.model;
      const parsed = schema.safeParse(call.output);
      if (parsed.success) return { status: 'matched', sku: parsed.data.sku, confidence: parsed.data.confidence, model, attempts: attempt };
      detail = z.prettifyError(parsed.error);
    } catch (error) {
      if (signal.aborted) return { status: 'review', reason: 'timeout', detail: 'model calls ran past their budget', model, attempts: attempt };
      if (error instanceof LlmUnavailableError) return { status: 'review', reason: 'unavailable', detail: error.message, model, attempts: attempt };
      throw error;
    }
  }
  return { status: 'review', reason: 'invalid-output', detail, model, attempts: 2 };
}
