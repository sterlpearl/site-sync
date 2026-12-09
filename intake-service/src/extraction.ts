import { z } from 'zod';
import { LlmUnavailableError, type LlmClient } from './llm.ts';
import { ModelExtraction } from './prompts.ts';

/** One item line as the model read it. Numbers are still text; code parses them (M8.3, SPEC 9.17). */
export interface ExtractedLine {
  rawText: string;
  description: string;
  count: string;
  unit: string;
  packSize: string | null;
}

/** The checks on top of the output schema: nothing the rest of intake needs may be blank. */
const nonBlank = z.string().trim().min(1);
const ValidExtraction = ModelExtraction.extend({
  lines: z.array(
    z.object({ rawText: nonBlank, description: nonBlank, count: nonBlank, unit: nonBlank, packSize: nonBlank.nullable() }),
  ),
});

export type ReviewReason = 'invalid-output' | 'unavailable' | 'timeout';

export type Extraction =
  | { status: 'extracted'; lines: ExtractedLine[]; model: string; attempts: number }
  /** Every line goes to a person; `lines` are the document's own lines, since the model's can't be trusted. */
  | { status: 'review'; reason: ReviewReason; detail: string; lines: Pick<ExtractedLine, 'rawText'>[]; model: string | null; attempts: number };

/**
 * The time a document may spend in model calls (SPEC 6.8: 60s). Every call in the document's
 * processing shares it, so a retry or a later step gets only what's left.
 */
export class ModelBudget {
  private readonly deadline: number;

  constructor(milliseconds: number, now: number = Date.now()) {
    this.deadline = now + milliseconds;
  }

  signal(): AbortSignal {
    return AbortSignal.timeout(Math.max(0, this.deadline - Date.now()));
  }
}

export const MODEL_BUDGET_MS = 60_000;

/**
 * Asks the model for the document's item lines and validates the answer. Invalid output gets one
 * retry; if that's invalid too, or the model is unavailable or out of time, every line goes to review.
 */
export async function extractLines(llm: LlmClient, documentText: string, budget: ModelBudget): Promise<Extraction> {
  let model: string | null = null;
  let detail = '';
  for (let attempt = 1; attempt <= 2; attempt++) {
    const signal = budget.signal();
    try {
      const call = await llm.extract(documentText, signal);
      model = call.model;
      const parsed = ValidExtraction.safeParse(call.output);
      if (parsed.success) return { status: 'extracted', lines: parsed.data.lines, model, attempts: attempt };
      detail = z.prettifyError(parsed.error);
    } catch (error) {
      if (signal.aborted) return review('timeout', 'model calls ran past their budget', attempt);
      if (error instanceof LlmUnavailableError) return review('unavailable', error.message, attempt);
      throw error;
    }
  }
  return review('invalid-output', detail, 2);

  function review(reason: ReviewReason, why: string, attempts: number): Extraction {
    return { status: 'review', reason, detail: why, lines: documentLines(documentText), model, attempts };
  }
}

/** The document's non-blank lines, trimmed, for a person to review when the model's reading can't be used. */
export function documentLines(documentText: string): { rawText: string }[] {
  return documentText
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.length > 0)
    .map((rawText) => ({ rawText }));
}
